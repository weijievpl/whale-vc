/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Context
import com.rvc.app.pthimport.PthConvert
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

/**
 * WhaleVC universal voice plaza controller (licensed under GPL-3.0-only as part of WhaleVC).
 *
 * Manages catalog entries whose model weights carry SPDX-approved open licenses (e.g. Apache-2.0)
 * alongside upstream dataset attributions (e.g. CSTR VCTK Corpus CC-BY-4.0):
 * - Strictly parses v2 JSON via [UniversalVoiceCatalog.parse] (never legacy [Catalog.parse]).
 * - Loads bundled `assets/catalog_v2_apache2.json` immediately for 0ms startup, with optional
 *   bounded HTTPS remote refresh ([BoundedStreams.readBounded], max [UniversalVoiceCatalog.MAX_CATALOG_BYTES]).
 * - Never auto-preloads large FLAC `drySampleUrl` files (48–72 MiB).
 * - Enforces atomic single-import exclusion via [installMutex] + monotonic owner token so rapid
 *   double-taps or concurrent callers can never enter concurrently or clear another task's progress.
 * - Downloads `.pth` and `.index` via independent validated HTTPS sources, verifies SHA-256 + size,
 *   runs [PthConvert.runFiles], registers via [RoleManager.registerImportedRole], and writes `refF0Hz`.
 */
object VoicePlazaController {
    private const val BUNDLED_ASSET = "catalog_v2_apache2.json"
    private const val REMOTE_CATALOG_URL =
        "https://raw.githubusercontent.com/weijievpl/whale-vc/main/docs/catalog/catalog_v2_apache2.json"

    data class ImportProgress(
        val token: Long,
        val voiceId: String,
        val stage: String,
        val percent: Int,
    )

    data class PlazaState(
        val voices: List<UniversalVoiceCatalog.UniversalVoiceEntry> = emptyList(),
        val loading: Boolean = false,
        val error: String? = null,
        val activeImport: ImportProgress? = null,
        val lastInstalledRoleId: String? = null,
        val fromRemote: Boolean = false,
    )

    private val installMutex = Mutex()
    private val installSeq = AtomicLong(0L)
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(PlazaState())
    val state: StateFlow<PlazaState> = _state.asStateFlow()

    fun consumeLastInstalledRole(roleId: String) {
        _state.update { cur ->
            if (cur.lastInstalledRoleId == roleId) cur.copy(lastInstalledRoleId = null) else cur
        }
    }

    internal fun readBoundedCatalog(input: InputStream): String =
        BoundedStreams.readBounded(
            input = input,
            maxBytes = UniversalVoiceCatalog.MAX_CATALOG_BYTES,
            message = "广场目录响应超过 ${UniversalVoiceCatalog.MAX_CATALOG_BYTES / (1024 * 1024)} MiB 上限",
        ).toString(Charsets.UTF_8)

    suspend fun loadCatalog(context: Context, forceRemote: Boolean = false) = withContext(Dispatchers.IO) {
        if (!forceRemote && _state.value.voices.isNotEmpty()) return@withContext
        _state.update { it.copy(loading = true, error = null) }

        val bundled = runCatching {
            context.assets.open(BUNDLED_ASSET).use(::readBoundedCatalog)
        }.getOrNull()?.let { UniversalVoiceCatalog.parse(it).catalog?.voices }.orEmpty()

        if (!forceRemote && bundled.isNotEmpty()) {
            _state.update { it.copy(voices = bundled, loading = false, fromRemote = false) }
            return@withContext
        }

        val remote = runCatching {
            val safe = SharedDownloader.validateHttpsSource("remote-catalog", REMOTE_CATALOG_URL)
                ?: return@runCatching emptyList()
            val conn = (URL(safe.url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 8000
                readTimeout = 10000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "WhaleVC-Plaza")
            }
            try {
                if (conn.responseCode in 200..299) {
                    val text = conn.inputStream.use(::readBoundedCatalog)
                    UniversalVoiceCatalog.parse(text).catalog?.voices.orEmpty()
                } else emptyList()
            } finally {
                conn.disconnect()
            }
        }.getOrNull().orEmpty()

        val chosen = if (remote.isNotEmpty()) remote else bundled
        _state.update {
            it.copy(
                voices = chosen,
                loading = false,
                fromRemote = remote.isNotEmpty(),
                error = if (chosen.isEmpty()) "暂未读取到开源音色目录，请检查网络后重试" else null,
            )
        }
    }

