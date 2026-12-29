/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.app.ActivityManager
import android.content.Context
import android.os.Process
import com.rvc.app.EchidnaRack
import com.rvc.app.OboeAudioBridge
import com.rvc.app.OboeOutputPolicy
import com.rvc.app.RNNoiseDenoiser
import com.rvc.app.RvcCore
import com.rvc.app.pthimport.TierGraph
import java.io.File

/**
 * T-130：应用打开、还没开始变声的空档里，在后台把「一键变声」要用的东西先备好——原生库与 C++ 自检、推理环境、角色验签、
 * 当前档位缺的生成器图、缺的 .ort 缓存，最后把要映射的模型文件读进系统的文件缓存。
 *
 * 除了 AI 降噪那份 523 KB 的小模型，不留常驻会话，也不占麦克风和播放设备；就算预热完用户一直没开始，也不多占多少内存。
 * 用户一点开始就让路（见 [WarmStart]）。
 */
internal class EngineWarmUp(private val context: Context, private val core: RvcCore) {
    private val steps = WarmStart()
    private val fileLock = Any()

    fun describe(): String = steps.describe()

    /** 删角色之类会动模型文件的事放在这里做：先等手上这一步做完，做的期间也不会开始新的一轮。 */
    fun <R> excluding(block: () -> R): R = synchronized(fileLock) { block() }

