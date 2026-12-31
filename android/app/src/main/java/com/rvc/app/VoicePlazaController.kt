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
import java.util.concurrent.atomic.AtomicLong

/**
 * WhaleVC universal voice plaza controller (licensed under GPL-3.0-only as part of WhaleVC).
 *
 * Manages catalog entries whose model weights carry SPDX-approved open licenses (e.g. Apache-2.0)
 * alongside upstream dataset attributions (e.g. CSTR VCTK Corpus CC-BY-4.0):
 * - Never auto-preloads large FLAC `drySampleUrl` files (48–72 MiB).
 * - Enforces atomic single-import exclusion via [installMutex] + monotonic owner token so rapid
 *   double-taps or concurrent callers can never enter concurrently or clear another task's progress.
 * - Downloads `.pth` and `.index` via independent validated HTTPS sources, verifies SHA-256 + size,
 *   runs [PthConvert.runFiles], registers via [RoleManager.registerImportedRole], and writes `refF0Hz`.
 */
object VoicePlazaController {
    data class ImportProgress(
        val token: Long,
        val voiceId: String,
        val stage: String,
        val percent: Int,
    )

    /**
     * 装好的一个。[fresh] 为 false：手机里本来就有，没新装。[renamed]：名字被占了，另存了一份。[said] 是给人看的那句话。
     * [use]：点的那个按钮写明了装好就用。
     */
    data class Installed(
        val roleId: String,
        val token: Long = 0L,
        val fresh: Boolean = true,
        val renamed: Boolean = false,
        val said: String = "",
        val use: Boolean = false,
    )

    data class PlazaState(
        val activeImport: ImportProgress? = null,
        /** 装好了、还没人来取的，按装好的先后。连着装好几个，前面的也不会被后面的盖掉。 */
        val installed: List<Installed> = emptyList(),
    ) {
        val lastInstalled: Installed? get() = installed.lastOrNull()
        val lastInstalledRoleId: String? get() = lastInstalled?.roleId
    }

    private val installMutex = Mutex()
    private val installSeq = AtomicLong(0L)
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(PlazaState())
    val state: StateFlow<PlazaState> = _state.asStateFlow()

    /** 正在装一个：别的要跑模型的事先让一让。 */
    fun installing(): Boolean = _state.value.activeImport != null

    fun consumeLastInstalledRole(roleId: String) {
        _state.update { cur ->
            val at = cur.installed.indexOfFirst { it.roleId == roleId }
            if (at < 0) cur else cur.copy(installed = cur.installed.filterIndexed { i, _ -> i != at })
        }
    }

    internal fun readBoundedCatalog(input: InputStream): String =
        BoundedStreams.readBounded(
            input = input,
            maxBytes = UniversalVoiceCatalog.MAX_CATALOG_BYTES,
            message = "广场目录响应超过 ${UniversalVoiceCatalog.MAX_CATALOG_BYTES / (1024 * 1024)} MiB 上限",
        ).toString(Charsets.UTF_8)

    /**
     * Application-lifetime launcher so navigating away from the Plaza tab mid-download keeps the
     * install transaction coherent and surfaces [PlazaState.installed] upon completion.
     */
    fun launchInstall(
        context: Context,
        entry: UniversalVoiceCatalog.UniversalVoiceEntry,
        use: Boolean = false,
        onStatus: (String) -> Unit,
    ): Job {
        val appCtx = context.applicationContext
        return appScope.launch {
            installVoice(appCtx, entry, use, onStatus)
        }
    }

    /**
     * Atomic single-flight gate backed by [installMutex] + owner token.
     * Exposed internally for deterministic JVM concurrency and cancellation tests.
     */
    internal suspend fun runExclusiveImport(
        voiceId: String,
        onBusy: () -> Unit,
        describe: (String) -> Installed = { Installed(it) },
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
                    if (cur.activeImport?.token == token) cur.copy(installed = cur.installed + describe(installedId).copy(token = token)) else cur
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
     * 装好了的话不走 [onStatus]：那句话跟着 [PlazaState.installed] 走，写在卡片上，不说两遍。
     */
    suspend fun installVoice(
        context: Context,
        entry: UniversalVoiceCatalog.UniversalVoiceEntry,
        use: Boolean = false,
        onStatus: (String) -> Unit,
    ): String? = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        var done = Installed("", use = use)
        runExclusiveImport(
            voiceId = entry.id,
            onBusy = { onStatus("正在下载别的音色，请等它完成") },
            describe = { id -> done.copy(roleId = id) },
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
                // 最快的那个先来，断了、内容不对就换下一个地址，全都不行才算失败。
                val pthSources = (listOfNotNull(UniversalVoiceCatalog.probeBestSource(entry)) + UniversalVoiceCatalog.rankedSources(entry)).distinctBy { it.url }
                if (pthSources.isEmpty()) {
                    onStatus("连不上「${entry.name}」的下载地址，请检查网络后再试")
                    return@runExclusiveImport null
                }

                currentCoroutineContext().ensureActive()
                publish("正在下载音色（${formatMb(entry.pth.size)}）…", 5)
                val pthOk = firstThatWorks(pthSources) { source ->
                    SharedDownloader.download(
                        source = source,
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
                }
                if (!pthOk) {
                    currentCoroutineContext().ensureActive()
                    onStatus("「${entry.name}」下载失败，请再试一次")
                    return@runExclusiveImport null
                }

                currentCoroutineContext().ensureActive()
                val indexMeta = entry.index
                val indexDest = plan.indexDest
                if (indexMeta != null && indexDest != null) {
                    val indexSources = UniversalVoiceCatalog.rankedSources(indexMeta)
                    if (indexSources.isEmpty()) {
                        onStatus("「${entry.name}」的下载地址有问题，没能安装")
                        return@runExclusiveImport null
                    }
                    publish("正在下载索引（${formatMb(indexMeta.size)}）…", 52)
                    val idxOk = firstThatWorks(indexSources) { source ->
                        SharedDownloader.download(
                            source = source,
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
                    }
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
                }
                publish("安装完成", 100)
                done = done.copy(
                    fresh = registration.outcome != RoleRegistrationPolicy.Outcome.REUSED_SAME,
                    renamed = registration.outcome == RoleRegistrationPolicy.Outcome.RENAMED_CONFLICT,
                    said = RoleRegistrationPolicy.installedNotice(entry.name, wanted = result.vid, done = registration, usedExisting = !writeMeta),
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

    /** 挨个试，成了就停；中途取消就不再往下试。 */
    internal suspend fun <T> firstThatWorks(sources: List<T>, attempt: (T) -> Boolean): Boolean {
        for (source in sources) {
            currentCoroutineContext().ensureActive()
            if (attempt(source)) return true
        }
        return false
    }

    internal fun formatMb(bytes: Long): String {
        val mb = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
        return if (mb >= 100.0) "%.0f MB".format(mb) else "%.1f MB".format(mb)
    }
}