    /**
     * Application-lifetime launcher so navigating away from the Plaza tab mid-download keeps the
     * install transaction coherent and surfaces [PlazaState.lastInstalledRoleId] upon completion.
     */
    fun launchInstall(
        context: Context,
        entry: UniversalVoiceCatalog.UniversalVoiceEntry,
        onStatus: (String) -> Unit,
    ): Job {
        val appCtx = context.applicationContext
        return appScope.launch {
            installVoice(appCtx, entry, onStatus)
        }
    }

    /**
     * Atomic single-flight gate backed by [installMutex] + owner token.
     * Exposed internally for deterministic JVM concurrency and cancellation tests.
     */
    internal suspend fun runExclusiveImport(
        voiceId: String,
        onBusy: () -> Unit,
        block: suspend (publish: (String, Int) -> Unit) -> String?,
    ): String? {
        if (!installMutex.tryLock()) {
            onBusy()
            return null
        }
        val token = installSeq.incrementAndGet()
        fun publish(stage: String, pct: Int) {
            _state.update { cur ->
                val active = cur.activeImport
                if (active == null || active.token == token) {
                    cur.copy(activeImport = ImportProgress(token, voiceId, stage, pct.coerceIn(0, 100)))
                } else {
                    cur
                }
            }
        }
        publish("正在准备…", 0)
        try {
            currentCoroutineContext().ensureActive()
            val installedId = block(::publish)
            if (installedId != null) {
                _state.update { cur ->
                    if (cur.activeImport?.token == token) cur.copy(lastInstalledRoleId = installedId) else cur
                }
            }
            return installedId
        } finally {
            _state.update { cur ->
                if (cur.activeImport?.token == token) cur.copy(activeImport = null) else cur
            }
            installMutex.unlock()
        }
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
        val appCtx = context.applicationContext
        runExclusiveImport(
            voiceId = entry.id,
            onBusy = { onStatus("正在下载别的音色，请等它完成") },
        ) { publish ->
            val plan = runCatching { UniversalVoiceImportPlan.build(entry, appCtx.filesDir) }
                .getOrElse { err ->
                    PlainWords.keepOriginal("「${entry.id}」条目不合格：${err.message}")
                    onStatus("「${entry.name}」的信息不完整，暂时不能下载")
                    return@runExclusiveImport null
                }

            publish("正在挑最快的下载地址…", 2)
            // 【第二波 5b】音色库任务条可取消：下载器是阻塞 IO，不看协程取消；在进度回调里发现任务已取消
            // 就立刻抛出，下载器中止并返回失败，随后 ensureActive 让整单按「取消」收尾（不弹失败提示）。
            val installJob = currentCoroutineContext()[kotlinx.coroutines.Job]
            try {
                currentCoroutineContext().ensureActive()
                plan.stagingDir.mkdirs()
                val pthSource = UniversalVoiceCatalog.probeBestSource(entry)
                    ?: SharedDownloader.validateHttpsSource("pth", entry.pth.url)
                if (pthSource == null) {
                    onStatus("连不上「${entry.name}」的下载地址，请检查网络后再试")
                    return@runExclusiveImport null
                }

                currentCoroutineContext().ensureActive()
                publish("正在下载音色（${formatMb(entry.pth.size)}）…", 5)
                val pthOk = SharedDownloader.download(
                    source = pthSource,
                    dest = plan.pthDest,
                    expectedSize = entry.pth.size,
                    expectedSha256 = entry.pth.sha256,
                    onProgress = { got, total ->
                        if (installJob?.isActive == false) throw kotlinx.coroutines.CancellationException("下载已取消")
                        val denom = (total ?: entry.pth.size).coerceAtLeast(1L)
                        val pct = 5 + ((got * 45L) / denom).toInt()
                        publish("正在下载音色 ${formatMb(got)} / ${formatMb(denom)}", pct)
                    },
                )
                if (!pthOk) {
                    currentCoroutineContext().ensureActive()
                    onStatus("「${entry.name}」下载失败，请再试一次")
                    return@runExclusiveImport null
                }

                currentCoroutineContext().ensureActive()
                val indexMeta = entry.index
                val indexDest = plan.indexDest
                if (indexMeta != null && indexDest != null) {
                    val indexSource = SharedDownloader.validateHttpsSource("index", indexMeta.url)
                    if (indexSource == null) {
                        onStatus("「${entry.name}」的下载地址有问题，没能安装")
                        return@runExclusiveImport null
                    }
                    publish("正在下载索引（${formatMb(indexMeta.size)}）…", 52)
                    val idxOk = SharedDownloader.download(
                        source = indexSource,
                        dest = indexDest,
                        expectedSize = indexMeta.size,
                        expectedSha256 = indexMeta.sha256,
                        onProgress = { got, total ->
                            if (installJob?.isActive == false) throw kotlinx.coroutines.CancellationException("下载已取消")
                            val denom = (total ?: indexMeta.size).coerceAtLeast(1L)
                            val pct = 52 + ((got * 18L) / denom).toInt()
                            publish("正在下载索引 ${formatMb(got)} / ${formatMb(denom)}", pct)
                        },
                    )
                    if (!idxOk) {
                        currentCoroutineContext().ensureActive()
                        onStatus("「${entry.name}」下载失败，请再试一次")
                        return@runExclusiveImport null
                    }
                }

                currentCoroutineContext().ensureActive()
                publish("正在检查文件…", 72)
                if (!UniversalVoiceImportPlan.verifyPlanFiles(plan)) {
                    onStatus("「${entry.name}」的文件不完整，请重新下载")
                    return@runExclusiveImport null
                }

                val req = UniversalVoiceImportPlan.localImportRequest(plan)
                if (req == null) {
                    onStatus("「${entry.name}」的文件不完整，请重新下载")
                    return@runExclusiveImport null
                }

                currentCoroutineContext().ensureActive()
                var failReason: String? = null
                publish("正在转换成手机能用的格式…", 76)
                val convertJob = currentCoroutineContext()[kotlinx.coroutines.Job]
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
                    isCancelled = { convertJob?.isActive == false },
                )
                if (result == null) {
                    onStatus("「${entry.name}」转换失败：${failReason?.removePrefix("导入失败：") ?: PlainWords.UNKNOWN}")
                    return@runExclusiveImport null
                }

                currentCoroutineContext().ensureActive()
                publish("正在装进音色库…", 97)
                val registration = RoleManager.registerImportedRoleDetailed(
                    filesDir = appCtx.filesDir,
                    vid = result.vid,
                    generatorStd = result.generatorStd,
                    generatorB50 = result.generatorB50,
                    indexBin = result.indexBin,
                    sr = result.sr,
                    version = result.version,
                    allowSingleTier = true,
                    outputSampleRates = result.outputSampleRates,
                    info = result.info,
                    indexNote = result.indexNote,
                )
                val registeredId = registration.id
                val installedDir = File(RoleManager.rolesDir(appCtx.filesDir), registeredId)
                // 复审 #9：同一份权重复用已有角色时，只有它原本就归属这个目录条目才写元数据；
                // 同名个人模型 / 其它来源的模型（权重不同）已另起新 ID 注册，原有归属与音高绝不改动。
                val linkMatches = runCatching { BuiltinVoiceLink.read(installedDir)?.catalogId == entry.id }.getOrDefault(false)
                val writeMeta = RoleRegistrationPolicy.mayWriteCatalogMetadata(registration.outcome, linkMatches)
                if (writeMeta) {
                    runCatching { UniversalVoiceImportPlan.applyCatalogReference(plan, installedDir) }
                    // 归属与分类随安装一并落盘：角色 ID 由显示名生成、与目录 ID 不同，音色库靠这份关联判定「已安装」；
                    // 目录标签（角色模型 / 全音域 / 男女声）作为分类初值，不覆盖用户编辑过的标签。
                    runCatching { BuiltinVoiceLink.write(installedDir, BuiltinVoiceLink.identityOf(entry)) }
                    runCatching { RoleMetaStore.forFilesDir(appCtx.filesDir).seedTagsIfEmpty(registeredId, entry.tags) }
                    entry.defaultPreset?.let { PresetStore.saveBuiltin(appCtx, registeredId, it) }
                    // 封面联动：目录带封面时保存为本地 cover.<ext>（已加载过则直接取磁盘缓存），
                    // 让安装后的本地音色离线也能显示封面。任何失败都忽略，绝不阻断安装。
                    if (entry.coverUrl != null) {
                        publish("正在保存封面…", 99)
                        runCatching { CoverImageLoader.saveCoverInto(appCtx, entry.coverUrl, installedDir) }
                    }
                }
                publish("安装完成", 100)
                onStatus(
                    when {
                        !writeMeta -> "手机里已经有这个音色了：$registeredId"
                        registration.outcome == RoleRegistrationPolicy.Outcome.RENAMED_CONFLICT ->
                            "已安装「${entry.name}」，另存为「$registeredId」"
                        else -> "已安装「${entry.name}」，可以开始变声了"
                    },
                )
                registeredId
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onStatus("「${entry.name}」安装失败：${PlainWords.why(t)}")
                null
            } finally {
                runCatching { plan.stagingDir.deleteRecursively() }
            }
        }
    }

    internal fun formatMb(bytes: Long): String {
        val mb = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
        return if (mb >= 100.0) "%.0f MB".format(mb) else "%.1f MB".format(mb)
    }
}