    /** 须在后台线程调用；[roleDir] 为 null 时只备好与角色无关的部分。 */
    fun run(roleDir: File?, stillWanted: () -> Boolean) {
        val before = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE) }
        try {
            synchronized(fileLock) { steps.run(plan(roleDir, stillWanted), stillWanted) }
        } finally {
            if (before != null) runCatching { Process.setThreadPriority(before) }
        }
    }

    private fun plan(roleDir: File?, stillWanted: () -> Boolean): List<WarmStart.Step> {
        val store = NativeModelStore()
        val wantsFcpe = F0Choice.engineKind(core.prefs, core.filesDir, store) == 1
        val baseModels = listOfNotNull(
            store.resolveHubert(core.filesDir),
            store.resolveFcpe(core.filesDir)?.takeIf { wantsFcpe } ?: store.resolveRmvpe(core.filesDir),
        )
        var role: StreamQdqRole? = null
        return listOf(
            WarmStart.Step("原生库与自检") {
                WhaleHotPath.prepare()
                EchidnaRack.load()
                RNNoiseDenoiser.load()
                if (core.prefs.getBoolean(OboeOutputPolicy.PREFERENCE_KEY, false)) OboeAudioBridge.loadNativeLibrary()
                null
            },
            WarmStart.Step("推理环境") {
                OrtEnvironment.getEnvironment()
                null
            },
            WarmStart.Step("降噪") { core.prepareDenoise().label },
            WarmStart.Step("角色验签") {
                role = roleDir?.let { StreamQdqRole.open(it) }
                role?.vid ?: "还没选角色"
            },
            WarmStart.Step("档位模型") {
                val opened = role
                if (opened == null || TierGraph.has(opened, tier())) null
                else if (freeMemory() <= BUILD_FREE_BYTES) "内存偏紧，留到开始变声时"
                else {
                    val ready = TierGraph.ensure(context, opened, tier())
                    role = ready
                    if (TierGraph.has(ready, tier())) "补好了" else "补不出来"
                }
            },
            WarmStart.Step("模型缓存") { buildMissingCaches(baseModels, role, stillWanted) },
            WarmStart.Step("快速声码器") { role?.let { prepareFast(it, stillWanted) } },
            WarmStart.Step("读入模型") {
                val files = baseModels.map { NativeOrtLoad.cacheOf(it) } +
                    listOfNotNull(role?.let { generatorOf(it) }?.let { (file, identity) -> NativeOrtLoad.cacheOf(file, identity) }, role?.indexBin)
                if (freeMemory() < files.sumOf { it.length() } + KEEP_FREE_BYTES) "内存偏紧，跳过"
                else "${WarmStart.readThrough(files, stillWanted) shr 20} MB"
            },
        )
    }

    /** 装好模型后的第一次变声最慢：每个模型都要从 .onnx 重新优化并另存一遍。这里趁空闲先做掉，一次一个，建完就关。 */
    private fun buildMissingCaches(baseModels: List<File>, role: StreamQdqRole?, stillWanted: () -> Boolean): String {
        val env = OrtEnvironment.getEnvironment()
        var built = 0
        for (file in baseModels.filterNot { NativeOrtLoad.isCached(it) }) {
            if (!stillWanted() || freeMemory() < BUILD_FREE_BYTES) return "新建 $built 份，其余留到开始变声时"
            NativeOrtLoad.create(env, file) { cpuSessionOptions(1) }.closeOwned()
            built++
        }
        val (file, identity) = role?.let(::generatorOf) ?: return "新建 $built 份"
        if (!NativeOrtLoad.isCached(file, identity)) {
            if (!stillWanted() || freeMemory() < BUILD_FREE_BYTES) return "新建 $built 份，生成器留到开始变声时"
            // 与引擎用同一本额度账，占不到（正有别的会话在用）就不建。
            val owner = OwnedGenerator.reserve(GeneratorBudget.process, "warm", 0L, closer = { s: OrtSession -> s.closeOwned() }) {
                NativeOrtLoad.create(env, file, identity) { cpuSessionOptions(1) }
            } ?: return "新建 $built 份，生成器留到开始变声时"
            owner.close()
            built++
        }
        return if (built == 0) "都已就绪" else "新建 $built 份"
    }

    /** T-189：切出前半张图、核对权重、建好缓存；这样第一次用快速声码器时不用等。 */
    private fun prepareFast(role: StreamQdqRole, stillWanted: () -> Boolean): String {
        val front = try {
            FastVoice.prepare(role, role.generatorFor(tier())).front
        } catch (e: Exception) {
            return "用不上（${e.message}）"
        }
        if (NativeOrtLoad.isCached(front.file, front.identity)) return "已就绪"
        if (!stillWanted() || freeMemory() < BUILD_FREE_BYTES) return "切好了，缓存留到开始变声时"
        val owner = OwnedGenerator.reserve(GeneratorBudget.process, "warm", 0L, closer = { s: OrtSession -> s.closeOwned() }) {
            NativeOrtLoad.create(OrtEnvironment.getEnvironment(), front.file, front.identity) { cpuSessionOptions(1) }
        } ?: return "切好了，缓存留到开始变声时"
        owner.close()
        return "备好了"
    }

    /** 引擎按当前档位会加载的那张基础图，以及它的缓存身份。 */
    private fun generatorOf(role: StreamQdqRole): Pair<File, String?> {
        val source = role.generatorFor(tier())
        val used = PhaseLock.prepare(source, role.generatorSha256(source)) ?: source
        return used to PhaseLock.cacheIdentity(source, used, role.generatorSha256(source))
    }

    private fun tier(): NativeEngineConfig.Tier = NativeEngineConfig.Tier.fromPref(core.prefs.getString("tier", "standard"))

    private fun freeMemory(): Long = freeMemoryBytes(context)

    companion object {
        /** 角色或基础模型变了以后等这么久再动手，让界面先画完。 */
        const val SETTLE_MS = 1_500L

        /** 从 .onnx 优化并另存一份 HuBERT（约 120 MB）的峰值占用，留足余量。 */
        private const val BUILD_FREE_BYTES = 1_200L shl 20
        private const val KEEP_FREE_BYTES = 512L shl 20
    }
}

/** 离系统开始清理后台应用还有多少余量。 */
internal fun freeMemoryBytes(context: Context): Long {
    val info = ActivityManager.MemoryInfo()
    context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(info)
    return if (info.lowMemory) 0L else info.availMem - info.threshold
}
