package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件结构移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 app/src/main/kotlin/com/taocrypt/micmask/LiveRvc.kt，2,463 行，
 *  与 app/src/main/kotlin/com/taocrypt/micmask/RvcSpeechGate.kt，87 行，
 *  与 app/src/main/kotlin/com/taocrypt/micmask/RvcRealtimePolicy.kt 的 RvcBlockOrder（:46-71），
 *  与 core/src/main/kotlin/micmask/core/Protect.kt，45 行），
 * 改动清单（有意为之，逐条说明）：
 *  1. 只移植 submit/emit/record/双执行器/serial/门限/档位/相位累进/ph0 的结构；
 *     MicMask 的 CpuPin/PerfHint 不直接移植，WhaleVC 采用本地 CpuTopology/CpuPin 与 AppAudioPreview 的 ADPF 接线；
 *     仍不移植声纹门（spk/SpeakerGate）、RvcTuning 测速、TierBoundary 换档试用、共振峰 PSOLA（post()）、
 *     响度跟随、输入/输出 TorchGate 降噪、RvcBacklog 积压压缩、Rvc27Admit 调度、targetWindow 统计；
 *  2. 输入泵不在本文件内：AppAudioPreview 的推理线程每 hop 调一次 submitHop()（见 §3.2 接线），
 *     本文件只负责“收到一 hop → 特征 → 合成 → 交 onOutput”；
 *  3. 输出不在本文件内写 AudioTrack：合成出的 PCM 经 onOutput 交给 AppAudioPreview 的 OutputSpscRing，
 *     由播放线程取走（单写者契约，见报告 §0.1 第 1 条）；
 *  4. 后端只有 ORT 整图与 QNN EP 整图（NativeQnn，§1.14）；NEON/QNN 分离声码器（VocoderSplit）不移植；
 *  5. L.* 日志全部改为 android.util.Log；MicMask 的 RvcReplayClock.percentile 改为本文件内的 pct()。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.os.Process
import android.util.Log
import com.rvc.app.NativeFailurePolicy
import java.io.File
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.cos

/**
 * Acquire a lease for the currently published generator without turning a publication race into
 * a silent feature-block drop. If the captured session has already begun retirement, reread the
 * volatile publication and retry against the new session while the engine is still running.
 */
internal fun <S : Any, L : Any> acquirePublishedGeneratorLease(
    leaseLock: Any,
    isRunning: () -> Boolean,
    activeGenerator: () -> S?,
    acquireLease: (S) -> L?,
): Pair<S, L>? = synchronized(leaseLock) {
    var session = activeGenerator() ?: return@synchronized null
    while (isRunning()) {
        acquireLease(session)?.let { return@synchronized session to it }
        if (!isRunning()) return@synchronized null
        val published = activeGenerator() ?: return@synchronized null
        if (published === session) return@synchronized null
        session = published
    }
    null
}

/** Runs on the feature worker. The gate examines fresh, pre-denoise PCM at the user's dBFS threshold. */
internal class NativeSpeechGate(private val fiveMs: Int, private val tailBlocks: Int) {
    init { require(fiveMs > 0 && tailBlocks >= 0) }
    enum class Decision { ACTIVE, SHORT, TAIL, QUIET }
    var peakDb = -120f
        private set
    private var remaining = 0

    fun reset() { remaining = 0 }

    fun inspect(pcm: FloatArray, samples: Int, thresholdDb: Float): Decision {
        require(samples in 1..pcm.size)
        val start = pcm.size - samples
        var pos = start
        // The model's history also contains the 5 ms before this block. A short sound can straddle the boundary.
        var previousSize = minOf(fiveMs, start)
        var previous = 0.0
        for (i in start - previousSize until start) previous += pcm[i] * pcm[i]
        var group = 0.0
        var groupSize = 0
        var peak20 = 0.0
        var peak10 = 0.0
        while (pos < pcm.size) {
            val n = minOf(fiveMs, pcm.size - pos)
            var energy = 0.0
            for (i in pos until pos + n) energy += pcm[i] * pcm[i]
            // Slide 10 ms by 5 ms so an onset split across a 20 ms boundary still registers.
            if (previousSize > 0) peak10 = maxOf(peak10, (previous + energy) / (previousSize + n))
            previous = energy
            previousSize = n
            group += energy
            groupSize += n
            pos += n
            if (groupSize == 4 * fiveMs || pos == pcm.size) {
                peak20 = maxOf(peak20, group / groupSize)
                group = 0.0
                groupSize = 0
            }
        }
        peakDb = (10 * log10(maxOf(peak10, peak20) + 1e-12)).toFloat()
        if (peakDb >= thresholdDb) {
            remaining = tailBlocks
            val standardDb = (10 * log10(peak20 + 1e-12)).toFloat()
            return if (standardDb >= thresholdDb) Decision.ACTIVE else Decision.SHORT
        }
        if (remaining == 0) return Decision.QUIET
        remaining--
        return Decision.TAIL
    }
}

/** The decoder's output covers the preceding overlap and this block. Even one PCM step can be a quiet consonant. */
internal fun hasZeroTail(input: FloatArray, samples: Int, overlap: Int): Boolean {
    val start = input.size - samples - overlap
    require(samples > 0 && overlap >= 0 && start >= 0)
    for (i in start until input.size) if (input[i] != 0f) return false
    return true
}

/** 在途块排序：容量 3 的信号量（MicMask RvcBlockOrder 全文移植，只改包名与类名）。 */
internal class NativeBlockOrder {
    class Block(val samples: Int, val waitNs: Long)
    private val capacity = 3
    private val slots = java.util.concurrent.Semaphore(capacity)
    val pending get() = capacity - slots.availablePermits()

    fun acquire(samples: Int): Block {
        require(samples > 0)
        if (slots.tryAcquire()) return Block(samples, 0L)
        val start = System.nanoTime()
        slots.acquire()
        return Block(samples, System.nanoTime() - start)
    }

    /** 在途不足 [cap] 块才放行，满了返回 null（调用方丢块补静音，不等名额）。 */
    fun tryAcquire(samples: Int, cap: Int): Block? {
        require(samples > 0)
        if (pending >= cap.coerceIn(1, capacity)) return null
        return if (slots.tryAcquire()) Block(samples, 0L) else null
    }

    fun finish() {
        check(pending > 0)
        slots.release()
    }
}

/**
 * 无声段保护（RVC 的 protect），实时变声用；与 RvcPipeline 第 6 步同一口径：
 *   w = (f0 > 0) ? 1 : protect；feat = 检索后特征 · w + 原特征 · (1 - w)
 * 只在检索开启（index_rate > 0）且 protect < 0.5 时有意义：清音 / 辅音 / 气声帧少用检索特征，
 * 减少咬字被检索「抹糊」、呼吸声被唱成音高。protect = 0.5 等于关闭（RVC 原版约定）。
 */
internal object NativeProtect {
    /** 同 MicMask Protect.applyFlat：原特征 [raw] 与 [phone] 同为 [t] 帧 × [ed] 维的平铺数组。返回被保护（混合）的帧数。 */
    fun applyFlat(phone: FloatArray, raw: FloatArray, ed: Int, t: Int, f0: FloatArray, protect: Float): Int {
        val w = protect.coerceIn(0f, 0.5f)
        var n = 0
        for (i in 0 until minOf(t, f0.size)) {
            if (f0[i] > 0f) continue
            val o = i * ed
            if (o + ed > phone.size || o + ed > raw.size) break
            for (j in 0 until ed) phone[o + j] = phone[o + j] * w + raw[o + j] * (1f - w)
            n++
        }
        return n
    }

    /** 【声学 A5】按帧权重：phone = raw + (phone − raw)·w[i]（w = 1 不动，0 = 完全用原特征）。返回被改动的帧数。 */
    fun applyWeights(phone: FloatArray, raw: FloatArray, ed: Int, t: Int, weights: FloatArray): Int {
        var n = 0
        for (i in 0 until minOf(t, weights.size)) {
            val w = weights[i].coerceIn(0f, 1f)
            if (w >= 1f) continue
            val o = i * ed
            if (o + ed > phone.size || o + ed > raw.size) break
            for (j in 0 until ed) phone[o + j] = raw[o + j] + (phone[o + j] - raw[o + j]) * w
            n++
        }
        return n
    }
}

/**
 * float → float 重采样到 48k（绝对时间轴），与注入口 RvcResampler.Stream 共用同一个 [RvcResampler.Core]，
 * 只省略最后 float→PCM16 的 clampToShort 一步。
 *
 * 为什么不用 RvcResampler.Stream：它输出 ShortArray（PCM16 @48k，含软削波），是为 writeRvcOutput
 * 的注入口设计的；引擎内部管线是 float（OutputSpscRing 是 FloatArray，见 AudioRingBuffers.kt），
 * 在 SOLA 拼接前量化成 PCM16 再转回 float 会丢精度、还会破坏淡化窗的连续性。
 *
 * 审查 E05：插值核默认 4 点三次插值，开发者开关 [RvcResampler.cubicEnabled] 可切回线性对照；
 * 两种插值共用时间轴，每块产出长度与旧线性实现逐块相同（40k 角色 14,000 → 16,800）。
 * 内核的扩展缓冲与中转缓冲只在遇到更大的块时增长一次；返回给 emit 的数组每块一份（与旧实现相同）。
 * 48k 角色不走本类（直通）；状态随引擎 start()/stop() 重置。
 */
internal class FloatResampler {
    private val core = com.rvc.app.RvcResampler.Core()
    private var scratch = FloatArray(0)

    fun reset() = core.reset()

    fun process(src: FloatArray, srcRate: Int): FloatArray {
        if (src.isEmpty()) return FloatArray(0)
        val need = core.maxOutputFor(src.size, srcRate)
        if (scratch.size < need) scratch = FloatArray(need)
        val count = core.processInto(src, src.size, srcRate, scratch, com.rvc.app.RvcResampler.cubicEnabled)
        return scratch.copyOf(count)
    }
}

/** Read-only lifecycle state for a generator-only role hot swap. */
sealed interface NativeHotSwapState {
    data object Idle : NativeHotSwapState
    data class Loading(val targetRoleId: String) : NativeHotSwapState
    data class Applied(val roleId: String) : NativeHotSwapState
    data class Fallback(val roleId: String, val reason: String) : NativeHotSwapState
}

internal data class NativeHotSwapRequest(
    val roleId: String,
    val roleDir: File,
    val onFallback: ((String) -> Unit)? = null,
    /** 新角色的实时参数：与新生成器在同一切换点生效（审查 B01）。null = 沿用当前参数。 */
    val params: LiveVoiceParams? = null,
    /** 请求时刻的参数快照；落地时若参数已被用户改过（不再是它）则不覆盖。 */
    val paramsBase: LiveVoiceParams? = null,
    /** T-107 A1：请求时刻的声纹修订（null = 无声纹）；与目标角色中心一起冻结进新驱动的快照键。 */
    val profileRev: String? = null,
)

/** Return a reason when the target generator cannot share the running feature contract. */
internal fun hotSwapCompatibilityReason(
    currentSampleRate: Int,
    targetSampleRate: Int,
    currentRoleVersion: Int,
    targetRoleVersion: Int,
    currentEmbeddingDim: Int,
    targetDeclaredEmbeddingDim: Int,
    targetMeasuredEmbeddingDim: Int,
): String? = when {
    targetSampleRate != currentSampleRate ->
        "角色采样率不兼容：当前 ${currentSampleRate}Hz，目标 ${targetSampleRate}Hz"
    targetRoleVersion != currentRoleVersion ->
        "角色版本不兼容：当前 v$currentRoleVersion，目标 v$targetRoleVersion"
    targetDeclaredEmbeddingDim != currentEmbeddingDim ->
        "角色特征维不兼容：当前 $currentEmbeddingDim，目标声明 $targetDeclaredEmbeddingDim"
    targetMeasuredEmbeddingDim != currentEmbeddingDim ->
        "角色生成器特征维不兼容：当前 $currentEmbeddingDim，目标实测 $targetMeasuredEmbeddingDim"
    else -> null
}

/**
 * 30 ms equal-power transition used only after a generator pointer publication.
 * The existing 50 ms SOLA/fixed-fade splice remains unchanged.
 */
internal object NativeHotSwapCrossfade {
    const val SAMPLE_RATE = 48_000
    const val FADE_MS = 30
    const val FADE_SAMPLES = SAMPLE_RATE * FADE_MS / 1_000

    fun apply(previousTail: FloatArray?, next: FloatArray): FloatArray {
        val out = next.copyOf()
        for (i in out.indices) out[i] = out[i].finiteOrZero().coerceIn(-1f, 1f)
        if (previousTail == null || out.isEmpty()) return out
        val count = minOf(FADE_SAMPLES, out.size, previousTail.size)
        val oldStart = previousTail.size - count
        for (i in 0 until count) {
            val old = previousTail[oldStart + i].finiteOrZero()
            val fresh = out[i].finiteOrZero()
            val theta = (PI * 0.5) * (i + 0.5) / count
            val oldWeight = cos(theta).toFloat()
            val newWeight = kotlin.math.sin(theta).toFloat()
            out[i] = (old * oldWeight + fresh * newWeight)
                .finiteOrZero()
                .coerceIn(-1f, 1f)
        }
        return out
    }

    private fun Float.finiteOrZero(): Float = if (isFinite()) this else 0f
}

/**
 * Serial shadow-loader coordinator. Loading is single-threaded to prevent rapid role clicks
 * from creating multiple ORT/QNN sessions at once. Publication is delegated to synExec, and
 * every candidate is generation-checked again at the frame-boundary task.
 */
