package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 app/src/main/kotlin/com/taocrypt/micmask/QnnVocoder.kt 的 qnnOpts（:301-314），
 *  与 app/src/main/kotlin/com/taocrypt/micmask/QnnHubert.kt 的 knownBad/markBad（:146-148）与
 *  6031/6033 码表（:154-161）的思想），
 * 改动清单：QnnVocoder 的 writeGraph（dec 改写）与 QnnHubert 的 rewrite（dyn8 改写）不移植——
 * M3 的 QNN 路径是整图会话（_stream_qdq.onnx 原样进 QNN EP），不做图手术；
 * qnnOpts 的会话选项按整图口径改写（context_file_path 指向整图上下文缓存）；
 * 失败记忆按“模型 + SoC + QNN 版本 + 架构”记 .json（与 QnnHubert 的 knownBad 同构）；
 * L.* 日志改为 android.util.Log。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import java.io.File

/**
 * QNN EP 整图会话（M3 的 QNN 路径）。
 *
 * 与 MicMask 的区别：MicMask 的 QNN 路径是“拆分后 dec 上 NPU”（QnnVocoder.writeGraph 改写 dec 图）；
 * M3 是“整图上 NPU”（_stream_qdq.onnx 原样进 QNN EP，由 ORT 在端侧生成上下文并缓存）。
 * 首次生成约数秒（MicMask qnntest-4-ort129 历史记录：缓存生成 6.6–9.1 s、加载 173–204 ms），
 * 缓存命中后只加载。T-108 N1：缓存与失败记录按完整身份键存放在私有 noBackupFilesDir/qnn/v2/<K>/，
 * 失败按类别冷却（不支持 24 h、临时错误指数退避），不再按文件名永久拉黑。
 *
 * ORT Java 1.22.0 的 QNN EP 入口与 provider option 键名须主体合入时以 libs/onnxruntime-qnn-1.22.0.jar
 * 实际 API 逐行核对（U-M3-02）；若 1.22 的方法名与 1.29 不同，以 jar 实测为准，不得按本文件的推测硬编。
 */
internal object NativeQnn {
    private const val TAG = "WhaleNativeQnn"

    /** 只放影响编译的 QNN EP 选项；V79 不硬填 htp_arch（ORT 1.22 枚举不含 79），交给 HTP 后端自动识别。 */
    val EP_OPTIONS: Map<String, String> = mapOf(
        "htp_performance_mode" to "burst",
        "enable_htp_fp16_precision" to "1",
    )

    /**
     * QNN 准备结果（T-108 N1）：组件目录、架构，以及完整身份键 [key]（null = 关键身份缺失，跳过持久复用）。
     * 上下文缓存与失败记录都在 [cacheRoot]/<key>/ 下，组件目录只读。
     */
    class QnnContext(
        /** QnnPack 下载的组件目录（qnn-2.42.0-<arch>）。 */
        val dir: File,
        val arch: String,
        val cacheRoot: File?,
        val key: String?,
    ) {
        /** T-108 N2：本次建会话的方式（HIT = 以缓存上下文加载 / COLD = 从实际图冷编译）与耗时，供遥测。 */
        @Volatile var openMode: String = ""
        @Volatile var openMs: Long = 0L
        @Volatile var profileFile: File? = null
    }

    /**
     * 准备 QNN：解析架构 → 找已下载目录 → **逐个核对五个库的完整摘要** → 算完整身份键 → 查失败冷却。
     * 未下载 / 非已知骁龙 / 组件校验失败 / 冷却中时抛 NativeEngineException（调用方回退 CPU 并显示原因）。
     */
    fun prepare(config: NativeEngineConfig, identity: (arch: String, libsDigest: String) -> QnnIdentity?): QnnContext {
        val ctx = config.qnnContext
            ?: throw NativeEngineException("QNN 需要应用 Context（NativeEngineConfig.qnnContext 未传）")
        val arch = QnnPack.deviceArch()
            ?: throw NativeEngineException("本机不是已知骁龙机型，QNN 不可用（QnnPack.deviceArch() == null）")
        if (!QnnPack.verified(arch)) {
            Log.w(TAG, "QNN 架构 $arch 未真机验证（仅 V75 验证过），按本机实测准入，失败即回退")
        }
        val dirs = QnnPack.appDirs(ctx, arch, allowInternal = false)
        val dir = QnnPack.installedDir(dirs, arch)
            ?: throw NativeEngineException("QNN 运行库未下载（架构 $arch），请先在设置页下载 QNN 组件")
        QnnPack.verifyFiles(dir, QnnPack.files(arch))?.let { throw NativeEngineException("QNN 组件校验失败：$it，请重新下载") }
        runCatching { QnnContextCache.dropLegacy(dir) }
        val root = QnnContextCache.root(ctx.noBackupFilesDir)
        val key = runCatching { identity(arch, QnnCacheKey.libsDigest(QnnPack.files(arch).associateWith { QnnPack.expectedSha256(it) })) }
            .getOrNull()?.let(QnnCacheKey::of)
        if (key != null) {
            // T-110 P2-N3：冷却已过（或被用户清除）时，旧的负放置结论一并作废，本次重新探测。
            QnnContextCache.activeCooldown(root, key, System.currentTimeMillis())?.let { failure ->
                throw NativeEngineException("本机 QNN 此模型处于冷却期（${failure.failureClass}，${failure.stage}），已回退 CPU")
            }
        } else {
            Log.w(TAG, "QNN 身份不完整：本次不读写持久缓存与失败记录")
        }
        return QnnContext(dir, arch, root, key)
    }

