/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Context
import com.rvc.app.pthimport.PthConvert
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Pure Apache-2.0 universal voice plaza controller (all-chip .pth + optional .index direct import).
 *
 * - Strictly parses v2 JSON via [UniversalVoiceCatalog.parse] (never legacy [Catalog.parse]).
 * - Loads bundled `assets/catalog_v2_apache2.json` immediately for 0ms startup, with optional
 *   online refresh from upstream main.
 * - Never auto-preloads large FLAC drySample URLs (48–72 MiB).
 * - Downloads `.pth` and `.index` via verified HTTPS sources independently (never reusing the
 *   `.pth` URL for `.index`), verifies SHA-256 + size, runs [PthConvert.runFiles], registers via
 *   [RoleManager.registerImportedRole], and writes official `refF0Hz` metadata.
 */
object VoicePlazaController {
    private const val BUNDLED_ASSET = "catalog_v2_apache2.json"
    private const val REMOTE_CATALOG_URL =
        "https://raw.githubusercontent.com/weijievpl/whale-vc/main/docs/catalog/catalog_v2_apache2.json"

    data class ImportProgress(
        val voiceId: String,
        val stage: String,
        val percent: Int,
    )

    data class PlazaState(
        val voices: List<UniversalVoiceCatalog.UniversalVoiceEntry> = emptyList(),
        val loading: Boolean = false,
        val error: String? = null,
        val activeImport: ImportProgress? = null,
        val fromRemote: Boolean = false,
    )

    private val _state = MutableStateFlow(PlazaState())
    val state: StateFlow<PlazaState> = _state.asStateFlow()

    suspend fun loadCatalog(context: Context, forceRemote: Boolean = false) = withContext(Dispatchers.IO) {
        if (!forceRemote && _state.value.voices.isNotEmpty()) return@withContext
        _state.value = _state.value.copy(loading = true, error = null)

        val bundled = runCatching {
            context.assets.open(BUNDLED_ASSET).bufferedReader().use { it.readText() }
        }.getOrNull()?.let { UniversalVoiceCatalog.parse(it).catalog?.voices }.orEmpty()

        if (!forceRemote && bundled.isNotEmpty()) {
            _state.value = _state.value.copy(voices = bundled, loading = false, fromRemote = false)
            return@withContext
        }

        val remote = runCatching {
            val conn = (URL(REMOTE_CATALOG_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 10000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "WhaleVC-Plaza")
            }
            try {
                if (conn.responseCode in 200..299) {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    UniversalVoiceCatalog.parse(text).catalog?.voices.orEmpty()
                } else emptyList()
            } finally {
                conn.disconnect()
            }
        }.getOrNull().orEmpty()

        val chosen = if (remote.isNotEmpty()) remote else bundled
        _state.value = _state.value.copy(
            voices = chosen,
            loading = false,
            fromRemote = remote.isNotEmpty(),
            error = if (chosen.isEmpty()) "暂未读取到开源音色目录，请检查网络后重试" else null,
        )
    }