internal class NativeRoleHotSwapCoordinator<C : Any>(
    private val load: (NativeHotSwapRequest, Long) -> C,
    private val applyExecutor: Executor,
    private val applyCandidate: (Long, C) -> C?,
    private val retireCandidate: (C) -> Unit,
    private val onState: (NativeHotSwapState) -> Unit,
    private val onFallback: (String, String) -> Unit,
    threadName: String = "whale-hotswap-load",
) {
    private class PendingCandidate<C : Any>(val value: C) {
        val retired = AtomicBoolean(false)
    }

    private val lock = Any()
    private val nextGeneration = AtomicLong(0L)
    private var currentGeneration = 0L
    private var stopped = false
    private val pending = Collections.newSetFromMap(IdentityHashMap<PendingCandidate<C>, Boolean>())
    private val loaderExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, threadName).apply { isDaemon = true }
    }
    private val retireExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "$threadName-retire").apply { isDaemon = true }
    }
    private val callbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "$threadName-callback").apply { isDaemon = true }
    }

    @Volatile
    var state: NativeHotSwapState = NativeHotSwapState.Idle
        private set

    fun request(request: NativeHotSwapRequest): Boolean {
        val generation: Long
        synchronized(lock) {
            if (stopped) return false
            generation = nextGeneration.incrementAndGet()
            currentGeneration = generation
            publishLocked(NativeHotSwapState.Loading(request.roleId))
        }
        return try {
            loaderExecutor.execute { loadOne(request, generation) }
            true
        } catch (t: Throwable) {
            fail(request, generation, t)
            false
        }
    }

    /** Invalidate in-flight work while keeping the coordinator reusable. */
    fun cancelPending() {
        val candidates: List<PendingCandidate<C>>
        synchronized(lock) {
            if (stopped) return
            currentGeneration = nextGeneration.incrementAndGet()
            candidates = pending.toList()
            pending.clear()
            publishLocked(NativeHotSwapState.Idle)
        }
        candidates.forEach(::retireAsync)
    }

    /** Stop accepting work; queued candidates are still retired exactly once. */
    fun shutdown() {
        val candidates: List<PendingCandidate<C>>
        synchronized(lock) {
            if (stopped) return
            stopped = true
            currentGeneration = nextGeneration.incrementAndGet()
            candidates = pending.toList()
            pending.clear()
            publishLocked(NativeHotSwapState.Idle)
        }
        loaderExecutor.shutdownNow()
        callbackExecutor.shutdownNow()
        candidates.forEach(::retireAsync)
    }

    /** Called only after the synth executor has stopped accepting apply tasks. */
    fun closeRetireExecutor() {
        retireExecutor.shutdown()
        runCatching { retireExecutor.awaitTermination(5, TimeUnit.SECONDS) }
        callbackExecutor.shutdown()
        runCatching { callbackExecutor.awaitTermination(5, TimeUnit.SECONDS) }
    }

    private fun loadOne(request: NativeHotSwapRequest, generation: Long) {
        try {
            if (!isCurrent(generation)) return
            val candidate = load(request, generation)
            val pendingCandidate = PendingCandidate(candidate)
            val accepted = synchronized(lock) {
                if (stopped || currentGeneration != generation) false
                else pending.add(pendingCandidate)
            }
            if (!accepted) {
                retireValue(candidate)
                return
            }
            try {
                applyExecutor.execute { applyOne(request, generation, pendingCandidate) }
            } catch (t: Throwable) {
                synchronized(lock) { pending.remove(pendingCandidate) }
                retireAsync(pendingCandidate)
                fail(request, generation, t)
            }
        } catch (t: Throwable) {
            fail(request, generation, t)
        }
    }

    fun isCurrent(generation: Long): Boolean = synchronized(lock) {
        !stopped && currentGeneration == generation
    }

    private fun applyOne(
        request: NativeHotSwapRequest,
        generation: Long,
        pendingCandidate: PendingCandidate<C>,
    ) {
        var retireNew = false
        var old: C? = null
        var fallback: String? = null
        synchronized(lock) {
            val wasPending = pending.remove(pendingCandidate)
            if (stopped || currentGeneration != generation || !wasPending) {
                retireNew = true
            } else {
                try {
                    old = applyCandidate(generation, pendingCandidate.value)
                    publishLocked(NativeHotSwapState.Applied(request.roleId))
                } catch (t: Throwable) {
                    retireNew = true
                    val why = reason(t)
                    fallback = why
                    publishLocked(NativeHotSwapState.Fallback(request.roleId, why))
                }
            }
        }
        if (retireNew) retireAsync(pendingCandidate)
        old?.let(::retireValue)
        fallback?.let { notifyFallback(request, generation, it) }
    }

    private fun fail(request: NativeHotSwapRequest, generation: Long, t: Throwable) {
        val why = reason(t)
        var notify = false
        synchronized(lock) {
            if (!stopped && currentGeneration == generation) {
                publishLocked(NativeHotSwapState.Fallback(request.roleId, why))
                notify = true
            }
        }
        if (notify) notifyFallback(request, generation, why)
    }

    private fun notifyFallback(request: NativeHotSwapRequest, generation: Long, why: String) {
        if (!isCurrent(generation)) return
        runCatching {
            callbackExecutor.execute {
                if (!isCurrent(generation)) return@execute
                runCatching { request.onFallback?.invoke(why) }
                if (isCurrent(generation)) runCatching { onFallback(request.roleId, why) }
            }
        }
    }

    private fun publishLocked(next: NativeHotSwapState) {
        state = next
        onState(next)
    }

    private fun retireAsync(candidate: PendingCandidate<C>) {
        if (!candidate.retired.compareAndSet(false, true)) return
        try {
            retireExecutor.execute { runCatching { retireCandidate(candidate.value) } }
        } catch (_: Throwable) {
            runCatching { retireCandidate(candidate.value) }
        }
    }

    private fun retireValue(candidate: C) {
        try {
            retireExecutor.execute { runCatching { retireCandidate(candidate) } }
        } catch (_: Throwable) {
            runCatching { retireCandidate(candidate) }
        }
    }

    private fun reason(t: Throwable): String =
        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
}

/**
 * 原生流式 RVC 推理引擎（MicMask LiveRvc 的 WhaleVC 形态）。
 *
 * 数据流（48k 端到端）：
 *   AppAudioPreview 推理线程 --(每 hop 一次 BLOCK_S 采样 @48k)--> submitHop()
 *     → history（NativeCaptureWindow，WIN48=48,960）→ featExec：门限 → 下变频 → HuBERT → F0
 *     → synExec：runNetG（ORT 整图 / QNN EP 整图）→ 相位累进 → SOLA/固定淡化 emit
 *     → onOutput(ShortArray @48k) → AppAudioPreview OutputSpscRing → 播放线程 → AudioTrack + writeRvcOutput
 *
 * 线程模型：featExec 与 synExec 各一条单线程执行器（MicMask LiveRvc.kt:532-535 同构）；
 * serial=true 时特征线程等合成线程做完才接下一块（CountDownLatch，MicMask submit 同款）。
 * 引擎内部不碰 AudioRecord/AudioTrack/注入，不开写线程。
 */
internal fun resolveHubertDim(
    netGEmb: Int,
    availableOutputs: Map<String, Int>,
    hasV1HeadFile: Boolean,
): Int = when {
    netGEmb == 256 && hasV1HeadFile -> 256
    netGEmb == 256 && availableOutputs["feat9"] == 256 -> 256
    netGEmb == 768 && availableOutputs["feat"] == 768 -> 768
    else -> throw NativeEngineException(
        if (netGEmb == 256) "v1 角色需要 HuBERT feat9 256维输出或 hubert-feat9-v1.onnx 特征头"
        else "生成器 phone 维 $netGEmb 与 HuBERT 可用输出 $availableOutputs 不匹配"
    )
}