    /**
     * 建 QNN EP 整图会话（T-108 N1）：
     * - `ep.context_*` 是 **SessionOptions 配置项**（ORT 1.22 会话键），不再错塞进 `addQnn`；
     * - 每次尝试都由 [mk] 新建选项，失败只关一次（[NativeOrtLoad.create] 的路径直载与所有权封装），不走 .ort 优先路径；
     * - 同一键单飞；命中时以 `ctx.onnx` 作模型加载，加载失败只淘汰本键产物、从实际图冷建至多一次；
     * - 冷建时把上下文写进同卷临时目录，确认 EPContext 完整后整代原子发布；成功清掉本键失败记录，失败按类别记冷却。
     */
    fun openSession(env: OrtEnvironment, qnn: QnnContext, model: File, mk: () -> OrtSession.SessionOptions): OrtSession =
        openOwned(qnn, model) { graph, contextOut -> create(env, qnn, graph, contextOut, mk) }

    /**
     * T-110 P1-5：[openSession] 的缓存与所有权流程（会话类型抽象掉，单测用假会话逐点注入失败）。
     * [create] 成功返回之后只剩缓存记账：发布 / 写清单 / 改名 / 清记录的任何文件错误都只让本次不复用缓存，
     * 会话照常返回给调用方，绝不因此丢掉一张已经打开、没人关的会话。
     */
    internal fun <S : Any> openOwned(qnn: QnnContext, model: File, create: (graph: File, contextOut: File?) -> S): S {
        val key = qnn.key
        val root = qnn.cacheRoot
        val t0 = System.nanoTime()
        synchronized(QnnCacheKey.lockFor(key ?: model.absolutePath)) {
            if (key != null && root != null) {
                val hit = runCatching { QnnContextCache.lookup(root, key) }.getOrNull()
                if (hit != null) {
                    val s = runCatching { create(hit, null) }
                        .onFailure {
                            Log.w(TAG, "QNN 上下文缓存加载失败，淘汰本键并冷建一次：${it.message}")
                            QnnContextCache.invalidate(root, key)
                        }.getOrNull()
                    if (s != null) {
                        bookkeeping {
                            QnnContextCache.markHit(root, key)
                            QnnContextCache.clearFailure(root, key)
                        }
                        qnn.openMode = "HIT"
                        qnn.openMs = (System.nanoTime() - t0) / 1_000_000
                        return s
                    }
                }
            }
            val staged = if (key != null && root != null) runCatching { QnnContextCache.stage(root, key) }.getOrNull() else null
            val s = try {
                create(model, staged)
            } catch (t: Throwable) {
                staged?.parentFile?.let { runCatching { it.deleteRecursively() } }
                recordFailure(qnn, "compile", t)
                throw t
            }
            if (key != null && root != null) {
                bookkeeping {
                    if (staged != null && QnnContextCache.publish(root, key, staged)) QnnContextCache.prune(root, setOf(key))
                }
                bookkeeping { QnnContextCache.clearFailure(root, key) }
            }
            qnn.openMode = "COLD"
            qnn.openMs = (System.nanoTime() - t0) / 1_000_000
            return s
        }
    }

    /** 会话已经打开之后的缓存记账：失败只记日志、停用本次复用，不影响会话。 */
    private inline fun bookkeeping(block: () -> Unit) {
        runCatching(block).onFailure { Log.w(TAG, "QNN 缓存记账失败，本次不复用：${it.message}") }
    }

    private fun create(env: OrtEnvironment, qnn: QnnContext, model: File, contextOut: File?, mk: () -> OrtSession.SessionOptions): OrtSession =
        NativeOrtLoad.create(env, model.absolutePath) {
            mk().apply {
                // T-110 P1-5：addQnn / 配置项抛错时选项在这里就关掉，不留到没人接手。
                closeOnFailure {
                    if (contextOut != null) {
                        addConfigEntry("ep.context_enable", "1")
                        addConfigEntry("ep.context_file_path", contextOut.absolutePath)
                        addConfigEntry("ep.context_embed_mode", "1")
                    }
                    addQnn(EP_OPTIONS + ("backend_path" to File(qnn.dir, "libQnnHtp.so").absolutePath))
                    // T-108 N2：只在首次准入（本键还没有放置证据）时开短 profile；admit 跑完探针即 endProfiling 并删除文件。
                    qnn.profileFile?.let { enableProfiling(it.absolutePath) }
                }
            }
        }