    /**
     * End-to-end 1-tap download, SHA-256 verification, local quantization, and role registration.
     * Returns registered role ID on success, or null on failure (with user-readable [onStatus]).
     */
    suspend fun installVoice(
        context: Context,
        entry: UniversalVoiceCatalog.UniversalVoiceEntry,
        onStatus: (String) -> Unit,
    ): String? = withContext(Dispatchers.IO) {
        if (_state.value.activeImport != null) {
            onStatus("已有音色正在下载或量化，请等待当前任务完成")
            return@withContext null
        }
        val appCtx = context.applicationContext
        val plan = runCatching { UniversalVoiceImportPlan.build(entry, appCtx.filesDir) }
            .getOrElse { err ->
                onStatus("音色校验未通过：${err.message ?: "条目不合格"}")
                return@withContext null
            }

        fun publish(stage: String, pct: Int) {
            _state.value = _state.value.copy(
                activeImport = ImportProgress(entry.id, stage, pct.coerceIn(0, 100)),
            )
        }

        publish("正在测速选择最快下载源…", 2)
        try {
            plan.stagingDir.mkdirs()
            val pthSource = UniversalVoiceCatalog.probeBestSource(entry)
                ?: SharedDownloader.validateHttpsSource("pth", entry.pth.url)
            if (pthSource == null) {
                onStatus("未能连通「${entry.name}」的下载源，请检查网络或切换代理后重试")
                return@withContext null
            }

            publish("正在下载模型权重（${formatMb(entry.pth.size)}）…", 5)
            val pthOk = SharedDownloader.download(
                source = pthSource,
                dest = plan.pthDest,
                expectedSize = entry.pth.size,
                expectedSha256 = entry.pth.sha256,
                onProgress = { got, total ->
                    val denom = (total ?: entry.pth.size).coerceAtLeast(1L)
                    val pct = 5 + ((got * 45L) / denom).toInt()
                    publish("下载模型 ${formatMb(got)} / ${formatMb(denom)}", pct)
                },
            )
            if (!pthOk) {
                onStatus("下载「${entry.name}」模型失败或校验未通过，请重试")
                return@withContext null
            }

            val indexMeta = entry.index
            val indexDest = plan.indexDest
            if (indexMeta != null && indexDest != null) {
                val indexSource = SharedDownloader.validateHttpsSource("index", indexMeta.url)
                if (indexSource == null) {
                    onStatus("「${entry.name}」的索引下载地址不合规，已中止导入")
                    return@withContext null
                }
                publish("正在下载音色特征索引（${formatMb(indexMeta.size)}）…", 52)
                val idxOk = SharedDownloader.download(
                    source = indexSource,
                    dest = indexDest,
                    expectedSize = indexMeta.size,
                    expectedSha256 = indexMeta.sha256,
                    onProgress = { got, total ->
                        val denom = (total ?: indexMeta.size).coerceAtLeast(1L)
                        val pct = 52 + ((got * 18L) / denom).toInt()
                        publish("下载索引 ${formatMb(got)} / ${formatMb(denom)}", pct)
                    },
                )
                if (!idxOk) {
                    onStatus("下载「${entry.name}」特征索引失败，已整单取消以防音色失真")
                    return@withContext null
                }
            }

            publish("正在复核文件完整性…", 72)
            if (!UniversalVoiceImportPlan.verifyPlanFiles(plan)) {
                onStatus("「${entry.name}」本地 SHA-256 复验未通过，请重新下载")
                return@withContext null
            }

            val req = UniversalVoiceImportPlan.localImportRequest(plan)
            if (req == null) {
                onStatus("「${entry.name}」落盘文件不完整，无法进入量化")
                return@withContext null
            }

            var failReason: String? = null
            publish("正在手机端量化优化音色…", 76)
            val result = PthConvert.runFiles(
                ctx = appCtx,
                pthFile = req.pthFile,
                indexFile = req.indexFile,
                displayName = req.displayName,
                progress = { msg, p ->
                    val scaled = 76 + (p.coerceIn(0, 100) * 20) / 100
                    publish(msg, scaled)
                },
                onFail = { reason -> failReason = reason },
            )
            if (result == null) {
                onStatus("量化「${entry.name}」失败：${failReason ?: "未知原因"}")
                return@withContext null
            }

            publish("正在注册音色与声纹基频…", 97)
            val registeredId = RoleManager.registerImportedRole(
                filesDir = appCtx.filesDir,
                vid = result.vid,
                generatorStd = result.generatorStd,
                generatorB50 = result.generatorB50,
                indexBin = result.indexBin,
                sr = result.sr,
                version = result.version,
                allowSingleTier = true,
            )
            val installedDir = File(RoleManager.rolesDir(appCtx.filesDir), registeredId)
            runCatching { UniversalVoiceImportPlan.applyCatalogReference(plan, installedDir) }
            publish("安装完成", 100)
            onStatus("已安装开源音色「${entry.name}」，可立即一键变声")
            registeredId
        } catch (t: Throwable) {
            onStatus("安装「${entry.name}」异常：${t.message ?: t.javaClass.simpleName}")
            null
        } finally {
            runCatching { plan.stagingDir.deleteRecursively() }
            _state.value = _state.value.copy(activeImport = null)
        }
    }

    internal fun formatMb(bytes: Long): String {
        val mb = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
        return if (mb >= 100.0) "%.0f MB".format(mb) else "%.1f MB".format(mb)
    }
}