class NativeRvcEngine(
    private val config: NativeEngineConfig,
    private val filesDir: File,
    /** 合成出的 PCM（@48k，float）交给调用方（AppAudioPreview 的 OutputSpscRing）。只在 synExec 线程内调用。 */
    private val onOutput: (FloatArray) -> Unit,
    /** 状态/错误文案（UI 可直接展示；不得把原始堆栈直接展示给用户）。 */
    private val onStatus: (String) -> Unit,
    private val telemetry: AudioTimelineTelemetry? = null,
    private val ringProbe: AudioTimelineTelemetry.RingProbe? = null,
    private val appContext: android.content.Context? = null,
    /**
     * 离线文件变声专用的独立后级机架（自有句柄，只在本引擎合成线程上用）。
     * null = 实时会话，照旧走全局后级单例 [com.rvc.app.EchidnaRack.processPost]。
     */
    private val detachedPostRack: com.rvc.app.EchidnaRack.Detached? = null,
    /**
     * 复审 #6：三个执行线程全部退出、会话关闭之后调用一次（离线转换用它释放自有后级机架与会话租约）。
     * 在任何线程上都只执行一次；引擎从未启动时 [stop] 之后同样会调用。
     */
    private val onWorkersExited: (() -> Unit)? = null,
) {
    private class GeneratorSession(
        val role: StreamQdqRole,
        val ort: OrtSession,
        val qnn: OrtSession?,
        val qnnContext: NativeQnn.QnnContext?,
        val index: FaissIvfIndex?,
        val embeddingDim: Int,
        /** P0：选中生成器图的帧数 L（标准 / 高级档图 35，省电档图 55）。 */
        val frames: Int,
        /** P0：该图的实际输出采样率（pthkit 模板为 48k），与角色训练率 role.sr 无关。 */
        val outputSampleRate: Int,
        /** 热切换候选携带的新角色参数（初始生成器为 null）。 */
        val params: LiveVoiceParams? = null,
        val paramsBase: LiveVoiceParams? = null,
        /** T-107 A1：随这个生成器一起生效的 D1 驱动（非实时侧预建）；特征线程每块按租到的会话读一次。 */
        initialDriver: AdaptiveFrameDriver? = null,
        /** T-108 N2：QNN 候选的放置证据（只有 npuEvidence 才会留下 qnn 会话、才标 NPU）。 */
        initialPlacement: ProviderProfile.Result? = null,
    ) {
        /**
         * T-108 N2：候选（NPU）与基础 QDQ 分开计数的路由束。合成线程只 acquire / release；撤销、关闭由控制线程做，
         * 等在用的 run 真实退出后只关一次并归还额度。
         */
        @Volatile var candidate: CandidateLease<OrtSession> = CandidateLease(null) {}
            private set
        @Volatile var candidateCtx: NativeQnn.QnnContext? = null
            private set
        @Volatile var placement: ProviderProfile.Result? = initialPlacement
            private set

        fun installCandidate(session: OrtSession, ctx: NativeQnn.QnnContext?, evidence: ProviderProfile.Result, onClosed: () -> Unit) {
            candidateCtx = ctx
            placement = evidence
            candidate = CandidateLease(session) { s ->
                runCatching { s.closeOwned() }
                runCatching { onClosed() }
            }
        }

        @Volatile var driver: AdaptiveFrameDriver? = initialDriver
        /** T-107 C1：关闭后归还额度的回调（只调用一次，随 closed CAS）。 */
        @Volatile var onClosed: (() -> Unit)? = null
        /**
         * 【声学 A3】相位锁定是否真正生效：改写后的模型声明了 ph0 输入（PhaseLock.prepare 失败时回退原模型，没有 ph0）。
         * T-108 N2：候选由同一张相位改写图建会话，相位接口与基础图一致。
         */
        private val ortPhaseLocked = PhaseLock.INPUT in ort.inputNames
        val phaseLocked: Boolean get() = ortPhaseLocked
        private val users = AtomicInteger(0)
        private val closeLock = Any()
        private val closeRequested = AtomicBoolean(false)
        private val closed = AtomicBoolean(false)

        fun acquire(): Boolean = synchronized(closeLock) {
            if (closeRequested.get() || closed.get()) return false
            users.incrementAndGet()
            true
        }

        fun release() {
            check(users.get() > 0) { "生成器会话引用计数下溢" }
            users.decrementAndGet()
        }

        /** Must run off the realtime worker; waits for already-enqueued synth work to leave. */
        fun closeWhenIdle() {
            var interrupted = false
            synchronized(closeLock) { closeRequested.set(true) }
            while (users.get() > 0) {
                try {
                    Thread.sleep(1L)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (closed.compareAndSet(false, true)) {
                // 基础租约已清零：候选不会再有在用的 run，立即关（只关一次，并归还它的额度）。
                runCatching { candidate.retire(0L) }
                runCatching { ort.closeOwned() }
                // T-107 C1：会话真正关闭后才归还生成器额度（待关闭的实例也占额度）。
                runCatching { onClosed?.invoke() }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private class PendingF0(val session: OrtSession) {
        private val closed = AtomicBoolean(false)
        fun close() {
            if (closed.compareAndSet(false, true)) runCatching { session.closeOwned() }
        }
    }

    /** Keeps a generator session alive from feature capture until its queued synth frame exits. */
    private inner class GeneratorLease(private val session: GeneratorSession) {
        private val lock = Any()
        private var started = false
        private var released = false

        fun start(): Boolean = synchronized(lock) {
            if (released) return false
            started = true
            true
        }

        fun cancel() {
            synchronized(lock) {
                if (started || released) return
                released = true
                session.release()
                generatorLeases.remove(this)
            }
        }

        fun release() {
            synchronized(lock) {
                if (released) return
                released = true
                session.release()
                generatorLeases.remove(this)
            }
        }
    }

    companion object {
        const val TAG = "WhaleNativeRvc"
        const val SR = 48000
        const val T = 100                 // 流式窗口帧数（10 ms/帧）
        const val UPP = SR / 100          // 480
        const val XF_FR = 5               // 交叉淡化帧数（50 ms）
        /** T-108 N2：失速控制线程的读槽周期（规格：≤ 20 ms）。 */
        const val ROUTE_TICK_MS = 20L
        /** RMVPE 解码阈值（与 F0FrontEnds 的默认 thred 同值）：C3 清浊双阈按它标定。 */
        const val RMVPE_THRESHOLD = 0.03f
        const val WIN48 = (T * UPP) + 960 // 1.02 s @48k（让 HuBERT 正好出 50 帧）
        /** 同时在途（已受理未完成）的块数上限；窗口缓冲环按它配额（见 FeatureWindowPool）。 */
        const val MAX_IN_FLIGHT = 3
        const val GATE_DB = -60f
        const val GATE_MAX = -40f
        const val GATE_HOLD = 2
        const val FEAT_THREADS = 3
        const val SYN_THREADS = 4
        /** 重叠区采样数 XF = XF_FR × UPP = 2400（50 ms）。 */
        const val XF = XF_FR * UPP
        /** HuBERT 输入采样数 WIN48/3 = 16320。 */
        const val HUBERT_IN = WIN48 / 3
    }

    @Volatile var running = false
        private set

    /**
     * 实时音色参数（PR-D2a / P2-13）：UI 线程整体替换不可变快照，特征线程每块开头读一次。
     * 不触碰 Oboe 回调、输出环写者或热切换代际闸门。
     */
    private val liveParamsCell = SnapshotCell(LiveVoiceParams.from(config))
    private val liveParams: LiveVoiceParams get() = liveParamsCell.value

    fun updateLiveParams(params: LiveVoiceParams) {
        liveParamsCell.set(params)
    }

    fun currentLiveParams(): LiveVoiceParams = liveParams

    private val _hotSwapState = MutableStateFlow<NativeHotSwapState>(NativeHotSwapState.Idle)
    val hotSwapState: StateFlow<NativeHotSwapState> = _hotSwapState.asStateFlow()

    @Volatile var lastFeatMs = 0L; private set
    @Volatile var lastSynMs = 0L; private set
    @Volatile var lastLagMs = 0L; private set
    @Volatile var lagP50Ms = 0L; private set
    @Volatile var monotonicLagP50Ms = 0L; private set
    @Volatile var inferenceBlockMs = 0L; private set
    private val lagMedianScratch = LongArray(30)
    private val monoLagMedianScratch = LongArray(30)
    @Volatile var dropped = 0L; private set
    @Volatile var gated = 0L; private set
    /** T-108 N2：后端标签只认放置证据（NPU / NPU+CPU / CPU），不再在建会话或 run 成功后宣称 QNN。 */
    @Volatile var backendInUse: String = "CPU"; private set
    /** T-108 N2：失速回落闭环——每 ≤ 20 ms 驱动 C1 状态机的控制线程、合成线程写的测量槽与当前路由代次。 */
    private val routeSlots = RouteSlots()
    @Volatile private var routeController: RouteController? = null
    @Volatile private var routeLoop: RouteLoop? = null
    @Volatile private var routeEpochNow: Long = 0L
    @Volatile private var routeExec: java.util.concurrent.ScheduledExecutorService? = null
    /** 合成线程单写：本块候选是否硬错（写进测量槽后清零）。 */
    private var synHardError = false

    private fun ensureRouteExec(): java.util.concurrent.ScheduledExecutorService = synchronized(routeSlots) {
        routeExec ?: java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "whale-route-ctl").apply { isDaemon = true }
        }.also { exec ->
            routeExec = exec
            // 与遥测开关解耦：关遥测照样回落。控制线程只读数值槽、改路由标志，不碰音频环、不做推理。
            exec.scheduleAtFixedRate({ runCatching { routeLoop?.step(System.nanoTime() / 1_000_000) } }, ROUTE_TICK_MS, ROUTE_TICK_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    /** 候选已装好且有放置证据：开一个新路由代次，交给控制线程盯失速。 */
    private fun activateCandidate(session: GeneratorSession) {
        if (!session.candidate.present) return
        val controller = RouteController(config.tier.blockMs.toLong())
        controller.beginProbe()
        routeEpochNow = controller.activate()
        routeController = controller
        val h = config.tier.blockMs.toLong()
        routeLoop = RouteLoop(
            controller, routeSlots,
            onFallback = { reason ->
                session.candidate.revoke()
                backendInUse = "CPU"
                onStatus("NPU 失速（${reason.name}），已回落 CPU")
            },
            onStuck = {
                session.candidate.revoke()
                onStatus("NPU 推理超过 4 倍块长仍未返回，已停止向它投递；若持续无声请停止后重新开启")
            },
            onCpuConfirmed = {
                // 首个合格 CPU 块已送达：等候选在用的 run 退出后关闭并归还额度（控制线程，不在合成线程等）。
                routeExec?.execute { session.candidate.retire(4 * h) }
            },
        )
        session.candidate.route()
        ensureRouteExec()
    }

    /** 切角色前先退当前候选：等 run 真实退出、归还额度；等不到就拒绝热切（不并发关正在 run 的会话）。 */
    private fun retireCandidateForSwap(session: GeneratorSession) {
        if (!session.candidate.present) return
        routeLoop = null
        routeController?.stop()
        if (!session.candidate.retire(4L * config.tier.blockMs)) {
            throw NativeEngineException("NPU 调用超过 4 倍块长未返回，暂不能热切，请停止后重新开启")
        }
        backendInUse = "CPU"
    }

    /** 热切生效后按余量在后台探测新角色的候选（额度不够就等旧角色退完，最多约 5 s）。 */
    private fun probeCandidateLater(session: GeneratorSession) {
        if (config.backend != NativeEngineConfig.BackendPreference.QNN) return
        ensureRouteExec().execute {
            if (!running || activeGenerator !== session || session.candidate.present) return@execute
            var token: GeneratorBudget.Token? = null
            for (i in 0 until 50) {
                token = generatorBudget.tryAcquire("candidate")
                if (token != null || !running || activeGenerator !== session) break
                Thread.sleep(100L)
            }
            val tk = token ?: run {
                if (running) onStatus("生成器会话额度不足（旧角色仍在退出），本角色暂用 CPU")
                return@execute
            }
            var installed = false
            try {
                val genFile = session.role.generatorFor(config.tier)
                val forUse = if (config.phaseLock) PhaseLock.prepare(genFile, session.role.generatorSha256(genFile)) ?: genFile else genFile
                val ctx = NativeQnn.prepare(config.copy(roleDir = session.role.dir)) { arch, libs ->
                    qnnIdentity(session.role, genFile, forUse, session.frames, session.outputSampleRate, session.embeddingDim, arch, libs)
                }
                config.qnnContext?.cacheDir?.let { NativeQnn.profilePrefixIfNeeded(ctx, it) }
                val q = NativeQnn.openSession(env, ctx, forUse) { sessionOptions(effS) }
                val evidence = NativeQnn.admit(env, ctx, q, session.embeddingDim, hasPh0 = forUse != genFile)
                qnnPlacement = evidence
                qnnOpenInfo = "${ctx.openMode} ${ctx.openMs}ms · ${ctx.arch} · K=${ctx.key?.take(12) ?: "无（不复用）"}"
                if (!evidence.npuEvidence || !running || activeGenerator !== session) {
                    runCatching { q.closeOwned() }
                    if (running) onStatus("NPU 未证实承担计算（${evidence.summary()}），本角色用 CPU")
                    return@execute
                }
                session.installCandidate(q, ctx, evidence) { generatorBudget.release(tk) }
                installed = true
                activateCandidate(session)
                backendInUse = ProviderProfile.backendLabel(evidence)
            } catch (t: Throwable) {
                if (running) onStatus("NPU 候选未启用：${t.message ?: t.javaClass.simpleName}")
            } finally {
                if (!installed) generatorBudget.release(tk)
            }
        }
    }

    /** T-108 N2：最近一次 QNN 准入的放置证据与建会话方式（遥测用）。 */
    @Volatile private var qnnPlacement: ProviderProfile.Result? = null
    @Volatile private var qnnOpenInfo: String = ""

    private lateinit var role: StreamQdqRole
    private lateinit var env: OrtEnvironment
    private var hubert: OrtSession? = null
    private var f0Session: OrtSession? = null
    private var netGOrt: OrtSession? = null
    private var netGQnn: OrtSession? = null
    private var hubertEmb = 768
    private var netGEmb = 768
    private var index: FaissIvfIndex? = null
    private var f0KindInUse = 0
    private val f0SwapLock = Any()
    private val generatorLeaseLock = Any()
    private val pendingF0Sessions = ConcurrentHashMap.newKeySet<PendingF0>()
    @Volatile private var activeGenerator: GeneratorSession? = null
    private val generatorLeases = ConcurrentHashMap.newKeySet<GeneratorLease>()
    private var hotSwapCoordinator: NativeRoleHotSwapCoordinator<GeneratorSession>? = null

    private val history = NativeCaptureWindow(WIN48)
    private val windowPool = FeatureWindowPool(MAX_IN_FLIGHT, WIN48)
    /** 【性能 P3】特征线程独占：HuBERT 特征包装与 f0 对齐缓冲按会话复用，不再每块新建。 */
    private var hubertFeatureCache: Pair<OrtSession, HubertFeature>? = null
    private val f0Scratch = FloatArray(T)
    /** 【声学 A2】F0 后处理（特征线程单写者）与本次会话的声学开关。 */
    private val f0Refiner = F0Refiner(T)
    /** 【声学 A5】按帧检索 / 保护的缓冲（特征线程独占）。 */
    private val frameEnergy = FloatArray(T)
    private val frameEnergySort = FloatArray(T)
    private val frameLowEnergy = BooleanArray(T)
    private val frameIndexFactor = FloatArray(T)
    private val frameProtectWeight = FloatArray(T)
    /** 【声学 D1】按帧动态磨合（开关打开时在 start() 里建；特征线程独占）。 */
    @Volatile private var frameDriver: AdaptiveFrameDriver? = null
    /**
     * T-107 C1：全局生成器会话额度（含正在建、探测、待关闭）。现行 QDQ 热切只记账并报峰值；
     * 实验候选通道（末级 19 层 FP32 / NPU）由路由控制器按它强制，额度不足拒绝候选、保留基础图。
     */
    private val generatorBudget = GeneratorBudget()

    private fun accountGenerator(session: GeneratorSession, kind: String) {
        val token = generatorBudget.tryAcquire(kind) ?: return
        session.onClosed = { generatorBudget.release(token) }
    }

    /** T-107 A1：所有 D1 驱动共用的诊断计数（换角色不清零）。 */
    private val driverCounters = AdaptiveFrameDriver.Counters()
    private val f0Peak = FloatArray(512)
    @Volatile private var f0PeakCount = 0
    private val frameConfidence = FloatArray(T)
    /** T-107 A3：C3 清浊判定用的精修前原始 F0（特征线程单写者）。 */
    private val f0RawScratch = FloatArray(T)
    /** T-107 A3：逐帧清浊目标（本块播出帧 + 前瞻帧），三块在途各用各的槽。 */
    private val voicingPool = FeatureWindowPool(MAX_IN_FLIGHT, config.tier.block + XF_FR)
    /** 【声学 D2】耳语 / 气声帧（特征线程独占）与计数。 */
    private val frameWhisper = BooleanArray(T)
    /** 【声学 D3】瞬态保护帧（特征线程独占）与本次变声起点（每分钟计数用）。 */
    private val frameTransient = BooleanArray(T)
    @Volatile private var acousticStartNs = 0L
    private val prosodyCounters = ProsodyCounters()
    /** 【声学 C3】输出侧共振峰偏移（合成线程独占；开关打开时才首次分配缓冲）。 */
    private val formantShifter by lazy(LazyThreadSafetyMode.NONE) { com.rvc.app.audio.FormantShifter(config.tier.blockSamples) }
    /** 【声学 A3】实际生效的拼接方式（合成线程写，报告读）。 */
    private val spliceState = SpliceState().also { it.configured = config.splice }
    @Volatile private var acoustic = com.rvc.app.audio.AcousticTuning.EngineSwitches()
    private val decimator = LiveDecimator()
    private val floatResampler = FloatResampler()
    private val streamMel = NativeMel.Sliding()
    private val speechGate = NativeSpeechGate(SR / 200, GATE_HOLD)
    private val blockOrder = NativeBlockOrder()
    /** 审查 B07：合成线程独占，输出 / 尾巴 / 上一块写进复用缓冲（onOutput 同步拷走后才进入下一块）。 */
    private val sola = NativeSola(reuseBuffers = true)
    /** 审查 B07：静音块输出缓冲（合成线程独占，onOutput 同步拷走）。 */
    private val silenceBuf = FloatArray(config.tier.blockSamples)
    /**
     * 审查 B07：跨线程的输入包络缓冲环（特征线程写、合成线程读）。受理时在途 < MAX_IN_FLIGHT，
     * 某块的包络被复用前它的合成任务必已结束（名额在 emit 之后才释放），与 [windowPool] 同一论证；失败路径不归还也安全。
     */
    private val envelopePool = FeatureWindowPool(MAX_IN_FLIGHT, RmsEnvelopeMix.frames(config.tier.blockSamples))
    /** T-107 A2：逐帧 rEff 槽（三块在途各用各的，不串写）。 */
    private val ratePool = FeatureWindowPool(MAX_IN_FLIGHT, RmsEnvelopeMix.frames(config.tier.blockSamples))
    /** T-107 A2：合成线程自有的包络 / 增益缓冲与平滑增益状态（单写者，零分配）。 */
    private val synthOutEnv = FloatArray(RmsEnvelopeMix.frames(config.tier.blockSamples))
    private val synthGains = FloatArray(RmsEnvelopeMix.frames(config.tier.blockSamples))
    private val smoothedGain = SmoothedEnvelopeGain(maxFrames = RmsEnvelopeMix.frames(config.tier.blockSamples))
    private val fadeIn = FloatArray(XF) { i -> (0.5 - 0.5 * cos(PI * (i + 0.5) / XF)).toFloat() }
    private var prevTail: FloatArray? = null
    private val outputTail = FloatArray(NativeHotSwapCrossfade.FADE_SAMPLES)
    private var outputTailValid = false
    private var hotSwapCrossfadePending = false
    @Volatile private var phAcc = 0f
    @Volatile private var ph0Now = 0f

    @Volatile private var workerCpuIds: List<Int> = emptyList()
    @Volatile private var featStageCores: List<Int> = emptyList()
    @Volatile private var synStageCores: List<Int> = emptyList()
    /** 【性能 P6】音高线程的同簇核；为空或开关关闭时音高留在特征线程串行。 */
    @Volatile private var f0StageCores: List<Int> = emptyList()
    /** 【性能 P7】次一级簇里的备选合成核（只用于遥测报告头核对开关是否真的生效）。 */
    @Volatile private var synAltStageCores: List<Int> = emptyList()
    @Volatile private var parallelF0Active = false
    @Volatile private var f0NiceActual: Int? = null
    @Volatile private var f0AdpfSession: Any? = null
    @Volatile private var featAdpfSession: Any? = null
    @Volatile private var synAdpfSession: Any? = null

    private fun openInferenceAdpfForCurrentThread(): Any? {
        val ctx = appContext ?: return null
        val targetNs = AdpfHint.inferenceTargetNanos(config.tier.blockMs)
        return AdpfHint.createSessionIfSupported(android.os.Build.VERSION.SDK_INT) {
            ctx.getSystemService(android.os.PerformanceHintManager::class.java)?.createHintSession(
                intArrayOf(Process.myTid()),
                targetNs,
            )
        }
    }

    private fun reportInferenceAdpf(session: Any?, startNs: Long, endNs: Long) {
        if (session == null || android.os.Build.VERSION.SDK_INT < AdpfHint.MIN_API_LEVEL) return
        AdpfHint.reportActualWorkDuration(android.os.Build.VERSION.SDK_INT, startNs, endNs) { duration ->
            (session as? android.os.PerformanceHintManager.Session)?.reportActualWorkDuration(duration)
        }
    }

    private fun closeInferenceAdpf(session: Any?) {
        if (session == null || android.os.Build.VERSION.SDK_INT < AdpfHint.MIN_API_LEVEL) return
        runCatching { (session as? android.os.PerformanceHintManager.Session)?.close() }
    }

    /** 【性能 P5】本次会话的推理调度开关（start() 时从配置读一次，运行中不变）。 */
    @Volatile private var schedule = InferenceSchedule()
    @Volatile private var featNiceActual: Int? = null
    @Volatile private var synNiceActual: Int? = null
    @Volatile private var ortWorkerNiceActual: Int? = null

    private val featExec = Executors.newSingleThreadExecutor { r ->
        Thread({
            featNiceActual = boost()
            publishSchedule()
            val pinCores = featStageCores.firstOrNull()?.let { listOf(it) } ?: workerCpuIds
            AndroidCpuPin.pinCurrentThread(pinCores)
            featAdpfSession = openInferenceAdpfForCurrentThread()
            r.run()
        }, "whale-feat")
    }
    /** 【性能 P6】音高（RMVPE / FCPE）线程：只在特征任务里被提交并在任务结束前汇合，任何时刻最多一个音高任务。 */
    private val f0Exec = Executors.newSingleThreadExecutor { r ->
        Thread({
            f0NiceActual = boost()
            val pinCores = f0StageCores.firstOrNull()?.let { listOf(it) } ?: workerCpuIds
            AndroidCpuPin.pinCurrentThread(pinCores)
            f0AdpfSession = openInferenceAdpfForCurrentThread()
            publishSchedule()
            r.run()
        }, "whale-f0")
    }
    private val synExec = Executors.newSingleThreadExecutor { r ->
        Thread({
            synNiceActual = boost()
            publishSchedule()
            val pinCores = synStageCores.firstOrNull()?.let { listOf(it) } ?: workerCpuIds
            AndroidCpuPin.pinCurrentThread(pinCores)
            synAdpfSession = openInferenceAdpfForCurrentThread()
            r.run()
        }, "whale-syn")
    }
    /**
     * 【性能 P5】推理工作线程的优先级：默认 -4（让出 UI 主线程与渲染线程），开发者开关可回到旧的 -19 对照。
     * 采集 / 播放实时线程在 AppAudioPreview 里自行设为 -19，不经过这里。返回实际生效的 nice。
     */
    private fun boost(): Int? {
        val target = InferenceSchedulePolicy.workerNice(schedule)
        runCatching { Process.setThreadPriority(target) }
            .onFailure { runCatching { Process.setThreadPriority(-10) } }
        return runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
    }

    private fun readSchedule(): InferenceSchedule {
        val ctx = appContext ?: return InferenceSchedule()
        val prefs = runCatching { com.rvc.app.AppPrefs.main(ctx) }.getOrNull() ?: return InferenceSchedule()
        return InferenceSchedule(
            lowPriorityWorkers = prefs.getBoolean(InferenceSchedulePolicy.KEY_LOW_PRIORITY, true),
            parallelF0 = prefs.getBoolean(InferenceSchedulePolicy.KEY_PARALLEL_F0, true),
            synthAvoidPrime = prefs.getBoolean(InferenceSchedulePolicy.KEY_SYNTH_AVOID_PRIME, false),
        )
    }

    private fun readAcoustic(): com.rvc.app.audio.AcousticTuning.EngineSwitches {
        val ctx = appContext ?: return com.rvc.app.audio.AcousticTuning.EngineSwitches()
        val prefs = runCatching { com.rvc.app.AppPrefs.main(ctx) }.getOrNull()
            ?: return com.rvc.app.audio.AcousticTuning.EngineSwitches()
        return com.rvc.app.audio.AcousticTuning.EngineSwitches(
            f0Refine = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_F0_REFINE, true),
            fcpeStrict = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_FCPE_STRICT, false),
            adaptiveCrossfade = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_ADAPTIVE_CROSSFADE, true),
            rmsAlign = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_RMS_ALIGN, true),
            frameWeights = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_FRAME_WEIGHTS, true),
            postRack = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_POST_RACK, true),
            rangeMap = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_RANGE_MAP, true),
            formantShift = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_FORMANT_SHIFT, false),
            tracker = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_TRACKER, false),
            prosody = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_PROSODY, true),
            transientGuard = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_TRANSIENT, true),
            envelopeSmooth = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_ENVELOPE_SMOOTH, false),
        )
    }

    /** 报告头的声学摘要：只捕获开关快照与 refiner，不捕获引擎本身。 */
    private fun publishAcoustic() {
        val switches = acoustic
        val refiner = f0Refiner
        val splice = spliceState
        val tracker = frameDriver
        val prosodyStats = prosodyCounters
        telemetry?.updateAcousticSummary {
            com.rvc.app.audio.AcousticTuning.engineSummary(
                switches, refiner.octaveFixes, refiner.gapsFilled, refiner.blipsRemoved, refiner.spikesSmoothed,
                spliceLabel = splice.label(),
                trackerLabel = tracker?.let { "开（防破音 ${it.kneeFrames} 帧 · 清音降检索 ${it.softenedIndexFrames} 帧）" } ?: "",
                prosodyLabel = "开（耳语 / 气声 ${prosodyStats.whisperFrames} 帧 · 气泡音 ${refiner.fryFrames} 帧）",
                cubicResample = com.rvc.app.RvcResampler.cubicEnabled,
            )
        }
        // 【声学 D3】全套开关一行 + 每分钟修正计数一行（生成报告时才计算）。
        val startNs = acousticStartNs
        telemetry?.updateAcousticDetail(
            switches = { com.rvc.app.audio.AcousticReport.switchLine(switches, com.rvc.app.audio.PlaybackLimiterStats.enabled) },
            rates = {
                com.rvc.app.audio.AcousticReport.ratesLine(
                    com.rvc.app.audio.AcousticReport.Counts(
                        limiterBlocks = com.rvc.app.audio.PlaybackLimiterStats.limitedBlocks,
                        octaveFixes = refiner.octaveFixes,
                        gapsFilled = refiner.gapsFilled,
                        blipsRemoved = refiner.blipsRemoved,
                        spikesSmoothed = refiner.spikesSmoothed,
                        rangeKneeFrames = com.rvc.app.audio.PitchRangeSession.kneeFrames,
                        trackerKneeFrames = tracker?.kneeFrames ?: 0L,
                        trackerSoftenedFrames = tracker?.softenedIndexFrames ?: 0L,
                        whisperFrames = prosodyStats.whisperFrames,
                        fryFrames = refiner.fryFrames,
                        transients = prosodyStats.transients,
                    ),
                    (System.nanoTime() - startNs) / 60e9,
                )
            },
        )
    }

    private fun publishSchedule() {
        telemetry?.updateScheduleSummary(
            InferenceSchedulePolicy.summary(
                schedule, featNiceActual, synNiceActual, ortWorkerNiceActual,
                f0Nice = f0NiceActual,
                featCores = featStageCores,
                f0Cores = f0StageCores,
                synCores = synStageCores,
                synAltCores = synAltStageCores,
            ),
        )
    }

    private fun acquireGeneratorLease(session: GeneratorSession): GeneratorLease? = synchronized(generatorLeaseLock) {
        if (!running || !session.acquire()) return@synchronized null
        GeneratorLease(session).also { generatorLeases.add(it) }
    }

    private fun acquireActiveGeneratorLease(): Pair<GeneratorSession, GeneratorLease>? =
        acquirePublishedGeneratorLease(
            leaseLock = generatorLeaseLock,
            isRunning = { running },
            activeGenerator = { activeGenerator },
            acquireLease = ::acquireGeneratorLease,
        )

    private fun cancelGeneratorLeasesLocked() {
        generatorLeases.toList().forEach { it.cancel() }
    }

    private var effF = FEAT_THREADS
    private var effS = SYN_THREADS
    private var serial = false
    private var blkSeq = 0L
    private var lastOverWarn = 0L
    private var qnnCtx: NativeQnn.QnnContext? = null

    // ---- 滚动统计（最近 30 块）与 20 块汇总（MicMask LiveRvc.kt:609-660 record/perf 的结构移植） ----
    private val wWork = ArrayDeque<Long>()
    private val wFeat = ArrayDeque<Long>()
    private val wSyn = ArrayDeque<Long>()
    private val wLag = ArrayDeque<Long>()
    private val wMonoLag = ArrayDeque<Long>()
    private var nBlocks = 0L
    private var nOver = 0L
    private val stFeat = ArrayList<Long>()
    private val stSyn = ArrayList<Long>()
    private val stLag = ArrayList<Long>()

    fun workerCpuIdsSnapshot(): List<Int> = workerCpuIds.toList()
    fun ortFeatAffinitySnapshot(): String = CpuPin.ortStageAffinities(effF, featStageCores.ifEmpty { workerCpuIds }).orEmpty()
    fun ortSynAffinitySnapshot(): String = CpuPin.ortStageAffinities(effS, synStageCores.ifEmpty { workerCpuIds }).orEmpty()
    fun effFeatThreadsSnapshot(): Int = effF
    fun effSynThreadsSnapshot(): Int = effS
    fun serialModeSnapshot(): Boolean = serial
    fun f0BackendName(): String = if (f0KindInUse == 1) "FCPE" else "RMVPE"
    fun tierBlockMsSnapshot(): Int = config.tier.blockMs

    private fun pct(a: List<Long>, p: Double): Long {
        if (a.isEmpty()) return 0
        val s = a.sorted()
        val idx = ((p * (s.size - 1)).toInt()).coerceIn(0, s.size - 1)
        return s[idx]
    }

    /** 给 UI 状态行：blk 块长 / feat syn lag 中位 / fp95 sp95 lp95 / over 超预算块 / n 推理块 / drop 丢块 / gated 静音块。 */
    @Synchronized
    fun perf(): String {
        val blockMs = config.tier.blockMs
        if (wLag.isEmpty()) return "blk:$blockMs;n:0;gated:$gated;drop:$dropped;backend:$backendInUse"
        return "blk:$blockMs;feat:${pct(wFeat.toList(), .5)};syn:${pct(wSyn.toList(), .5)};lag:${pct(wLag.toList(), .5)};" +
            "fp95:${pct(wFeat.toList(), .95)};sp95:${pct(wSyn.toList(), .95)};lp95:${pct(wLag.toList(), .95)};" +
            "work:${pct(wWork.toList(), .5)};over:$nOver;n:$nBlocks;drop:$dropped;gated:$gated;backend:$backendInUse"
    }

    @Synchronized
    private fun record(feat: Long, syn: Long, lag: Long, monoLag: Long, blockMs: Int, work: Long) {
        inferenceBlockMs = work.coerceAtLeast(0L)
        wWork.addLast(work); wFeat.addLast(feat); wSyn.addLast(syn); wLag.addLast(lag); wMonoLag.addLast(monoLag)
        while (wLag.size > 30) { wWork.removeFirst(); wFeat.removeFirst(); wSyn.removeFirst(); wLag.removeFirst(); wMonoLag.removeFirst() }
        var medianCount = 0
        for (v in wLag) lagMedianScratch[medianCount++] = v
        for (i in 1 until medianCount) {
            val key = lagMedianScratch[i]; var j = i - 1
            while (j >= 0 && lagMedianScratch[j] > key) { lagMedianScratch[j + 1] = lagMedianScratch[j]; j-- }
            lagMedianScratch[j + 1] = key
        }
        if (medianCount > 0) lagP50Ms = lagMedianScratch[medianCount / 2]
        var monoCount = 0
        for (v in wMonoLag) monoLagMedianScratch[monoCount++] = v
        for (i in 1 until monoCount) {
            val key = monoLagMedianScratch[i]; var j = i - 1
            while (j >= 0 && monoLagMedianScratch[j] > key) { monoLagMedianScratch[j + 1] = monoLagMedianScratch[j]; j-- }
            monoLagMedianScratch[j + 1] = key
        }
        if (monoCount > 0) monotonicLagP50Ms = monoLagMedianScratch[monoCount / 2].coerceAtLeast(0L)
        nBlocks++; if (work > blockMs) nOver++
        stFeat.add(feat); stSyn.add(syn); stLag.add(lag)
        if (stLag.size >= 20) {
            Log.i(TAG, "native 汇总(20块) 特征 p50=${pct(stFeat, .5)} p95=${pct(stFeat, .95)} max=${stFeat.max()}ms | " +
                "合成 p50=${pct(stSyn, .5)} p95=${pct(stSyn, .95)} max=${stSyn.max()}ms | " +
                "就绪到推送 p50=${pct(stLag, .5)} p95=${pct(stLag, .95)}ms | 预算 ${blockMs}ms | " +
                "丢块累计 $dropped 静音块累计 $gated | 后端 $backendInUse")
            stFeat.clear(); stSyn.clear(); stLag.clear()
        }
    }

    private fun sessionOptions(threads: Int, feature: Boolean = false, f0: Boolean = false) = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setIntraOpNumThreads(threads)
        setInterOpNumThreads(1)
        // Let intra-op workers sleep between Run calls to avoid idle CPU use.
        // Keep each stage inside one homogeneous L2/frequency cluster (zero cross-cluster barrier stalls).
        addConfigEntry("session.intra_op.allow_spinning", "0")
        // 【性能 P6】并行音高时音高会话的 ORT 工作线程绑在音高线程的同簇核上，不与 HuBERT 抢核。
        val stageCores = when {
            f0 && parallelF0Active -> f0StageCores
            feature -> featStageCores
            else -> synStageCores
        }
        CpuPin.ortStageAffinities(threads, stageCores.ifEmpty { workerCpuIds })?.let {
            addConfigEntry("session.intra_op_thread_affinities", it)
        }
    }

    /**
     * 同簇线程与核分配（PR-B2：消除异构核跨 L2 同步卡顿；sm8750 上合成独享 4.32GHz 超大核簇 [6,7]，特征独享 3.53GHz 同簇 [0,1]）。
     */
    private fun effThreads() {
        val logicalCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val onlineCores = CpuTopology.readOnlineCores()
        val stagePlan = CpuTopology.planHomogeneousStages(onlineCores)
        val prioritizedBigCores = CpuTopology.bigCoreIdsByFrequencyDesc(onlineCores)
        workerCpuIds = prioritizedBigCores
        featStageCores = stagePlan.featCores
        val auxPlan = CpuTopology.planAuxStages(onlineCores)
        // 【性能 P7】开关打开且有备选同簇 2 核时，合成阶段（whale-syn 线程 + 生成器会话的 ORT 工作线程）整体挪过去。
        synStageCores = InferenceSchedulePolicy.synthCores(schedule, stagePlan.synCores, auxPlan.synAltCores)
        synAltStageCores = auxPlan.synAltCores
        f0StageCores = auxPlan.f0Cores
        parallelF0Active = InferenceSchedulePolicy.parallelF0Effective(schedule, auxPlan.f0Cores)
        effF = if (config.featThreads != 0) config.featThreads.coerceIn(1, 8) else stagePlan.featThreads
        effS = if (config.synThreads != 0) config.synThreads.coerceIn(1, 8) else stagePlan.synThreads
        serial = config.serial
        val topologyCount = if (prioritizedBigCores.isEmpty()) logicalCores else prioritizedBigCores.size
        Log.i(TAG, "同簇线程规划：logical=$logicalCores feat=$featStageCores($effF) syn=$synStageCores($effS) serial=$serial")
        if ((config.featThreads != 0 || config.synThreads != 0) && effF + effS > topologyCount) {
            Log.w(TAG, "手动并行线程 $effF/$effS 合计超过可用性能核 $topologyCount，照用手动设置")
        }
    }

    /**
     * 启动引擎（同步建会话，须在后台线程调用，不得在主线程调）。
     * 失败抛 NativeEngineException / StreamQdqRoleException，调用方据此停 AudioRecord 并报状态；
     * 已建好的会话在失败路径里全部关闭，不留半启动的引擎。
     */
    @Throws(NativeEngineException::class, StreamQdqRoleException::class)
    fun start() {
        schedule = readSchedule()
        acoustic = readAcoustic()
        acousticStartNs = System.nanoTime()
        f0Refiner.prosodyGuard = acoustic.prosody
        // 【声学 D1】追踪器的角色中心：角色有效参考音高 → 同角色有效 C2 中心 → 180 Hz（T-107 A1，统一口径）。
        frameDriver = if (acoustic.tracker) {
            val center = RoleCenterPolicy.center(
                runCatching { com.rvc.app.RoleReferenceProfiler.read(config.roleDir)?.refF0Hz }.getOrNull(),
                com.rvc.app.audio.PitchRangeSession.config?.roleCenterHz,
            )
            AdaptiveFrameDriver.forRole(T, center, RoleCenterPolicy.snapshotKey(config.roleDir.name, center, null), driverCounters)
        } else null
        publishAcoustic()
        // 【性能 P5】ORT 在建会话时创建自己的 intra-op 原生工作线程，它们继承建会话线程的 nice（调用方是 -16 的
        // rvc-app-preview）。建会话 + 预热期间临时降到 -4，结束后恢复调用线程原值。
        val tid = Process.myTid()
        val callerNice = runCatching { Process.getThreadPriority(tid) }.getOrNull()
        val creationNice = InferenceSchedulePolicy.sessionCreationNice(schedule)
        if (creationNice != null) runCatching { Process.setThreadPriority(creationNice) }
        ortWorkerNiceActual = runCatching { Process.getThreadPriority(tid) }.getOrNull()
        try {
            startEngine()
        } finally {
            if (creationNice != null && callerNice != null) runCatching { Process.setThreadPriority(callerNice) }
            publishSchedule()
        }
    }

    private fun startEngine() {
        check(!running) { "引擎已在运行" }
        effThreads()
        role = StreamQdqRole.open(config.roleDir)
        val store = config.modelStore
        val hubertFile = store.resolveHubert(filesDir)
            ?: throw NativeEngineException(NativeModelStore.missingBaseModelMessage("HuBERT 特征模型（hubert.onnx）"))
        val rmvpeFile = store.resolveRmvpe(filesDir)
            ?: throw NativeEngineException(NativeModelStore.missingBaseModelMessage("RMVPE 音高模型（rmvpe.onnx）"))
        val baseGen = role.generatorFor(config.tier)
        // T-107 F3：冷启动的唯一选图口径——基础 QDQ 永远是默认与回退；附图逐项核对（用途 / 精度 / 后端 / L / 维度 /
        // 输出率 / 相位接口 / 绑定的基础图摘要），任何不合直接退基础图。附图帧数取描述符，不按文件名猜。
        val selection = GeneratorSelection.resolveForUse(
            base = baseGen, baseSha256 = role.generatorSha256(baseGen), baseFrames = role.generatorFrames(baseGen),
            tierFrames = config.tier.len, emb = role.embHint, phaseLock = config.phaseLock,
            purpose = config.purpose, precision = config.precision, backend = config.backend, candidate = config.variant,
        )
        if (config.precision != com.rvc.app.pthimport.Precision.QDQ) Log.i(TAG, "生成器选择：${selection.reason}")
        val candidate = selection.candidate
        val genFile = selection.graph
        try {
            env = OrtEnvironment.getEnvironment()
            // Load the generator first: its phone input dimension determines RVC v1/v2 feature selection.
            // 附图不经相位改写（它的相位接口由描述符声明）。
            val genForUse = if (config.phaseLock && candidate == null) PhaseLock.prepare(genFile, role.generatorSha256(genFile)) ?: genFile else genFile
            // T-108 N1：CPU .ort 缓存按图内容身份隔离（源摘要 + 相位改写版本 / 附图摘要），不再只看名字、长度与时间。
            val genIdentity = candidate?.graphSha256 ?: role.generatorSha256(genFile)?.let { sha -> if (genForUse == genFile) sha else "pl${PhaseLock.VERSION}-$sha" }
            val genOrt = NativeOrtLoad.create(env, genForUse, genIdentity) { sessionOptions(effS) }
            netGOrt = genOrt
            netGEmb = HubertFeature.embOf(genOrt)
            if (candidate != null && netGEmb != candidate.emb) {
                throw NativeEngineException("附图实际特征维 $netGEmb 与描述符 ${candidate.emb} 不符，已拒绝使用")
            }
            // P0：按实际选中的图判定帧数 L 与输出采样率（不再用训练率 sr/100 算帧长）。
            val (genFrames, genOutputRate) = resolveGeneratorOutput(
                role, genFile, genOrt, netGEmb,
                frames = candidate?.key?.frames ?: role.generatorFrames(genFile),
                recordedRate = candidate?.outputHz ?: role.recordedOutputRate(genFile),
            )

            val hubertSession = NativeOrtLoad.create(env, hubertFile) { sessionOptions(effF, true) }
            hubert = hubertSession
            val availableOutputs = hubertSession.outputInfo.mapNotNull { (name, node) ->
                val dims = (node.info as? TensorInfo)?.shape
                val dimension = dims?.getOrNull(2)?.toInt()
                if (dimension != null && dimension > 0) name to dimension else null
            }.toMap()
            val v1Head = if (netGEmb == 256) store.resolveHubertV1Head(filesDir) else null
            hubertEmb = resolveHubertDim(netGEmb, availableOutputs, v1Head != null)
            hubert = hubertSession
            if (netGEmb == 256 && v1Head != null) {
                val headSession = NativeOrtLoad.create(env, v1Head) { sessionOptions(effF, true) }
                val headDim = HubertFeature.embOf(headSession)
                if (headDim != 256) {
                    runCatching { headSession.closeOwned() }
                    runCatching { hubertSession.closeOwned() }
                    throw NativeEngineException("hubert-feat9-v1.onnx 输出维 $headDim 不等于 v1 要求的 256")
                }
                hubert = headSession
                hubertSession.closeOwned()
            } else {
                // v1 can reuse hubert_dyn8's native feat9[1,T,256] output when no separate head exists.
                hubert = hubertSession
            }
            // 音高会话：要 FCPE 但文件缺失或加载失败时退回 RMVPE 并记警告（MicMask LiveRvc.kt:2201-2228 openF0 同款）。
            f0KindInUse = config.f0Kind
            f0Session = openF0(config.f0Kind, rmvpeFile, store)
            // 检索索引：失败只记警告并跳过（MicMask LiveRvc.kt:486-489 同款：无索引降级，不阻断变声）。
            index = role.indexBin?.let { file ->
                runCatching { FaissIvfIndex.load(file, netGEmb) }.onFailure {
                    Log.w(TAG, "live 检索索引已跳过：${it.message}")
                    onStatus("检索索引已跳过（${it.message}），继续变声")
                }.getOrNull()
            }
            // QNN EP 整图会话（仅 backend=QNN 时尝试；任何失败都回退 ORT，不抛错）。
            if (config.backend == NativeEngineConfig.BackendPreference.QNN) {
                qnnCtx = runCatching {
                    NativeQnn.prepare(config) { arch, libs -> qnnIdentity(role, genFile, genForUse, genFrames, genOutputRate, netGEmb, arch, libs) }
                }.onFailure {
                    Log.w(TAG, "QNN EP 不可用，回退 ORT：${it.message}")
                    onStatus("NPU 不可用，已回退 CPU（${it.message}）")
                }.getOrNull()
                qnnCtx?.let { ctx -> config.qnnContext?.cacheDir?.let { NativeQnn.profilePrefixIfNeeded(ctx, it) } }
                netGQnn = qnnCtx?.let { ctx ->
                    runCatching { NativeQnn.openSession(env, ctx, genForUse) { sessionOptions(effS) } }
                        .onFailure {
                            Log.w(TAG, "QNN EP 建会话失败，回退 ORT：${it.message}")
                            onStatus("NPU 建会话失败，已回退 CPU")
                            qnnCtx = null
                        }.getOrNull()
                }
                // T-108 N2：只有执行证据表明 NPU 参与才保留 QNN 会话、才标 NPU；纯 CPU 记「零分区」冷却，未知保持 CPU。
                val ctxNow = qnnCtx
                val qnnNow = netGQnn
                if (ctxNow != null && qnnNow != null) {
                    val placement = NativeQnn.admit(env, ctxNow, qnnNow, netGEmb, hasPh0 = genForUse != genFile)
                    qnnPlacement = placement
                    qnnOpenInfo = "${ctxNow.openMode} ${ctxNow.openMs}ms · ${ctxNow.arch} · K=${ctxNow.key?.take(12) ?: "无（不复用）"}"
                    if (!placement.npuEvidence) {
                        onStatus("NPU 未证实承担计算（${placement.summary()}），已用 CPU")
                        runCatching { qnnNow.closeOwned() }
                        netGQnn = null
                        qnnCtx = null
                    }
                }
                backendInUse = if (netGQnn != null) ProviderProfile.backendLabel(qnnPlacement) else "CPU"
            }
            val initialGenerator = GeneratorSession(
                role, genOrt, null, null, index, netGEmb, genFrames, genOutputRate, initialDriver = frameDriver,
            )
            // T-108 N2：候选单独占一份额度；拿不到（不应发生）就不用候选。
            val coldCandidate = netGQnn
            val coldEvidence = qnnPlacement
            if (coldCandidate != null && coldEvidence != null) {
                val token = generatorBudget.tryAcquire("candidate")
                if (token != null) {
                    initialGenerator.installCandidate(coldCandidate, qnnCtx, coldEvidence) { generatorBudget.release(token) }
                } else {
                    runCatching { coldCandidate.closeOwned() }
                    netGQnn = null
                    backendInUse = "CPU"
                }
            }
            accountGenerator(initialGenerator, "base")
            if (initialGenerator.candidate.present) activateCandidate(initialGenerator)
            telemetry?.updateRouteSummary {
                val placement = qnnPlacement
                buildString {
                    append("请求 ").append(config.backend.name).append(" · 生效 ").append(backendInUse)
                    append(" · SoC ").append(QnnPack.deviceSoc() ?: "未知").append(" · 精度 ").append(config.precision.name)
                    if (placement != null) append(" · 放置 ").append(placement.summary())
                    if (qnnOpenInfo.isNotBlank()) append(" · 建会话 ").append(qnnOpenInfo)
                    routeController?.let { append(" · ").append(it.summary()) }
                    append(" · 生成器会话 ${generatorBudget.active}/${generatorBudget.max}（峰值 ${generatorBudget.peak}，超额 ${generatorBudget.rejected}）")
                }
            }
            activeGenerator = initialGenerator
            hotSwapCoordinator = NativeRoleHotSwapCoordinator(
                load = { request, generation -> loadGeneratorSession(request, generation) },
                applyExecutor = synExec,
                applyCandidate = { _, candidate -> applyGeneratorSession(candidate) },
                retireCandidate = ::retireGeneratorSession,
                onState = { next -> _hotSwapState.value = next },
                onFallback = { roleId, reason ->
                    onStatus("角色热切换失败（$roleId）：$reason，已回落停止重启")
                },
            )
            _hotSwapState.value = NativeHotSwapState.Applied(role.vid)
            // 预热一次（弱噪声跑 hubert + f0，不输出；与 MicMask LiveRvc.kt:2128-2144 warmFeat 的首跑同构）。
            runCatching { warmFeat() }.onFailure { Log.w(TAG, "引擎预热失败（继续启动，首块可能较慢）", it) }
            history.clear()
            floatResampler.reset()
            prevTail = null
            outputTail.fill(0f)
            outputTailValid = false
            hotSwapCrossfadePending = false
            phAcc = 0f
            sola.reset()
            speechGate.reset()
            running = true
            onStatus("原生引擎已启动（${config.tier}档 ${config.tier.blockMs}ms，后端 $backendInUse，特征 ${effF}线/合成 ${effS}线${if (serial) "·串行" else "·并行"}）")
            Log.i(TAG, "native start role=${role.vid} tier=${config.tier} backend=$backendInUse emb=$netGEmb sr=${role.sr} out=$genOutputRate L=$genFrames index=${index != null}")
        } catch (t: Throwable) {
            hotSwapCoordinator?.shutdown()
            hotSwapCoordinator?.closeRetireExecutor()
            hotSwapCoordinator = null
            closeSessions()
            if (t is NativeEngineException || t is StreamQdqRoleException) throw t
            throw NativeEngineException("原生引擎启动失败：${t.message}", t)
        }
    }

    /**
     * Request a generator-only role switch. AudioRecord, HuBERT, F0 and the injection path stay
     * owned by AppAudioPreview; an incompatible or failed shadow load returns false/Callback so
     * the caller can use its existing stop-and-restart path.
     */
    fun requestRoleHotSwap(
        targetRoleDir: File,
        params: LiveVoiceParams? = null,
        profileRev: String? = null,
        onFallback: (String) -> Unit,
    ): Boolean {
        if (!running) return false
        val current = activeGenerator ?: return false
        if (current.role.dir.absoluteFile == targetRoleDir.absoluteFile) {
            hotSwapCoordinator?.cancelPending()
            params?.let { liveParamsCell.set(it) }
            _hotSwapState.value = NativeHotSwapState.Applied(current.role.vid)
            onStatus("已保持当前角色 ${current.role.vid}，音频流保持运行")
            return true
        }
        onStatus("正在后台加载角色 ${targetRoleDir.name}，音频流保持运行")
        val coordinator = hotSwapCoordinator ?: return false
        val roleId = targetRoleDir.name
        return coordinator.request(
            NativeHotSwapRequest(
                roleId,
                targetRoleDir,
                onFallback = { reason ->
                    if (running && _hotSwapState.value == NativeHotSwapState.Fallback(roleId, reason)) {
                        onFallback(reason)
                    }
                },
                params = params,
                paramsBase = params?.let { liveParams },
                profileRev = profileRev,
            ),
        )
    }

    /**
     * T-107 A1：同一角色的参考音高或声纹变了（不换生成器）。在调用方线程按新快照预建驱动，
     * 只在当前生效的仍是该角色时原子替换；快照没变则不动（不无故清历史）。旧角色 / 迟到请求一律忽略。
     */
    fun updateRoleCenter(roleDir: File, roleRefHz: Float?, profileRev: String?): Boolean {
        if (!running || !acoustic.tracker) return false
        val session = activeGenerator ?: return false
        if (session.role.dir.absoluteFile != roleDir.absoluteFile) return false
        val center = RoleCenterPolicy.center(roleRefHz, null)
        val key = RoleCenterPolicy.snapshotKey(session.role.vid, center, profileRev)
        if (session.driver?.snapshotKey == key) return true
        val next = AdaptiveFrameDriver.forRole(T, center, key, driverCounters)
        session.driver = next
        if (activeGenerator === session) frameDriver = next
        return true
    }

    private fun loadGeneratorSession(request: NativeHotSwapRequest, generation: Long): GeneratorSession {
        val old = activeGenerator ?: throw NativeEngineException("热切换时原生引擎没有活动生成器")
        ensureHotSwapCurrent(generation)
        // T-108 N2：切角色先退 A 的候选（等 run 真实退出、归还额度），加载期间最多 A-QDQ + B-QDQ 两张；
        // B 的候选在切换生效、A 退役后再按余量后台探测。
        retireCandidateForSwap(old)
        val targetRole = StreamQdqRole.open(request.roleDir)
        ensureHotSwapCurrent(generation)
        // 预检只看版本与特征维；输出采样率要等建好会话、按实际图判定后再比（P0）。
        hotSwapCompatibilityReason(
            currentSampleRate = old.outputSampleRate,
            targetSampleRate = old.outputSampleRate,
            currentRoleVersion = old.role.version,
            targetRoleVersion = targetRole.version,
            currentEmbeddingDim = old.embeddingDim,
            targetDeclaredEmbeddingDim = targetRole.embHint,
            targetMeasuredEmbeddingDim = targetRole.embHint,
        )?.let { throw NativeEngineException(it) }
        val targetFile = targetRole.generatorFor(config.tier)
        var targetOrt: OrtSession? = null
        var targetQnn: OrtSession? = null
        var targetQnnCtx: NativeQnn.QnnContext? = null
        try {
            val targetForUse = if (config.phaseLock) PhaseLock.prepare(targetFile, targetRole.generatorSha256(targetFile)) ?: targetFile else targetFile
            val targetIdentity = targetRole.generatorSha256(targetFile)?.let { sha -> if (targetForUse == targetFile) sha else "pl${PhaseLock.VERSION}-$sha" }
            val targetOrtSession = NativeOrtLoad.create(env, targetForUse, targetIdentity) { sessionOptions(effS) }
            targetOrt = targetOrtSession
            ensureHotSwapCurrent(generation)
            val targetEmb = HubertFeature.embOf(targetOrtSession)
            val (targetFrames, targetOutputRate) = resolveGeneratorOutput(targetRole, targetFile, targetOrtSession, targetEmb)
            ensureHotSwapCurrent(generation)
            hotSwapCompatibilityReason(
                currentSampleRate = old.outputSampleRate,
                targetSampleRate = targetOutputRate,
                currentRoleVersion = old.role.version,
                targetRoleVersion = targetRole.version,
                currentEmbeddingDim = old.embeddingDim,
                targetDeclaredEmbeddingDim = targetRole.embHint,
                targetMeasuredEmbeddingDim = targetEmb,
            )?.let { throw NativeEngineException(it) }
            val targetIndex = targetRole.indexBin?.let { file ->
                ensureHotSwapCurrent(generation)
                runCatching { FaissIvfIndex.load(file, targetEmb) }.onFailure {
                    Log.w(TAG, "热切换角色检索索引已跳过：${it.message}")
                    onStatus("热切换角色检索索引已跳过，继续变声")
                }.getOrNull()
            }
            ensureHotSwapCurrent(generation)
            // T-107 A1：D1 驱动按目标角色在加载线程预建，随新生成器同一切换点生效；旧角色未退前不提前换音域。
            val targetDriver = if (acoustic.tracker) {
                val center = RoleCenterPolicy.center(runCatching { com.rvc.app.RoleReferenceProfiler.read(targetRole.dir)?.refF0Hz }.getOrNull(), null)
                AdaptiveFrameDriver.forRole(T, center, RoleCenterPolicy.snapshotKey(targetRole.vid, center, request.profileRev), driverCounters)
            } else null
            return GeneratorSession(
                targetRole, targetOrtSession, null, null, targetIndex, targetEmb,
                frames = targetFrames, outputSampleRate = targetOutputRate,
                params = request.params, paramsBase = request.paramsBase,
                initialDriver = targetDriver,
            ).also { accountGenerator(it, "hot-swap") }
        } catch (t: Throwable) {
            runCatching { targetQnn?.closeOwned() }
            runCatching { targetOrt?.closeOwned() }
            throw t
        }
    }

    private fun ensureHotSwapCurrent(generation: Long) {
        check(running && hotSwapCoordinator?.isCurrent(generation) == true) {
            "热切换已取消：请求代际已过期或引擎已停止"
        }
    }

    /** Runs on synExec: the pointer and all aliases become visible at one serialized frame boundary. */
    private fun applyGeneratorSession(candidate: GeneratorSession): GeneratorSession {
        check(running) { "热切换时引擎已停止" }
        val old = activeGenerator ?: throw NativeEngineException("没有可替换的活动生成器")
        hotSwapCompatibilityReason(
            currentSampleRate = old.outputSampleRate,
            targetSampleRate = candidate.outputSampleRate,
            currentRoleVersion = old.role.version,
            targetRoleVersion = candidate.role.version,
            currentEmbeddingDim = old.embeddingDim,
            targetDeclaredEmbeddingDim = candidate.role.embHint,
            targetMeasuredEmbeddingDim = candidate.embeddingDim,
        )?.let { throw NativeEngineException(it) }
        activeGenerator = candidate
        role = candidate.role
        index = candidate.index
        netGOrt = candidate.ort
        netGQnn = null
        qnnCtx = null
        netGEmb = candidate.embeddingDim
        backendInUse = "CPU"
        // 审查 B01：新角色的移调 / 检索 / 保护 / 包络与新生成器同一切换点发布；加载期间用户改过则以用户为准。
        val nextParams = candidate.params
        val baseParams = candidate.paramsBase
        if (nextParams != null && baseParams != null) liveParamsCell.replaceIfSame(baseParams, nextParams)
        frameDriver = candidate.driver
        hotSwapCrossfadePending = true
        probeCandidateLater(candidate)
        return old
    }

    /**
     * P0：判定实际选中的生成器图的帧数 L 与输出采样率（加载线程，非实时）。
     * 图帧数不足档位窗口、或输出率无法唯一判定（每帧不是 320 / 400 / 480 点）时拒绝，宁可不启动也不变调。
     */
    private fun resolveGeneratorOutput(
        role: StreamQdqRole,
        genFile: File,
        session: OrtSession,
        emb: Int,
        frames: Int = role.generatorFrames(genFile),
        recordedRate: Int? = role.recordedOutputRate(genFile),
    ): Pair<Int, Int> {
        val tierName = when (config.tier) {
            NativeEngineConfig.Tier.POWER_SAVE -> "省电档"
            NativeEngineConfig.Tier.ADVANCED -> "高级档"
            NativeEngineConfig.Tier.STANDARD -> "标准档"
        }
        GeneratorOutputRate.tierMismatchReason(frames, config.tier.len, tierName)?.let { throw NativeEngineException(it) }
        val node = session.outputInfo["audio"] ?: session.outputInfo.values.firstOrNull()
        val shape = (node?.info as? TensorInfo)?.shape
        val staticLength = shape?.takeIf { it.size == 3 }?.get(2)
        val rate = GeneratorOutputRate.resolve(staticLength, recordedRate, frames) {
            com.rvc.app.pthimport.ModelCheck.runAudio(env, session, emb).let { if (it.problem == null) it.audioLength else null }
        } ?: throw NativeEngineException("无法判定角色 ${role.vid} 生成器（${genFile.name}）的输出采样率，已拒绝使用以免变调")
        if (rate != role.sr) Log.i(TAG, "角色 ${role.vid}：训练率 ${role.sr}，生成器实际输出 $rate（L=$frames），按输出率处理")
        return frames to rate
    }

    /** T-108 N1：QNN 缓存的完整身份（关键项缺失时 [QnnCacheKey.of] 返回 null，跳过持久复用）。 */
    private fun qnnIdentity(
        role: StreamQdqRole, base: File, effective: File, frames: Int, outputHz: Int, emb: Int, arch: String, libs: String,
    ): QnnIdentity {
        val soc = QnnPack.deviceSoc().orEmpty()
        val baseSha = role.generatorSha256(base).orEmpty()
        return QnnIdentity(
            baseQdqSha256 = baseSha,
            effectiveGraphSha256 = if (effective == base) baseSha else runCatching { StreamQdqRole.sha256Hex(effective) }.getOrDefault(""),
            precision = config.precision.name,
            recipeRevision = config.variant?.key?.revision ?: 0,
            exporterRevision = com.rvc.app.pthimport.BuildKey.EXPORTER_REV,
            phaseLockVersion = PhaseLock.VERSION,
            hasPh0 = effective != base,
            rvcVersion = role.version,
            emb = emb,
            frames = frames,
            tierBlockMs = config.tier.blockMs,
            outputHz = outputHz,
            ortVersion = runCatching { env.version }.getOrDefault(""),
            qnnPackVersion = QnnPack.VERSION,
            libsDigest = libs,
            socRaw = soc,
            socKey = QnnPack.socKey(soc).orEmpty(),
            htpArch = arch,
            abi = android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            sdk = android.os.Build.VERSION.SDK_INT,
            buildFingerprint = android.os.Build.FINGERPRINT.orEmpty(),
            epOptions = QnnCacheKey.epOptions(NativeQnn.EP_OPTIONS),
            graphOptLevel = "ALL_OPT",
        )
    }

    private fun retireGeneratorSession(session: GeneratorSession) {
        session.closeWhenIdle()
    }

    /** 加载音高会话：要 FCPE 但文件缺失或加载失败时退回 RMVPE。 */
    private fun openF0(want: Int, rmvpeFile: File, store: NativeModelStore): OrtSession {
        if (want == 1) {
            val r = runCatching {
                val fcpeFile = store.resolveFcpe(filesDir)
                    ?: throw IllegalStateException("没有 fcpe.onnx（未下载，或下载后还没重新开始变声）")
                NativeOrtLoad.create(env, fcpeFile) { sessionOptions(effF, feature = true, f0 = true) }
            }
            r.getOrNull()?.let { return it }
            Log.w(TAG, "live FCPE 不可用（${r.exceptionOrNull()?.message}），用 RMVPE")
            onStatus("FCPE 不可用，已回退 RMVPE")
        }
        return NativeOrtLoad.create(env, rmvpeFile) { sessionOptions(effF, feature = true, f0 = true) }
    }

    /** 变声中切换音高算法：后台线程建新会话，再到特征线程上换掉旧的并测速（不停流、不重载 HuBERT / 合成器）。 */
    fun swapF0Async(want: Int) {
        if (!running || want !in 0..1 || want == f0KindInUse) return
        Thread({
            var made: OrtSession? = null
            var pendingF0: PendingF0? = null
            try {
                val rmvpeFile = config.modelStore.resolveRmvpe(filesDir) ?: return@Thread
                val nf = openF0(want, rmvpeFile, config.modelStore)
                val pending = PendingF0(nf)
                pendingF0 = pending
                pendingF0Sessions.add(pending)
                made = nf
                featExec.execute {
                    synchronized(f0SwapLock) {
                        if (!running) {
                            pendingF0Sessions.remove(pending)
                            pending.close()
                            return@execute
                        }
                        pendingF0Sessions.remove(pending)
                        val old = f0Session
                        f0Session = nf
                        f0KindInUse = want
                        runCatching { old?.closeOwned() }
                    }
                    runCatching {
                        val z = java.util.Random(7).let { r -> FloatArray(HUBERT_IN) { (r.nextFloat() - 0.5f) * 0.01f } }
                        runF0(z)
                        Log.i(TAG, "live 音高算法热切换 → ${if (want == 1) "FCPE" else "RMVPE"}")
                    }.onFailure { Log.e(TAG, "live 音高算法热切换后测速失败", it) }
                }
            } catch (t: Throwable) {
                made?.let { m ->
                    if (f0Session !== m) {
                        pendingF0?.let {
                            pendingF0Sessions.remove(it)
                            it.close()
                        } ?: runCatching { m.closeOwned() }
                    }
                }
                Log.e(TAG, "live 音高算法热切换失败（保留 ${if (f0KindInUse == 1) "FCPE" else "RMVPE"}）", t)
            }
        }, "whale-f0swap").apply { isDaemon = true; start() }
    }

    /** 特征线程调用：同一 HuBERT 会话复用同一个特征包装；会话换了（热切换 / 重启）才新建。 */
    private fun hubertFeatureFor(session: OrtSession): HubertFeature {
        hubertFeatureCache?.let { (cached, feature) -> if (cached === session) return feature }
        return HubertFeature(env, session, effF).also { hubertFeatureCache = session to it }
    }

    /** 特征模型预热：弱噪声跑 hubert + rmvpe（不输出）一次，逼出 ORT 内核初始化与 .ort 缓存生成。 */
    private fun warmFeat() {
        val z = java.util.Random(7).let { r -> FloatArray(HUBERT_IN) { (r.nextFloat() - 0.5f) * 0.01f } }
        val hub = HubertFeature(env, hubert ?: throw NativeEngineException("HuBERT 会话未就绪，无法预热"), effF)
        val a16 = decimator.process(FloatArray(WIN48) { 0f }, 0)
        hub.runHubert(a16, null, 0f, hubertEmb)
        runF0(z)
    }

    /**
     * 每 hop 调一次（由 AppAudioPreview 的推理线程调，见 §3.2）。
     * @param pcm48 一 hop 的 float PCM @48k（长度 == tier.blockSamples；不足时调用方先补齐，不得传短块）。
     * @param tAvail 该 hop 凑齐的时刻（elapsedRealtimeNanos，用于 lag 统计）。
     */
    fun submitHop(pcm48: FloatArray, tAvail: Long) {
        if (!running) return
        require(pcm48.size == config.tier.blockSamples) { "submitHop 须整 hop 传入：${pcm48.size} != ${config.tier.blockSamples}" }
        val block = blockOrder.tryAcquire(pcm48.size, MAX_IN_FLIGHT)
        if (block == null) {
            dropped++
            return
        }
        history.append(pcm48)
        // 【性能 P3】整窗快照写进特征线程独占的缓冲环，不再每块新建约 196 KB。
        val win48 = history.snapshotInto(windowPool.next())
        val id = ++blkSeq
        val adv = pcm48.size
        val tSubmitMono = System.nanoTime()
        val clockSkewMs = ((tAvail - tSubmitMono) / 1_000_000L)
            .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
        try {
            featExec.execute {
                var synEnqueued = false
                var generatorLease: GeneratorLease? = null
            try {
                val serialBlock = serial
                val t0 = System.nanoTime()
                // 每块只读一次实时参数快照，整块（特征 + 合成 + 包络）使用同一组值。
                val params = liveParams
                // 门限用原声判断（RNNoise 降噪已在采集侧过滤底噪毛刺，此处保持用户 gateDb 不误切轻声人声）。
                // 审查 B07：闭包内只用长度 adv，不再引用调用方的 hop 数组（submitHop 返回后调用方即可复写它）。
                val decision = speechGate.inspect(win48, adv, config.gateDb)
                val zeroTail = decision == NativeSpeechGate.Decision.TAIL && hasZeroTail(win48, adv, XF)
                if (decision == NativeSpeechGate.Decision.QUIET || zeroTail) {
                    gated++
                    // 【声学 A2】静音块不进 F0：下一块不再承接旧窗口的 F0。
                    f0Refiner.invalidate()
                    if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "native 块#$id 静音（${"%.0f".format(speechGate.peakDb)}dB < ${config.gateDb}）跳过推理 gate=$decision zeroTail=$zeroTail")
                    emitSilence(block, tAvail, t0, id, tSubmitMono, clockSkewMs, AudioTimelineTelemetry.GATE_QUIET)
                    return@execute
                }
                val tH = System.nanoTime()
                val a16 = decimator.process(win48, adv)
                val tR = System.nanoTime()
                val hub = hubertFeatureFor(hubert ?: throw NativeEngineException("HuBERT 会话已关闭（停止 / 热切换中）"))
                // Read the published generator and acquire its session lease as one operation.
                // If synExec published a replacement and began retiring the captured generator
                // between those events, the lease helper rereads the publication and retries.
                val (generatorAtFeature, lease) = acquireActiveGeneratorLease()
                    ?: throw NativeEngineException("热切换/停止期间没有可租用的活动生成器")
                generatorLease = lease
                // T-107 A1：驱动跟着本块租到的生成器走——旧代已排队的块用旧驱动，新角色首块用新驱动（历史为空）。
                val driver = generatorAtFeature.driver
                // 【声学 D1】追踪器要按帧调检索比例：开启时即使用户关了保护也保留原特征。
                // 【声学 D2】耳语 / 气声要把检索清零：语气保留开启时同样保留原特征。
                val prosody = acoustic.prosody
                // 【声学 D3】瞬态保护同样需要原特征。
                val transientGuard = acoustic.transientGuard
                val keepRaw = generatorAtFeature.index != null && params.indexRate > 0.01f &&
                    (params.protect < 0.5f || driver != null || prosody || transientGuard)
                // 【声学 A5】低能量帧（比本窗说话电平低 30dB 以上）检索比例 × 0.3；清音且低能量的帧在下方保护拉满。
                val frameWeighting = acoustic.frameWeights
                // T-107 A3：C3 开启时（即使无索引、D1 关）也计算能量与低能量掩码。
                val formantShift = acoustic.formantShift
                if (frameWeighting || driver != null || prosody || transientGuard || formantShift) FrameWeights.frameEnergies(win48, T, UPP, frameEnergy)
                if (frameWeighting || prosody || transientGuard || formantShift) FrameWeights.lowEnergyMask(frameEnergy, T, frameEnergySort, frameLowEnergy)
                if (frameWeighting) FrameWeights.indexFactors(frameLowEnergy, T, frameIndexFactor)
                val f0Advance = if (adv % 3 == 0) adv / 3 else 0
                var tE = 0L
                // 【性能 P6】并行音高：音高在 whale-f0 线程上与 HuBERT 同时算，在 protect 前汇合；
                // 关闭或无同簇闲置核时按旧顺序串行（先 HuBERT 后音高）。汇合在本特征任务结束前完成。
                val (hubOut, f0Result) = ParallelFeature.run(
                    executor = if (parallelF0Active) f0Exec else null,
                    secondary = java.util.concurrent.Callable {
                        val f0Start = System.nanoTime()
                        val out = runF0(a16, f0Advance)
                        val f0End = System.nanoTime()
                        if (parallelF0Active) reportInferenceAdpf(f0AdpfSession, f0Start, f0End)
                        out to (f0End - f0Start)
                    },
                    primary = {
                        hub.runHubert(
                            a16,
                            generatorAtFeature.index,
                            params.indexRate,
                            dimension = hubertEmb,
                            keepRaw = keepRaw,
                            frameIndexFactors = if (frameWeighting) frameIndexFactor else null,
                        ).also { tE = System.nanoTime() }
                    },
                )
                val phone = hubOut.phone
                val idxMs = hubOut.indexMs
                val f0All = f0Result.first
                val tAfterF0 = tE + f0Result.second
                check(f0All.isNotEmpty() && f0All.all { it.isFinite() && it >= 0f }) { "基频输出无效" }
                // phone 第 i 帧与 f0[i]（= f0All[i+1]）对应；清音帧按 protect 混回未检索的原特征（与文件变声同口径）。
                val f0 = f0Scratch
                for (i in 0 until T) f0[i] = f0All[minOf(i + 1, f0All.size - 1)]
                // 【声学 A2】F0 后处理 + 跨块连续（上一块已播出的帧原样承接）；protect、f0ToPitch 与相位累进都用这份结果。
                if (formantShift) System.arraycopy(f0, 0, f0RawScratch, 0, T)
                if (acoustic.f0Refine) f0Refiner.refine(f0, id, config.tier.block, T - XF_FR - config.tier.block)
                // 【声学 C2】对数域音域软映射：角色模型锁舒适区（每块读一次会话配置，原地处理、零分配）。
                // 【声学 D1】按帧动态磨合（默认关）：峰值置信度 + 帧能量驱动追踪器（用 C2 映射前的音高估计说话人音域）。
                if (driver != null) {
                    val peaks = f0PeakCount
                    for (i in 0 until T) frameConfidence[i] = if (peaks > 0) f0Peak[minOf(i + 1, peaks - 1)] else Float.NaN
                    driver.step(
                        id, config.tier.block, T - XF_FR - config.tier.block, config.tier.block,
                        f0, frameConfidence, frameEnergy, params.pitchShift, params.indexRate, params.protect, params.rmsMix,
                    )
                }
                val rangeConfig = if (acoustic.rangeMap) com.rvc.app.audio.PitchRangeSession.config else null
                if (rangeConfig != null) {
                    com.rvc.app.audio.PitchRangeSession.addKnee(com.rvc.app.audio.PitchRangeMapper.apply(f0, T, rangeConfig, params.pitchShift))
                }
                // 角色模型已由 C2 锁舒适区时不再叠加追踪器的防破音软拐点。
                if (driver != null && rangeConfig == null) driver.applyPitch(f0)
                hubOut.raw?.let { raw ->
                    if (driver != null || frameWeighting || prosody || transientGuard) {
                        when {
                            driver != null -> driver.weights(f0, if (frameWeighting) frameLowEnergy else null, params.protect >= 0.5f, frameProtectWeight)
                            frameWeighting -> FrameWeights.protectWeights(f0, frameLowEnergy, T, params.protect, frameProtectWeight)
                            else -> FrameWeights.flatWeights(f0, T, params.protect, frameProtectWeight)
                        }
                        // 【声学 D2】耳语 / 气声段：保护拉满、检索为 0。
                        if (prosody) {
                            prosodyCounters.whisperFrames += FrameWeights.whisperMask(f0, frameLowEnergy, T, frameWhisper)
                            FrameWeights.applyWhisper(frameWhisper, T, frameProtectWeight)
                        }
                        // 【声学 D3】爆破音 / 清辅音瞬态：命中后 30ms 保护拉满、检索为 0。
                        if (transientGuard) {
                            prosodyCounters.transients += FrameWeights.transientMask(win48, frameEnergy, frameLowEnergy, T, UPP, frameTransient)
                            FrameWeights.applyTransient(frameTransient, T, frameProtectWeight)
                        }
                        NativeProtect.applyWeights(phone, raw, hubertEmb, T, frameProtectWeight)
                    } else {
                        NativeProtect.applyFlat(phone, raw, hubertEmb, T, f0, params.protect)
                    }
                }
                // T-107 A3：C3 的逐帧清浊目标（与相位累进同一口径的播出帧 + XF_FR 帧前瞻），随块进在途槽。
                val voicing = if (formantShift) voicingPool.next().also { slot ->
                    val peaks = f0PeakCount
                    for (i in 0 until T) frameConfidence[i] = if (peaks > 0) f0Peak[minOf(i + 1, peaks - 1)] else Float.NaN
                    val raw = hubOut.raw != null
                    FormantVoicing.targets(
                        f0Refined = f0, f0Raw = f0RawScratch, lowEnergy = frameLowEnergy,
                        whisper = if (prosody && raw) frameWhisper else null,
                        transient = if (transientGuard && raw) frameTransient else null,
                        confidence = frameConfidence,
                        threshold = if (f0KindInUse == 1) acoustic.fcpeThreshold else RMVPE_THRESHOLD,
                        start = T - XF_FR - config.tier.block, count = slot.size, out = slot,
                    )
                } else null
                val (pitch, pitchf) = Rmvpe.f0ToPitch(f0, params.pitchShift)
                // 输入包络取自本 hop 的快照（win48 末尾 adv 个采样）；直通时不计算。
                // 【声学 A4】输入包络取与本块输出同一时间段的窗口帧；开关关闭时保留旧取法作对照。
                // 【声学 D1】开启时用追踪器的本块动态 rmsMix（用户为 1 直通时它也保持 1）。
                val rmsMixEff = driver?.blockRmsMix ?: params.rmsMix
                // T-107 A2：平滑增益实验（默认关，且只在 A4 对齐时）——增益只由这一处决定：用户 r0 为准，
                // D1 只按帧、单向、有限地往直通方向拉（不再整块平均再叠一层 AGC）。
                val rateFrames = if (acoustic.envelopeSmooth && acoustic.rmsAlign && !RmsEnvelopeMix.isBypass(params.rmsMix)) {
                    ratePool.next().also { rates ->
                        val emittedStart = T - XF_FR - config.tier.block
                        for (f in rates.indices) {
                            val rD1 = driver?.rmsMixAt(emittedStart + f) ?: params.rmsMix
                            rates[f] = EnvelopeRate.effective(params.rmsMix, rD1, aligned = true)
                        }
                    }
                } else null
                val inputEnvelope = if (rateFrames == null && RmsEnvelopeMix.isBypass(rmsMixEff)) null
                else if (acoustic.rmsAlign) RmsEnvelopeMix.envelopeInto(
                    win48, RmsEnvelopeMix.emittedInputOffset(T, config.tier.block, XF_FR, UPP), config.tier.blockSamples,
                    envelopePool.next(),
                )
                else RmsEnvelopeMix.envelopeInto(win48, win48.size - adv, adv, envelopePool.next())
                val tQ = System.nanoTime()
                reportInferenceAdpf(featAdpfSession, t0, tQ)
                lastFeatMs = (tQ - t0) / 1_000_000
                val featMs = lastFeatMs
                val decimUs = ((tR - tH) / 1_000L).toInt()
                val hubertUs = ((tE - tR) / 1_000L).toInt()
                val indexUs = (idxMs * 1_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val f0Us = ((tAfterF0 - tE) / 1_000L).toInt()
                val featUs = ((tQ - t0) / 1_000L).toInt()
                val gateCode = if (decision == NativeSpeechGate.Decision.TAIL) {
                    AudioTimelineTelemetry.GATE_TAIL
                } else {
                    AudioTimelineTelemetry.GATE_ACTIVE
                }
                // 串行：等这块合成完，featExec 才接下一块，两段不同时抢大核
                val done = if (serialBlock) CountDownLatch(1) else null
                synExec.execute {
                    try {
                        if (!lease.start()) return@execute
                        val t1 = System.nanoTime()
                        val pl = config.phaseLock; if (pl) ph0Now = phAcc
                        // Feature/index and generator stay on the same immutable role snapshot.
                        // Frames already in flight may finish after publication; their lease keeps
                        // the old session alive. The first frame using the new snapshot owns fade-in.
                        val generator = generatorAtFeature
                        val yRaw = runNetG(generator, phone, pitch, pitchf)
                        // P0：先按图实际长度（L × 每帧点数）对齐，再只取档位需要的尾部 len 帧。
                        val y = GeneratorOutputRate.fitTail(
                            fitOutput(yRaw, generator.frames * GeneratorOutputRate.samplesPerFrame(generator.outputSampleRate)),
                            generator.frames, config.tier.len, generator.outputSampleRate,
                        )
                        if (pl) {
                            // 相位累进覆盖本块实际播出的 BLOCK 帧（窗口帧 T-BLOCK-XF_FR .. T-XF_FR-1；
                            // 与 MicMask 的 o = T - y.size/UPP 同款，只是此处 y 尚未过 CUT，故直接用档位算）。
                            var a = phAcc.toDouble()
                            val o = T - config.tier.block - XF_FR
                            for (j in 0 until config.tier.block) {
                                val r = pitchf[o + j] / 100.0 + 0.5
                                a += r - Math.floor(r) - 0.5
                            }
                            phAcc = (a - Math.floor(a)).toFloat()
                        }
                        val t2 = System.nanoTime()
                        lastSynMs = (t2 - t1) / 1_000_000
                        emit(
                            y, generator, rmsMix = rmsMixEff, inputEnvelope = inputEnvelope, rateFrames = rateFrames, voicing = voicing,
                            formantSt = if (acoustic.formantShift) com.rvc.app.audio.FormantShifter.autoShiftSt(params.pitchShift) else 0f,
                        )
                        val t3 = System.nanoTime()
                        reportInferenceAdpf(synAdpfSession, t1, t3)
                        val lag = (t3 - tAvail) / 1_000_000
                        val monoLag = ((t3 - tSubmitMono) / 1_000_000L).coerceAtLeast(0L)
                        val slow = if (serialBlock) featMs + lastSynMs else maxOf(featMs, lastSynMs)
                        val blockMs = config.tier.blockMs
                        val nowW = System.currentTimeMillis()
                        if ((slow > blockMs || lag > blockMs * 2) && nowW - lastOverWarn > 5000) {
                            lastOverWarn = nowW
                            if (slow > blockMs) Log.w(TAG, "native 块#$id 吞吐超预算：${if (serialBlock) "特征+合成" else if (featMs >= lastSynMs) "特征" else "合成"} ${slow}ms > 块长 ${blockMs}ms，会积压/断音")
                            else Log.w(TAG, "native 块#$id 延迟偏高：就绪到推送 ${lag}ms（块长 ${blockMs}ms）")
                        }
                        lastLagMs = lag
                        record(featMs, lastSynMs, lag, monoLag, blockMs, slow)
                        telemetry?.recordBlock(
                            seq = id,
                            nowNanoTime = t3,
                            gateCode = gateCode,
                            decimUs = decimUs,
                            hubertUs = hubertUs,
                            indexUs = indexUs,
                            f0Us = f0Us,
                            featUs = featUs,
                            queueWaitUs = ((t1 - tQ) / 1_000L).toInt(),
                            synUs = ((t2 - t1) / 1_000L).toInt(),
                            emitUs = ((t3 - t2) / 1_000L).toInt(),
                            workMs = slow.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                            blockBudgetMs = blockMs,
                            monotonicLagMs = monoLag.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                            legacyLagMs = lag.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
                            clockSkewMs = clockSkewMs,
                            inFlight = blockOrder.pending,
                            inRingMs = ringProbe?.inRingMs() ?: 0,
                            outRingMs = ringProbe?.outRingMs() ?: 0,
                            outUnderrunsCum = ringProbe?.outUnderruns() ?: 0L,
                            inOverrunsCum = ringProbe?.inOverruns() ?: 0L,
                            inDropsCum = ringProbe?.inDrops() ?: 0L,
                            engineDropsCum = dropped,
                            overBudget = slow > blockMs,
                        )
                        // T-108 N2：候选在场时把本块测量写进预分配槽（零分配），控制线程每 ≤ 20 ms 读一次判失速。
                        if (generator.candidate.present) {
                            val emitMs = (t3 - t2) / 1_000_000f
                            val synMsF = (t2 - t1) / 1_000_000f
                            val cost = if (serialBlock) featMs + synMsF + emitMs else maxOf(featMs.toFloat(), synMsF + emitMs)
                            routeSlots.write(
                                id, routeEpochNow, cost, monoLag.toFloat(), (t1 - tQ) / 1_000_000f, blockOrder.pending,
                                ringProbe?.outUnderruns() ?: 0L, voiced = true, hardError = synHardError,
                            )
                        }
                        synHardError = false
                        if (Log.isLoggable(TAG, Log.DEBUG)) {
                            Log.d(TAG, "native 块#$id hubert=${(tR - tH) / 1_000_000}${if (idxMs > 0) "(检索 $idxMs)" else ""} " +
                                "f0=${(tE - tR) / 1_000_000} 特征=${featMs} 排队=${(t1 - tQ) / 1_000_000} 合成=$lastSynMs " +
                                "推送=${(t3 - t2) / 1_000_000} 就绪到推送=${lag}ms 在途=${blockOrder.pending} blockMs=$blockMs gate=$decision")
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "native 合成失败", t)
                        onStatus("合成失败：${t.message}（本块已补静音）")
                        emit(FloatArray(config.tier.len * GeneratorOutputRate.samplesPerFrame(generatorAtFeature.outputSampleRate)), generatorAtFeature, applyHotSwapTransition = false)
                        val tErr = System.nanoTime()
                        telemetry?.recordBlock(
                            seq = id,
                            nowNanoTime = tErr,
                            gateCode = AudioTimelineTelemetry.GATE_ERROR,
                            decimUs = decimUs,
                            hubertUs = hubertUs,
                            indexUs = indexUs,
                            f0Us = f0Us,
                            featUs = featUs,
                            queueWaitUs = 0,
                            synUs = 0,
                            emitUs = 0,
                            workMs = 0,
                            blockBudgetMs = config.tier.blockMs,
                            monotonicLagMs = ((tErr - tSubmitMono) / 1_000_000L).coerceAtLeast(0L).toInt(),
                            legacyLagMs = ((tErr - tAvail) / 1_000_000L).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
                            clockSkewMs = clockSkewMs,
                            inFlight = blockOrder.pending,
                            inRingMs = ringProbe?.inRingMs() ?: 0,
                            outRingMs = ringProbe?.outRingMs() ?: 0,
                            outUnderrunsCum = ringProbe?.outUnderruns() ?: 0L,
                            inOverrunsCum = ringProbe?.inOverruns() ?: 0L,
                            inDropsCum = ringProbe?.inDrops() ?: 0L,
                            engineDropsCum = dropped,
                            overBudget = false,
                        )
                    } finally {
                        lease.release()
                        blockOrder.finish()
                        done?.countDown()
                    }
                }
                synEnqueued = true
                done?.let { runCatching { it.await() } }
            } catch (t: Throwable) {
                if (!synEnqueued) generatorLease?.cancel()
                if (NativeFailurePolicy.suppressFeatureFailure(running, t is java.util.concurrent.RejectedExecutionException)) {
                    Log.d(TAG, "native feature task ended during stop", t)
                    if (!synEnqueued) runCatching { blockOrder.finish() }
                } else {
                    Log.e(TAG, "native 特征失败", t)
                    onStatus("特征失败：${t.message}（本块已补静音）")
                    // 只有合成任务尚未入队时才由这里补静音；已入队时名额归合成任务的 finally 释放。
                    if (!synEnqueued) emitSilence(block, tAvail, System.nanoTime(), id, tSubmitMono, clockSkewMs, AudioTimelineTelemetry.GATE_ERROR)
                }
            }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            runCatching { blockOrder.finish() }
        }
    }

    /** 音高：按当前音高会话走 RMVPE 或 FCPE，输出同为 100 帧/秒的 f0（Hz，0 = 清音），1.02 s 窗口 103 帧。 */
    private fun runF0(x16: FloatArray, advance: Int = 0): FloatArray {
        val s = f0Session ?: throw NativeEngineException("音高会话未建立")
        return if (f0KindInUse == 1) runFcpe(s, x16) else runRmvpe(s, x16, advance)
    }

    /** FCPE：Slaney log-mel [1,T,128] → salience [1,T,360] → local_argmax（阈值见声学开关：严格 0.02 / 旧 0.006）。 */
    private fun runFcpe(s: OrtSession, x16: FloatArray): FloatArray {
        val mel = FcpeMel.logMel(x16)
        val t = FcpeMel.frames(x16.size)
        OnnxTensor.createTensor(env, NativeFeatureInput.fill(mel), longArrayOf(1, t.toLong(), FcpeMel.N_MELS.toLong())).use { tin ->
            s.run(mapOf(s.inputNames.first() to tin)).use { res ->
                val o = res.get(0) as OnnxTensor
                val sh = (o.info as TensorInfo).shape
                val tt = sh[1].toInt(); val d = sh[2].toInt()
                val all = FloatArray(tt * d); o.floatBuffer.get(all)
                return Fcpe.decode(all, tt, acoustic.fcpeThreshold)
                    .also { if (acoustic.tracker || acoustic.formantShift) f0PeakCount = F0Confidence.peaks(all, tt, d, f0Peak) }
            }
        }
    }

    /** RMVPE：HTK log-mel [1,128,T] → salience [1,T,360] → decode（阈值 0.03）；advance>0 时用 Sliding 复用。 */
    private fun runRmvpe(s: OrtSession, x16: FloatArray, advance: Int = 0): FloatArray {
        val mel = if (advance > 0) streamMel.logMel(x16, advance) else NativeMel.logMel(x16)
        val nMels = mel.size
        val frames = mel[0].size
        val (flat, total) = Rmvpe.padMel(mel)
        val name = s.inputNames.first()
        OnnxTensor.createTensor(env, NativeFeatureInput.fill(flat), longArrayOf(1, nMels.toLong(), total.toLong())).use { tin ->
            s.run(mapOf(name to tin)).use { res ->
                val o = res.get(0) as OnnxTensor
                val d = (o.info as TensorInfo).shape[2].toInt()
                val all = o.floatBuffer.takeCopiedFloats()
                require(all.size.toLong() >= total.toLong() * d) { "RMVPE 输出长度不足" }
                return Rmvpe.decode(all, frames, d)
                    .also { if (acoustic.tracker || acoustic.formantShift) f0PeakCount = F0Confidence.peaks(all, frames, d, f0Peak) }
            }
        }
    }

    /**
     * 合成：QNN EP 整图优先（未损坏时），失败即在本块回退 ORT 整图并记 qnnBroken（之后所有块直接走 ORT）。
     * 输出按名取 "audio"（ORT Java 1.22 规则：get(String) 返回 Optional，必须 .orElse(null)）；
     * 按名取不到时回退按序取第 0 个输出（与 MicMask runOrt 的 res.get(0) 同款）。
     */
    private fun runNetG(generator: GeneratorSession, phone: FloatArray, pitch: LongArray, pitchf: FloatArray): FloatArray {
        // T-108 N2：候选只在路由开启时用；run 前后写单调心跳给看门狗。硬错（异常 / NaN / 长度错）立即撤销路由，
        // 本块用基础 QDQ 重算一次（同一角色、同一输入），同一 seq 只交付一次。
        val lease = generator.candidate
        val q = lease.acquire()
        if (q != null) {
            routeSlots.runStarted(routeEpochNow, System.nanoTime() / 1_000_000)
            try {
                val y = runOrt(q, phone, pitch, pitchf)
                val expected = generator.frames * GeneratorOutputRate.samplesPerFrame(generator.outputSampleRate)
                if (y.size != expected) throw NativeEngineException("NPU 输出长度 ${y.size} ≠ $expected（截长补短前）")
                backendInUse = ProviderProfile.backendLabel(generator.placement)
                return y
            } catch (t: Throwable) {
                synHardError = true
                lease.revoke()
                backendInUse = "CPU"
                // T-108 N1：运行失败按类别记冷却（落盘放到后台线程，合成线程不做文件 IO）。
                generator.candidateCtx?.let { ctx -> Thread({ NativeQnn.recordFailure(ctx, "run", t) }, "whale-qnn-failure").apply { isDaemon = true; start() } }
                Log.e(TAG, "QNN EP 合成失败，回退 ORT 整图", t)
                onStatus("NPU 合成失败，已回退 CPU（本块走 CPU）")
            } finally {
                routeSlots.runFinished()
                lease.release()
            }
        }
        val y = runOrt(generator.ort, phone, pitch, pitchf)
        if (lease.present && !lease.routed) routeSlots.cpuDelivered(routeEpochNow)
        return y
    }

    private fun runOrt(s: OrtSession, phone: FloatArray, pitch: LongArray, pitchf: FloatArray): FloatArray {
        withStreamResult(s, phone, pitch, pitchf) { res ->
            val tensor = (res.get("audio").orElse(null) as? OnnxTensor)
                ?: (res.get(0) as? OnnxTensor)
                ?: throw NativeEngineException("生成器无输出（既无 audio 也无第 0 输出）")
            val y = tensor.floatBuffer.takeCopiedFloats()
            checkWave(y, null)
            return y
        }
    }

    /** 生成器输出长度对齐：期望 图帧数 L × 每帧点数（pthkit 标准档 35×480=16,800 @48k）；长了截断，短了补零并记日志。 */
    private fun fitOutput(y: FloatArray, expected: Int): FloatArray {
        if (y.size == expected) return y
        Log.w(TAG, "生成器输出长度 ${y.size} 与期望 $expected 不符，已对齐（长截断/短补零）")
        return if (y.size > expected) y.copyOf(expected) else y.copyOf(expected)
    }

    /** 波形校验：非空、全部有限；expected 非空时长度也须一致。 */
    private fun checkWave(y: FloatArray, expected: Int?) {
        check(y.isNotEmpty() && y.all { it.isFinite() }) { "合成输出长度或数值异常" }
        if (expected != null) check(y.size == expected) { "合成输出长度 ${y.size} 与期望 $expected 不符" }
    }

    private inline fun <R> withStreamResult(s: OrtSession, phone: FloatArray, pitch: LongArray,
            pitchf: FloatArray, read: (OrtSession.Result) -> R): R {
        val buf = RvcSynthInputs.fill(phone, pitch, pitchf)
        val frames = longArrayOf(1, T.toLong())
        OnnxTensor.createTensor(env, buf.phone, longArrayOf(1, T.toLong(), (phone.size / T).toLong())).use { a ->
            OnnxTensor.createTensor(env, buf.pitch, frames).use { b ->
                OnnxTensor.createTensor(env, buf.pitchf, frames).use { c ->
                    return s.run(withPh0(s, mapOf("phone" to a, "pitch" to b, "pitchf" to c), ph0Now)).use(read)
                }
            }
        }
    }

    /**
     * 相位锁定输入：会话声明了 ph0 输入时才附加 ph0[1,1,1]（单位：周，当前累进相位）；
     * 未声明时原样返回。张量按线程缓存复用（MicMask LiveRvc.kt:143-150 withPh0 同款；
     * 每个线程一个直接内存张量，推理在合成线程里串行，改 buffer 即改值，不每块新建；
     * 这里的小张量随 GC 释放，不单独关闭）。
     */
    private val phLocal = ThreadLocal<Pair<java.nio.FloatBuffer, OnnxTensor>>()
    private fun withPh0(s: OrtSession, m: Map<String, OnnxTensor>, ph: Float): Map<String, OnnxTensor> {
        if (PhaseLock.INPUT !in s.inputNames) return m
        val p = phLocal.get() ?: run {
            val b = java.nio.ByteBuffer.allocateDirect(4).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
            (b to OnnxTensor.createTensor(env, b, longArrayOf(1, 1, 1))).also { phLocal.set(it) }
        }
        p.first.put(0, ph)
        return m + (PhaseLock.INPUT to p.second)
    }

    /**
     * 拼接并播出：SOLA2（固定 hop 长度）或固定 50 ms 淡化，AUTO 时按生成器是否相位锁定选择（声学 A3）；非 48k 角色先经 FloatResampler 对齐到 48k 后交 onOutput。
     * @return 播出的 float 采样数，始终恒等于 BLOCK_S。
     */
    private fun emit(
        y: FloatArray,
        generator: GeneratorSession = activeGenerator
            ?: throw NativeEngineException("播出时没有活动生成器"),
        applyHotSwapTransition: Boolean = true,
        rmsMix: Float = VoiceParamDefaults.RMS_MIX,
        inputEnvelope: FloatArray? = null,
        /** 【声学 C3】本块共振峰偏移（半音）；0 = 不偏移。 */
        formantSt: Float = 0f,
        /** T-107 A2：逐帧 rEff（平滑增益实验）；null = 旧路径。 */
        rateFrames: FloatArray? = null,
        /** T-107 A3：C3 逐帧清浊目标（播出帧 + 前瞻帧）；null = 整块偏移（旧行为）。 */
        voicing: FloatArray? = null,
    ): Int {
        if (!running) return 0
        val blockSamples = config.tier.blockSamples
        // 角色 sr != 48k 时先把生成器输出重采样到 48k（FloatResampler，与注入口共用 RvcResampler.Core：
        //  默认三次插值、开发者开关可切线性；float 进 float 出，见 FloatResampler 注释）。
        // 重采样后长度恒为 tier.len×480（40k 角色：14,000×48/40=16,800；32k：11,200×48/32=16,800）。
        // P0：按生成器实际输出率判断；pthkit 模板图尾已是 48k → 直通零损耗，真 32/40k 外部图只转一次。
        val y48 = if (generator.outputSampleRate == SR) y else floatResampler.process(y, generator.outputSampleRate)
        // 高级档（CUT=5）：丢掉输出最前面 CUT 帧（输出与窗口末端对齐，丢的是最旧的部分；MicMask LiveRvc.kt:95 同款）。
        // 标准/省电档 CUT=0，不丢。丢完后长度恒为 BLOCK_S + XF（高级：16,800−2,400=14,400=12,000+2,400）。
        val cutSamples = config.tier.cut * UPP
        val yCut = if (cutSamples > 0) {
            require(y48.size > cutSamples) { "生成器输出 ${y48.size} 短于 CUT $cutSamples" }
            y48.copyOfRange(cutSamples, y48.size)
        } else y48
        val yFit = fitOutput(yCut, blockSamples + XF)
        val tail = prevTail
        // 【声学 A3】AUTO：本生成器的相位锁定真正生效 → 固定淡化；否则 SOLA2。热切换到另一种模型时按新生成器重选。
        val phaseLocked = generator.phaseLocked
        val mode = SplicePolicy.effective(config.splice, phaseLocked)
        if (mode != spliceState.effective || phaseLocked != spliceState.phaseLocked) {
            if (mode != NativeEngineConfig.SpliceMode.SOLA) sola.reset()
            spliceState.effective = mode
            spliceState.phaseLocked = phaseLocked
        }
        val adaptive = acoustic.adaptiveCrossfade
        val spliced = when {
            mode == NativeEngineConfig.SpliceMode.SOLA && (tail == null || sola.hasPrior()) ->
                sola.splice(tail, yFit, blockSamples, adaptive)
            tail == null -> sola.passthrough(yFit, blockSamples)
            // 刚切到 SOLA 的那一块还没有上一块可比：先固定淡化，同时记成 SOLA 的上一块。
            mode == NativeEngineConfig.SpliceMode.SOLA ->
                sola.fixedFade(tail, yFit, blockSamples, fadeIn, adaptive).also { sola.prime(yFit) }
            else -> sola.fixedFade(tail, yFit, blockSamples, fadeIn, adaptive)
        }
        prevTail = spliced.nextTail
        val isPublishedGenerator = generator === activeGenerator
        val output = if (applyHotSwapTransition && hotSwapCrossfadePending && isPublishedGenerator) {
            hotSwapCrossfadePending = false
            if (outputTailValid) NativeHotSwapCrossfade.apply(outputTail, spliced.pcm) else spliced.pcm
        } else {
            spliced.pcm
        }
        // RMS 包络混合在合成线程、交给 onOutput 之前完成；rmsMix ≥ 0.999 时为零运算直通。
        // T-107 A2：两条路径都用合成线程自有缓冲，每块零分配；平滑增益只在实验开关 + A4 对齐时走。
        if (rateFrames != null) smoothedGain.apply(output, inputEnvelope, rateFrames)
        else RmsEnvelopeMix.applyWith(output, inputEnvelope, rmsMix, synthOutEnv, synthGains)
        // 【声学 C3】输出侧共振峰偏移（默认关）：倒谱包络弯折，用生成器 50ms 前视补齐帧，不增加延迟、不改音高。
        // T-107 A3：按对应音频时刻做清浊渐变——掩码按 SOLA 位移对齐，稳定清音逐点等于干声，前视只读不改。
        if (acoustic.formantShift) {
            if (voicing != null) formantShifter.processBlend(output, output.size, spliced.nextTail, formantSt, voicing, config.tier.block, spliced.shift)
            else formantShifter.process(output, output.size, spliced.nextTail, formantSt)
        }
        // 【声学 B1】后级机架：EQ / 压缩 / 混响 / 限幅作用在变声后的声音上（合成线程，原生零分配；没有后级时直通）。
        if (detachedPostRack != null) detachedPostRack.processInPlace(output, output.size) else com.rvc.app.EchidnaRack.processPost(output, output.size)
        rememberOutputTail(output)
        onOutput(output)
        return output.size
    }

    /** Keep the final 30 ms, not the model overlap, for the next generator-boundary transition. */
    private fun rememberOutputTail(pcm: FloatArray) {
        outputTail.fill(0f)
        val count = minOf(outputTail.size, pcm.size)
        if (count > 0) System.arraycopy(pcm, pcm.size - count, outputTail, outputTail.size - count, count)
        outputTailValid = true
    }

    /**
     * 静音块：经合成线程送出（MicMask LiveRvc.kt:1903-1927 emitSilence 同款路由）。
     * 必须走 synExec，不能在特征线程直接调 onOutput：OutputSpscRing 是单生产者环，
     * 生产者只能是合成线程；特征线程与合成线程同时写会破坏 SPSC 的单写者假设。
     * 与 MicMask 的区别：M3 不按上一块的 lag 配速等待（MicMask 的 silencePaceCredit 依赖注入侧的
     * BufferedIo 节拍，WhaleVC 的播放线程已按 AudioTrack 20 ms 节拍取数，静音块直接交出）；
     * 该差异须真机试听确认无“静音→说话时间轴跳变”（U-M3-12）。
     */
    private fun emitSilence(
        block: NativeBlockOrder.Block,
        tAvail: Long,
        t0: Long = System.nanoTime(),
        seq: Long = 0L,
        tSubmitMono: Long = t0,
        clockSkewMs: Int = 0,
        gateCode: Int = AudioTimelineTelemetry.GATE_QUIET,
    ) {
        try {
            synExec.execute {
                try {
                    if (!running) return@execute
                    val t1 = System.nanoTime()
                    val output = NativeSola.fadeOutToSilence(
                        previousTail = prevTail,
                        outputSamples = config.tier.blockSamples,
                        fadeSamples = NativeSola.SILENCE_FADE_SAMPLES,
                        into = silenceBuf,
                    )
                    prevTail = null
                    sola.reset()
                    if (acoustic.formantShift) formantShifter.reset()
                    // 【声学 B1】静音块也过后级：混响尾巴与压缩释放自然收尾，不在门限处被一刀切断。
                    if (detachedPostRack != null) detachedPostRack.processInPlace(output, output.size) else com.rvc.app.EchidnaRack.processPost(output, output.size)
                    rememberOutputTail(output)
                    onOutput(output)
                    val t3 = System.nanoTime()
                    val lag = (t3 - tAvail) / 1_000_000
                    lastLagMs = lag
                    telemetry?.recordBlock(
                        seq = seq,
                        nowNanoTime = t3,
                        gateCode = gateCode,
                        decimUs = 0,
                        hubertUs = 0,
                        indexUs = 0,
                        f0Us = 0,
                        featUs = ((t1 - t0) / 1_000L).coerceAtLeast(0L).toInt(),
                        queueWaitUs = 0,
                        synUs = 0,
                        emitUs = ((t3 - t1) / 1_000L).coerceAtLeast(0L).toInt(),
                        workMs = 0,
                        blockBudgetMs = config.tier.blockMs,
                        monotonicLagMs = ((t3 - tSubmitMono) / 1_000_000L).coerceAtLeast(0L).toInt(),
                        legacyLagMs = lag.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
                        clockSkewMs = clockSkewMs,
                        inFlight = blockOrder.pending,
                        inRingMs = ringProbe?.inRingMs() ?: 0,
                        outRingMs = ringProbe?.outRingMs() ?: 0,
                        outUnderrunsCum = ringProbe?.outUnderruns() ?: 0L,
                        inOverrunsCum = ringProbe?.inOverruns() ?: 0L,
                        inDropsCum = ringProbe?.inDrops() ?: 0L,
                        engineDropsCum = dropped,
                        overBudget = false,
                    )
                } finally {
                    blockOrder.finish()
                }
            }
        } catch (t: Throwable) {
            // 执行器已停：直接放行名额，不再补静音。
            runCatching { blockOrder.finish() }
            Log.w(TAG, "native 静音块投递失败（引擎已停）", t)
        }
    }

    private val closeScheduled = AtomicBoolean(false)
    private val workersExitedNotified = AtomicBoolean(false)
    private fun notifyWorkersExited() {
        if (workersExitedNotified.compareAndSet(false, true)) onWorkersExited?.let { cb -> runCatching(cb) }
    }

    private fun closeSessionsWhenWorkersExit() {
        // 【性能 P6】音高线程也用着音高会话：三个执行线程都退出后才关会话。
        if (featExec.isTerminated && f0Exec.isTerminated && synExec.isTerminated) {
            closeSessions()
            hotSwapCoordinator?.closeRetireExecutor()
            notifyWorkersExited()
            return
        }
        if (!closeScheduled.compareAndSet(false, true)) return
        Thread({
            var interrupted = false
            while (!featExec.isTerminated || !f0Exec.isTerminated || !synExec.isTerminated) {
                try {
                    featExec.awaitTermination(1, TimeUnit.SECONDS)
                    f0Exec.awaitTermination(1, TimeUnit.SECONDS)
                    synExec.awaitTermination(1, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            closeSessions()
            hotSwapCoordinator?.closeRetireExecutor()
            notifyWorkersExited()
            if (interrupted) Thread.currentThread().interrupt()
        }, "whale-native-close").apply { isDaemon = true; start() }
    }

    /** 停止引擎：中断两个执行器，等会话调用真正退出后关 owned sessions；进程级 ORT Environment 不归本引擎所有。 */
    fun stop(silent: Boolean = false) {
        // T-108 N2：停机优先于一切恢复操作。
        routeController?.stop()
        routeLoop = null
        synchronized(routeSlots) { routeExec?.shutdownNow(); routeExec = null }
        val wasRunning = running
        synchronized(generatorLeaseLock) {
            running = false
            cancelGeneratorLeasesLocked()
        }
        synchronized(f0SwapLock) {
            pendingF0Sessions.toList().forEach {
                pendingF0Sessions.remove(it)
                it.close()
            }
        }
        hotSwapCoordinator?.shutdown()
        if (!wasRunning) {
            featExec.shutdownNow()
            f0Exec.shutdownNow()
            synExec.shutdownNow()
            closeSessionsWhenWorkersExit()
            return
        }
        featExec.shutdownNow()
        f0Exec.shutdownNow()
        synExec.shutdownNow()
        closeSessionsWhenWorkersExit()
        if (NativeFailurePolicy.shouldReportStop(silent)) onStatus("原生引擎已停止")
        Log.i(TAG, "native stop blocks=$nBlocks dropped=$dropped gated=$gated")
    }

    private fun closeSessions() {
        synchronized(f0SwapLock) {
            pendingF0Sessions.toList().forEach {
                pendingF0Sessions.remove(it)
                it.close()
            }
        }
        runCatching { hubert?.closeOwned() }
        runCatching { f0Session?.closeOwned() }
        val active = activeGenerator
        if (active != null) {
            active.closeWhenIdle()
        } else {
            runCatching { netGOrt?.closeOwned() }
            runCatching { netGQnn?.closeOwned() }
        }
        hubert = null; f0Session = null; netGOrt = null; netGQnn = null
        activeGenerator = null
        index = null
        qnnCtx = null
        closeInferenceAdpf(featAdpfSession); featAdpfSession = null
        closeInferenceAdpf(synAdpfSession); synAdpfSession = null
        closeInferenceAdpf(f0AdpfSession); f0AdpfSession = null
        _hotSwapState.value = NativeHotSwapState.Idle
    }

    /**
     * 不移植清单（有意为之，理由逐条）：
     *  - CpuPin 亲和性（MicMask 的 affinity.*）：WhaleVC 没有 CpuPin 类；M3 用线程优先级（boost()，URGENT_AUDIO/-10）
     *    与 effThreads() 的核数查表代替。绑核是 M3b 项（U-M3-10）。
     *  - PerfHint（ADPF）：MicMask 的 hint 依赖 shell 侧 InjectorService 设 Context 提供者；WhaleVC 的三线程骨架
     *    已有自己的 PerformanceHintManager 接线（AppAudioPreview.kt 的 adpf 逻辑），M3 不另起一套。
     *  - 声纹门（spk/SpeakerGate）：MicMask 的说话人验证模块，WhaleVC 无对应物；M3 不引入新模型依赖。
     *  - RvcTuning 测速与自动降档：M3 的档位是静态配置；首次测速 + 跟不上自动降档是 M3b 项（U-M3-11）。
     *  - TierBoundary 换档试用：换档须停引擎重建（配置不可变）；运行中换档是 M3b 项。
     *  - 共振峰 PSOLA（post()）与响度跟随：MicMask 的后处理，默认关闭；M3 默认关闭且不移植（开关本身也不留——
     *    留开关不留实现不符合交付规范；需要时由 M3b 另起一包）。
     *  - 输入/输出 TorchGate 降噪：MicMask 的可选降噪，默认关闭；WhaleVC 的降噪差异化是 RNNoise（已保留在采集侧），
     *    M3 不再引入第二套降噪。
     *  - RvcBacklog 积压压缩与 Rvc27Admit 调度：MicMask 的输入上限与在途满丢弃策略；M3 用 NativeBlockOrder（容量 3）
     *    + InputSpscRing 的 skipOldest（AppAudioPreview.kt:1345）两层已有的丢弃机制，不再引入第三套。
     *  - targetWindow 统计：MicMask 的目标录音窗口小结，供传音协议用；WhaleVC 无传音协议，不移植。
     *  - VocoderSplit / NeonVocoder / QnnVocoder.writeGraph / QnnHubert.rewrite：分离声码器整条线是 M3b 项（见 §0.8）。
     */
}