    /** 本键是否还需要采集放置证据（没有落盘证据、或关键身份缺失）。需要时返回 profile 文件前缀。 */
    fun profilePrefixIfNeeded(qnn: QnnContext, cacheDir: File): File? {
        val known = if (qnn.key != null && qnn.cacheRoot != null) QnnContextCache.readPlacement(qnn.cacheRoot, qnn.key) else null
        if (known != null) return null
        val dir = File(cacheDir, "qnn-profile").apply { mkdirs() }
        return File(dir, "probe-${qnn.key?.take(16) ?: "nokey"}-${System.nanoTime()}").also { qnn.profileFile = it }
    }

    /**
     * T-108 N2（规格 3.1 探测方法）：判定生成器的实际放置。已有落盘证据直接用；否则用固定有声音高、非零特征与合法 ph0
     * 跑 [PROBE_RUNS] 次（不含建图与预热），endProfiling 后在本线程（非实时）解析并删除 profile 文件。
     * CPU_ONLY 记「零分区」冷却；UNKNOWN 不落盘、不标 NPU。
     */
    fun admit(env: OrtEnvironment, qnn: QnnContext, session: OrtSession, emb: Int, hasPh0: Boolean): ProviderProfile.Result {
        val key = qnn.key
        val root = qnn.cacheRoot
        if (key != null && root != null) QnnContextCache.readPlacement(root, key)?.let { return it }
        val prefix = qnn.profileFile ?: return ProviderProfile.unknown("本次未开 profile")
        var path: String? = null
        val result = try {
            val probe = com.rvc.app.pthimport.ModelCheck.voicedProbe(emb)
            repeat(PROBE_RUNS) { runProbe(env, session, probe, emb, hasPh0) }
            path = session.endProfiling()
            ProviderProfile.parseFile(path?.let(::File))
        } catch (t: Throwable) {
            ProviderProfile.unknown("探针运行失败：${t.message ?: t.javaClass.simpleName}")
        } finally {
            qnn.profileFile = null
            path?.let { runCatching { File(it).delete() } }
            prefix.parentFile?.listFiles { f -> f.name.startsWith(prefix.name) }?.forEach { runCatching { it.delete() } }
        }
        if (key != null && root != null) {
            QnnContextCache.writePlacement(root, key, result)
            if (result.placement == ProviderProfile.Placement.CPU_ONLY) {
                recordFailure(qnn, "placement", null, QnnFailurePolicy.FailureClass.UNSUPPORTED)
            }
        }
        Log.i(TAG, "QNN 放置判定：${result.summary()}")
        return result
    }

    const val PROBE_RUNS = 3

    private fun runProbe(env: OrtEnvironment, session: OrtSession, probe: Triple<FloatArray, LongArray, FloatArray>, emb: Int, hasPh0: Boolean) {
        val t = 100L
        val extra = ArrayList<ai.onnxruntime.OnnxTensor>()
        try {
            ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(probe.first), longArrayOf(1L, t, emb.toLong())).use { phone ->
                ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.LongBuffer.wrap(probe.second), longArrayOf(1L, t)).use { pitch ->
                    ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(probe.third), longArrayOf(1L, t)).use { pitchf ->
                        val inputs = hashMapOf("phone" to phone, "pitch" to pitch, "pitchf" to pitchf)
                        if (hasPh0 && PhaseLock.INPUT in session.inputNames) {
                            ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.FloatBuffer.allocate(1), longArrayOf(1L, 1L, 1L)).also { extra += it; inputs[PhaseLock.INPUT] = it }
                        }
                        session.run(inputs).use { }
                    }
                }
            }
        } finally {
            extra.forEach { runCatching { it.close() } }
        }
    }

    /** 按类别记失败（不落盘的类别直接忽略）；关键身份缺失时不写。记录本身失败只记日志，绝不盖掉原来的错误。 */
    fun recordFailure(qnn: QnnContext, stage: String, t: Throwable?, cls: QnnFailurePolicy.FailureClass = QnnFailurePolicy.classify(t)) {
        val key = qnn.key ?: return
        val root = qnn.cacheRoot ?: return
        runCatching {
            val now = System.currentTimeMillis()
            val next = QnnFailurePolicy.next(QnnContextCache.readFailure(root, key), key, stage, cls, now) ?: return
            QnnContextCache.writeFailure(root, next)
            Log.w(TAG, "QNN 失败已记录（${next.failureClass}，第 ${next.count} 次，冷却到 ${next.retryAfter}）：${t?.message}")
        }.onFailure { Log.w(TAG, "QNN 失败记录写不进去：${it.message}") }
    }

    /** 设置页「清除 NPU 失败记录」：所有键的失败记录、对应的负放置结论与旧版 bad.json，不经过会被冷却拦截的 prepare。 */
    fun clearFailures(context: android.content.Context): Int {
        var n = QnnContextCache.clearAllFailures(QnnContextCache.root(context.noBackupFilesDir))
        QnnPack.deviceArch()?.let { arch ->
            for (d in QnnPack.appDirs(context, arch, allowInternal = true)) n += runCatching { QnnContextCache.dropLegacy(d) }.getOrDefault(0)
        }
        return n
    }
}
