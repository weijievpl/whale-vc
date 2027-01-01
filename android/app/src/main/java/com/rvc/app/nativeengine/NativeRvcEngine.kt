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
 * 内核的扩展缓冲与中转缓冲只在遇到更大的块时增长一次；返回的数组在长度不变时复用（稳态零分配），
 * 只在下一次 [process] 之前有效——emit 在同一次调用里就把它拷进拼接缓冲。
 * 48k 角色不走本类（直通）；状态随引擎 start()/stop() 重置。
 */
internal class FloatResampler {
    private val core = com.rvc.app.RvcResampler.Core()
    private var scratch = FloatArray(0)
    private var exact = FloatArray(0)

    fun reset() = core.reset()

    fun process(src: FloatArray, srcRate: Int): FloatArray {
        if (src.isEmpty()) return FloatArray(0)
        val need = core.maxOutputFor(src.size, srcRate)
        if (scratch.size < need) scratch = FloatArray(need)
        val count = core.processInto(src, src.size, srcRate, scratch, com.rvc.app.RvcResampler.cubicEnabled)
        if (exact.size != count) exact = FloatArray(count)
        System.arraycopy(scratch, 0, exact, 0, count)
        return exact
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
    /**
     * T-116 P2-A1：新角色的声音快照（参数 / C2 / D1 驱动），随新生成器在同一切换点生效。
     * 加载期间用户的调整直接写进这一格，落地时不会被请求时的旧值覆盖。
     */
    val voice: RoleVoiceCell? = null,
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

    /** 把 [previousTail] 等功率淡出、叠进 [out] 开头（原地，零分配）；两边必须处在同一个处理阶段（见 [SwapFade]）。 */
    fun blendInPlace(previousTail: FloatArray, out: FloatArray) {
        for (i in out.indices) out[i] = out[i].finiteOrZero().coerceIn(-1f, 1f)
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
        val superseded: List<PendingCandidate<C>>
        synchronized(lock) {
            if (stopped) return false
            generation = nextGeneration.incrementAndGet()
            currentGeneration = generation
            // T-110 P1-1：被取代的待应用候选现在就退役，不等它排到的 apply——它占着额度，新请求要等它真正关完才能建。
            superseded = pending.toList()
            pending.clear()
            publishLocked(NativeHotSwapState.Loading(request.roleId))
        }
        superseded.forEach(::retireAsync)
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
    /**
     * 合成出的 PCM（@48k，float）交给调用方（AppAudioPreview 的 OutputSpscRing）。只在 synExec 线程内同步调用；
     * 返回真正收下的采样数（输出环写满时会少于整块，不算送达）。
     */
    private val onOutput: (FloatArray) -> Int,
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
    /** T-130：这次启动每一步的用时，由发起方建好传进来（从点下开始算起）；离线转换不关心，用默认的即可。 */
    private val timeline: StartTimeline = StartTimeline(),
    /** T-187：跟不上时告诉外面；给了它才试跑、才退让。转换文件和试衣间不赶时间，不给。 */
    private val strain: StrainListener? = null,
    /** 开起来之前要不要拿真模型试跑（一两秒，结果会记住）。 */
    private val tryOut: Boolean = false,
    /** 一次变声一份：中途换上来的引擎接着往下记。 */
    private val reliefLog: ReliefLog = ReliefLog(),
    /** T-205：换上来的音色要出第一个音了（角色目录名），在合成线程上、交给 [onOutput] 之前说一声。 */
    private val onVoice: ((String) -> Unit)? = null,
    /** T-215：接下来交给 [onOutput] 的这一段是停顿块，没有推理，送得比说话的早。同一条线程、紧挨着叫。 */
    private val onIdleBlock: (() -> Unit)? = null,
    /** T-220：接下来交给 [onOutput] 的这一段，第一个样本对应哪一刻的录音。同一条线程、紧挨着叫。 */
    private val onHeard: HeardListener? = null,
    /** T-218：识别音高的模型一个能用的都不剩了，变声没法继续。后台线程上叫，最多一次。 */
    private val onPitchLost: ((Throwable) -> Unit)? = null,
) {
    private class GeneratorSession(
        val role: StreamQdqRole,
        /** T-110 P1-1：基础图会话连同它预占的额度，由本对象唯一持有，真正关完才归还。 */
        private val base: OwnedGenerator<OrtSession>,
        val index: FaissIvfIndex?,
        val embeddingDim: Int,
        /** P0：选中生成器图的帧数 L（标准 / 高级档图 35，省电 / 高音质档图 55）。 */
        val frames: Int,
        /** P0：该图的实际输出采样率（pthkit 模板为 48k），与角色训练率 role.sr 无关。 */
        val outputSampleRate: Int,
        /** T-116 P2-A1：随这个生成器一起生效的声音快照（参数 / C2 / D1 驱动）；特征线程每块租到会话后读一次。 */
        val voice: RoleVoiceCell,
        /** T-116 P2-A2：会话序号，合成线程据此认出换了角色。 */
        val serial: Long,
        /** T-216：这张图的身份（摘要）；认不出来时为 null，试出来的摆法就不存。 */
        val graph: String?,
        /** T-108 N2：QNN 候选的放置证据（只有 npuEvidence 才会留下 qnn 会话、才标 NPU）。 */
        initialPlacement: ProviderProfile.Result? = null,
    ) {
        val ort: OrtSession get() = base.session

        /**
         * T-108 N2：候选（NPU / 末级 FP32）与基础 QDQ 分开计数的路由束。合成线程只 acquire / release；撤销、关闭由控制线程做，
         * 等在用的 run 真实退出后只关一次并归还额度。
         */
        @Volatile var candidate: CandidateLease<LiveCandidate> = CandidateLease(null) {}
            private set
        @Volatile var candidateCtx: NativeQnn.QnnContext? = null
            private set
        @Volatile var placement: ProviderProfile.Result? = initialPlacement
            private set

        /** T-110 P1-2：候选所属的那一代路由（租约 + 槽 + 心跳 + 许可）；合成线程每块读一次，发布前为 null（走基础图）。 */
        @Volatile var route: RouteGeneration<LiveCandidate>? = null

        /**
         * 接管候选的所有权（会话 + 额度）：之后只由路由束关闭一次，关完归还额度。
         * T-110 P1-3：本会话已经要求关闭时返回 null（不接收，由调用方关掉候选）——关闭动作只做一次，迟到的候选没人再收。
         */
        fun adoptCandidate(owner: OwnedGenerator<LiveCandidate>, ctx: NativeQnn.QnnContext?, evidence: ProviderProfile.Result?): CandidateLease<LiveCandidate>? =
            synchronized(closeLock) {
                if (closeRequested.get() || closed.get()) return@synchronized null
                candidateCtx = ctx
                placement = evidence
                CandidateLease(owner.session) { owner.close() }.also { candidate = it }
            }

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
                // T-107 C1 / T-110 P1-1：会话真正关闭后才归还生成器额度（待关闭的实例也占额度）。
                runCatching { base.close() }
            }
            if (interrupted) Thread.currentThread().interrupt()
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
        /** T-110 P1-1：等额度的上限——重开时等上一次引擎关完、热切时等旧角色 / 探测退完、候选只在有余量时用。 */
        const val START_QUOTA_WAIT_MS = 10_000L
        const val HOT_SWAP_QUOTA_WAIT_MS = 30_000L
        const val CANDIDATE_QUOTA_WAIT_MS = 5_000L
        /** 第一次用的音色要核对权重、切图、建缓存、试跑，慢手机上要十几秒。 */
        private const val FAST_WAIT_NS = 30_000_000_000L
        /** T-116：末级 FP32 准入时计时的探针次数（首跑不计）。 */
        const val TAIL19_TIMED_PROBES = 3
        /** T-187：真模型试跑计时的遍数（第一遍不计）。 */
        const val FIT_ROUNDS = 2
        /** 停止变声会把排着的试跑清掉，等的这一头不能跟着永远等下去。 */
        const val FIT_LIMIT_S = 20L
        /** T-218：换音高模型时最多等排着的块这么久。 */
        private const val SWAP_LIMIT_S = 10L
        /** T-216：再慢也按这么多记，免得算平均时溢出。 */
        private const val MAX_LAG_MS = 60_000L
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
     * T-116 P2-A1：角色声音快照（参数 / C2 音域 / D1 驱动）的唯一写入口。每个生成器会话自带一格不可变快照，
     * 特征线程每块租到会话后读一次；不触碰 Oboe 回调、输出环写者或热切换代际闸门。
     */
    private val voiceBoard = RoleVoiceBoard({ rangeMapOn() }) { centerHz, key -> newFrameDriver(centerHz, key) }
    private val generatorSerial = AtomicLong(0L)

    private fun rangeMapOn(): Boolean = acoustic.rangeMap

    /** T-219：最近一块真正用上的那份角色取值。特征线程写一个引用，界面来读。 */
    @Volatile private var zoneTaken: RoleVoice? = null

    /** 音域映射现在用的是哪个角色的第几版；还没有一块用过、或者停了，返回 null。 */
    internal fun zoneReceipt(): com.rvc.app.audio.ZoneReceipt? = zoneTaken?.takeIf { running }?.let {
        com.rvc.app.audio.ZoneReceipt(it.roleKey, it.rangeRev, if (acoustic.rangeMap) it.range?.roleCenterHz else null, acoustic.rangeMap)
    }

    /** 这个目录里装的是哪个模型。只在启动、换角色时读一次清单。 */
    private fun weightsOf(roleDir: File): Set<String> = com.rvc.app.RoleManager.modelDigests(roleDir).toSet()

    /** 【声学 D1】开关打开时才建追踪器（非实时线程调用）。 */
    private fun newFrameDriver(centerHz: Float, snapshotKey: String): AdaptiveFrameDriver? =
        if (acoustic.tracker) AdaptiveFrameDriver.forRole(T, centerHz, snapshotKey, driverCounters) else null

    /**
     * 用户调参（PR-D2a / P2-13）：写给参数所属的角色，下一块生效。新角色还在加载时记给新角色、随它一起生效，
     * 正在出声的旧角色不受影响。
     */
    fun updateLiveParams(roleDir: File?, params: LiveVoiceParams): Boolean =
        voiceBoard.updateParams(roleDir?.let { com.rvc.app.audio.PitchRangeSession.keyOf(it) }, params)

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
    /** T-140：[gated] 里因为「只剩房间底噪」而跳过的块。 */
    @Volatile var gatedRoom = 0L; private set
    /** T-108 N2：后端标签只认放置证据（NPU / NPU+CPU / CPU），不再在建会话或 run 成功后宣称 QNN。 */
    @Volatile var backendInUse: String = "CPU"; private set
    /** T-116：实际在出声的生成器精度；末级 FP32 候选装好才是 LIVE_TAIL19，完整的基础图块写进输出环后回到 QDQ。 */
    @Volatile private var precisionInUse = com.rvc.app.pthimport.Precision.QDQ
    /** T-116：请求了末级 FP32 却没在用的原因（报告头用）。 */
    @Volatile private var tail19Note: String? = null
    /**
     * T-110 P1-2 / P1-3：失速回落闭环与候选的安装、切角色、停机都归它管（每 ≤ 20 ms 巡检一次，每代独立快照）。
     * 标签只在三处改：安装候选时（有放置证据）、CPU 块真正写进输出环之后、换角色时。
     */
    private val routes = RouteSupervisor<LiveCandidate>(
        config.tier.blockMs.toLong(), ROUTE_TICK_MS, onCpuInUse = { baseInUse() }, onStatus = onStatus,
    )
    /** T-110 P1-4：合成线程独占的出口判定（采用候选 / 补算 / 丢弃，每个序号只写一次环）。 */
    private val routeSynth = RouteSynth()

    /** 出声的是基础 QDQ（CPU）；只改字段。 */
    private fun baseInUse() {
        backendInUse = "CPU"
        precisionInUse = com.rvc.app.pthimport.Precision.QDQ
        if (synthReport.inUse) synthReport.refused(SynthReport.fallback(activeGenerator?.route?.lastReason, fastTrouble))
    }

    /** T-189：快速声码器用上了没有、为什么没用上、快了多少。 */
    private val synthReport = SynthReport()
    /** T-189：快速声码器算错时的说明（合成线程写）。 */
    @Volatile private var fastTrouble: String? = null
    /** T-189：录音排在样本时钟的哪里（投递线程独占）。 */
    private val clock = SampleClock(config.tier.blockMs)
    /** T-189：声码器用几条线程、帮手待在哪些大核上。 */
    @Volatile private var decoderCrew = CpuTopology.DecoderCrew(emptyList(), 1)
    /** T-189：换音色后等快速声码器备好，最多等到这个时刻（System.nanoTime）；0 = 没在等。这段时间慢不算手机跟不上。 */
    @Volatile private var fastDueNs = 0L

    private fun awaitFast() {
        fastDueNs = System.nanoTime() + FAST_WAIT_NS
    }

    /** T-189：快速声码器从头算了一块，前面又没有声音可接，开头要淡入（合成线程独占）。 */
    private var startingClean = false

    private val tail19Requested = config.precision == com.rvc.app.pthimport.Precision.LIVE_TAIL19

    /** 切角色前先退当前候选：等 run 真实退出、归还额度；等不到就拒绝热切（不并发关正在 run 的会话）。 */
    private fun retireCandidateForSwap(session: GeneratorSession) {
        if (session.route?.kind == CandidateKind.FAST && synthReport.inUse) awaitFast()
        // T-110 P1-1：进行中的探测（它占着额度）与已装好的候选在同一把锁里一起作废，两者之间没有空窗。
        if (!routes.withdraw() || (running && session.candidate.present)) {
            throw NativeEngineException("${session.route?.kind?.label ?: "候选"} 推理超过 4 倍块长未返回，暂不能热切，请停止后重新开启")
        }
    }

    /** 热切生效后按余量在后台探测新角色的候选（额度不够就等旧角色退完，最多约 5 s）。 */
    private fun probeCandidateLater(session: GeneratorSession) {
        if (config.purpose != GeneratorPurpose.LIVE && config.backend != NativeEngineConfig.BackendPreference.QNN && !tail19Requested) return
        val ticket = routes.newTicket()
        routes.submit {
            if (session.candidate.present) return@submit
            if (tail19Requested) {
                openTail19(session, ticket, accept = { running && activeGenerator === session })
                return@submit
            }
            if (config.backend != NativeEngineConfig.BackendPreference.QNN) {
                openFast(session, ticket, accept = { running && activeGenerator === session })
                return@submit
            }
            openCandidate(session, session.role.generatorFor(config.tier), ticket, accept = { running && activeGenerator === session }) { genFile ->
                if (config.phaseLock) PhaseLock.prepare(genFile, session.role.generatorSha256(genFile)) ?: genFile else genFile
            }
            // T-192：NPU 没用起来，就别再挡着快速声码器。
            if (routes.isCurrent(ticket) && !session.candidate.present) openFast(session, ticket, accept = { running && activeGenerator === session })
        }
    }

    /**
     * T-110 P1-5：冷启动与热切共用的候选（NPU）流程，所有权全在 [CandidateFlow]：先占额度再建会话，证据不足、
     * 出错或角色已换都在里面关掉并归还额度；这里只把结果翻译成状态文案，绝不影响已经可用的 CPU 基础图。
     */
    private fun openCandidate(session: GeneratorSession, genFile: File, ticket: Long, accept: () -> Boolean, effectiveGraph: (File) -> File) {
        val wanted = { routes.isCurrent(ticket) && accept() }
        var forUse = genFile
        val outcome = CandidateFlow.run(
            budget = generatorBudget,
            quotaWaitMs = CANDIDATE_QUOTA_WAIT_MS,
            wanted = wanted,
            prepare = {
                forUse = effectiveGraph(genFile)
                val ctx = NativeQnn.prepare(config.copy(roleDir = session.role.dir)) { arch, libs ->
                    qnnIdentity(session.role, genFile, forUse, session.frames, session.outputSampleRate, session.embeddingDim, arch, libs)
                }
                config.qnnContext?.cacheDir?.let { NativeQnn.profilePrefixIfNeeded(ctx, it) }
                ctx
            },
            open = { ctx -> inferenceThreads.creating(InferenceStage.SYNTH) { NativeQnn.openSession(env, ctx, forUse) { sessionOptions(effS) } }.let(LiveCandidate::Graph) },
            close = { q: LiveCandidate.Graph -> q.close() },
            admit = { ctx, q ->
                NativeQnn.admit(env, ctx, q.session, session.embeddingDim, hasPh0 = forUse != genFile).also {
                    qnnPlacement = it
                    qnnOpenInfo = "${ctx.openMode} ${ctx.openMs}ms · ${ctx.arch} · K=${ctx.key?.take(12) ?: "无（不复用）"}"
                }
            },
            hasEvidence = { it.npuEvidence },
            install = { ctx, owner, evidence ->
                // T-110 P1-3：停机、换角色与提交在同一把锁里判定；不成立就由流程关掉候选、归还额度。
                routes.install(ticket, accept, adopt = { session.adoptCandidate(owner, ctx, evidence) }) { generation ->
                    backendInUse = ProviderProfile.backendLabel(evidence)
                    session.route = generation
                }
            },
        )
        if (outcome is CandidateFlow.Outcome.Failed) Log.w(TAG, "NPU 候选未启用（${outcome.stage}）：${outcome.cause.message}")
        if (!wanted()) return
        when (outcome) {
            is CandidateFlow.Outcome.NoEvidence -> onStatus("NPU 未证实承担计算（${outcome.evidence.summary()}），已用 CPU")
            is CandidateFlow.Outcome.Failed -> onStatus(
                if (outcome.stage == CandidateFlow.Stage.PREPARE) "NPU 不可用，已回退 CPU（${outcome.cause.message}）" else "NPU 建会话失败，已回退 CPU",
            )
            CandidateFlow.Outcome.NoQuota -> onStatus("生成器会话额度不足（旧角色仍在退出），本角色暂用 CPU")
            is CandidateFlow.Outcome.Installed, CandidateFlow.Outcome.Superseded -> Unit
        }
    }

    /** 末级 FP32 候选：附图、实际建会话的图（与基础图同样经相位改写）与它的缓存身份。 */
    private class Tail19Graph(val asset: com.rvc.app.pthimport.GeneratorAsset, val file: File, val identity: String)
    private class Tail19Admission(val reason: String?, val runMs: Long)

    /**
     * T-116：实时末级 19 层 FP32 候选。与 NPU 候选走同一条 [CandidateFlow] / [RouteSupervisor]：基础 QDQ 常驻，额度最多两张，
     * 失速、出错、超时都由同一套控制线程收回并退回基础图。没有附图、探针不合格或跟不上就不启用，原因写进报告头。
     */
    private fun openTail19(session: GeneratorSession, ticket: Long, accept: () -> Boolean) {
        val wanted = { routes.isCurrent(ticket) && accept() }
        tail19Note = "正在准备"
        val outcome = withSessionCreationNice {
            CandidateFlow.run(
                budget = generatorBudget,
                quotaWaitMs = CANDIDATE_QUOTA_WAIT_MS,
                wanted = wanted,
                prepare = { prepareTail19(session) },
                open = { g ->
                    inferenceThreads.creating(InferenceStage.SYNTH) { NativeOrtLoad.create(env, g.file, g.identity) { sessionOptions(effS) } }.let(LiveCandidate::Graph)
                },
                close = { s: LiveCandidate.Graph -> s.close() },
                admit = { g, s -> admitTail19(session, g, s.session) },
                hasEvidence = { it.reason == null },
                install = { _, owner, _ ->
                    routes.install(ticket, accept, adopt = { session.adoptCandidate(owner, null, null) }, kind = CandidateKind.TAIL19) { generation ->
                        precisionInUse = com.rvc.app.pthimport.Precision.LIVE_TAIL19
                        // 只在之后退回基础图时才会被读到；具体原因在路由状态里。
                        tail19Note = "运行中已退回，原因见路由状态"
                        session.route = generation
                    }
                },
            )
        }
        if (!wanted()) return
        val why = when (outcome) {
            is CandidateFlow.Outcome.Installed -> {
                onStatus("末级 FP32 已启用（单次推理 ${outcome.evidence.runMs} ms）")
                return
            }
            is CandidateFlow.Outcome.NoEvidence -> outcome.evidence.reason ?: "未通过准入"
            is CandidateFlow.Outcome.Failed -> outcome.cause.message?.lineSequence()?.firstOrNull() ?: "建会话失败"
            CandidateFlow.Outcome.NoQuota -> "旧角色的模型仍在退出，额度不足"
            CandidateFlow.Outcome.Superseded -> return
        }
        Log.w(TAG, "末级 FP32 候选未启用：$why")
        tail19Note = why
        onStatus("末级 FP32 未启用（$why），使用标准 QDQ")
    }

    private fun prepareTail19(session: GeneratorSession): Tail19Graph {
        val assets = appContext?.assets ?: throw NativeEngineException("读不到安装包模板")
        val found = LiveTail19.find(
            filesDir, session.role, session.role.generatorFor(config.tier), config.tier.len, config.phaseLock, session.outputSampleRate,
        ) { assets.open("pthkit.zip") }
        val asset = found.asset ?: throw NativeEngineException(found.reason)
        val locked = if (session.phaseLocked) PhaseLock.prepare(asset.graph, asset.graphSha256) else null
        return Tail19Graph(asset, locked ?: asset.graph, if (locked == null) asset.graphSha256 else "pl${PhaseLock.VERSION}-${asset.graphSha256}")
    }

    /** 首跑含一次性准备，不计时；之后取最快的一次与块长比。 */
    private fun admitTail19(session: GeneratorSession, graph: Tail19Graph, candidate: OrtSession): Tail19Admission {
        val expected = com.rvc.app.pthimport.ModelCheck.expectedAudioLength(session.frames, session.outputSampleRate)
        var probe = com.rvc.app.pthimport.ModelCheck.probeVoiced(env, candidate, graph.asset.emb, expected)
        var best = Long.MAX_VALUE
        repeat(TAIL19_TIMED_PROBES) {
            if (probe.problem != null) return@repeat
            val started = System.nanoTime()
            probe = com.rvc.app.pthimport.ModelCheck.probeVoiced(env, candidate, graph.asset.emb, expected)
            best = minOf(best, (System.nanoTime() - started) / 1_000_000)
        }
        val reason = LiveTail19.rejectReason(
            probe, best, config.tier.blockMs, phaseLocked = PhaseLock.INPUT in candidate.inputNames, basePhaseLocked = session.phaseLocked,
        )
        return Tail19Admission(reason, best)
    }

    /** T-189：不开快速声码器的原因；都合适返回 null。 */
    private fun fastBarred(session: GeneratorSession): String? = FastAdmission.barred(
        live = config.purpose == GeneratorPurpose.LIVE, npuInUse = session.candidate.present, highPrecision = tail19Requested,
        phaseLocked = session.phaseLocked, sampleRate = session.outputSampleRate,
    ) ?: appContext?.let { FastAdmission.crowded(freeMemoryBytes(it)) }

    /**
     * T-189：快速声码器候选，走的是和 NPU、末级 FP32 同一条 [CandidateFlow] / [RouteSupervisor]：原来的 8 位模型一直留着，
     * 失速、出错、超时都由同一套控制线程收回。用不了就悄悄用原来的，原因只写进诊断报告。
     */
    private fun openFast(session: GeneratorSession, ticket: Long, accept: () -> Boolean) {
        val wanted = { routes.isCurrent(ticket) && accept() }
        fastBarred(session)?.let {
            fastDueNs = 0L
            return synthReport.refused(it)
        }
        synthReport.refused("正在准备")
        fastTrouble = null
        awaitFast()
        val outcome = withSessionCreationNice {
            CandidateFlow.run(
                budget = generatorBudget,
                quotaWaitMs = CANDIDATE_QUOTA_WAIT_MS,
                wanted = wanted,
                prepare = { FastVoice.prepare(session.role, session.role.generatorFor(config.tier)) },
                open = { source -> buildFast(session, source) },
                close = { v: FastVoice -> v.close() },
                admit = { source, v -> admitFast(session, source, v) },
                hasEvidence = { it.reason == null },
                install = { source, owner, verdict ->
                    routes.install(ticket, accept, adopt = { session.adoptCandidate(owner, null, null) }, kind = CandidateKind.FAST) { generation ->
                        fastMemory = source.memory
                        synthReport.started(verdict.timing, "${decoderCrew.workers} 条线程，${inferenceThreads.allowance(InferenceStage.DECODER)}")
                        session.route = generation
                    }
                },
            )
        }
        if (!wanted()) return
        fastDueNs = 0L
        val why = when (outcome) {
            is CandidateFlow.Outcome.Installed -> {
                Log.i(TAG, "快速声码器已启用：${outcome.evidence.timing}")
                return
            }
            is CandidateFlow.Outcome.NoEvidence -> outcome.evidence.reason ?: "没有通过试跑"
            is CandidateFlow.Outcome.Failed -> outcome.cause.message?.lineSequence()?.firstOrNull() ?: "没有开成"
            CandidateFlow.Outcome.NoQuota -> "上一个音色的模型还没放完"
            CandidateFlow.Outcome.Superseded -> return
        }
        Log.i(TAG, "快速声码器没有启用：$why")
        synthReport.refused(why)
    }

    /** 这个音色的试跑结论存在哪；变声中算错时也记到这里，下次不再试。 */
    @Volatile private var fastMemory: File? = null

    private fun fastSetup(session: GeneratorSession): String =
        "${android.os.Build.MODEL}/${com.rvc.app.BuildConfig.VERSION_CODE}/${config.tier}/${session.frames}/$effS+${decoderCrew.workers}"

    private fun buildFast(session: GeneratorSession, source: FastVoice.Source): FastVoice {
        // 前半张图和声码器一前一后算，用同样多的线程、待在同样的大核上。
        val front = inferenceThreads.creating(InferenceStage.DECODER) { NativeOrtLoad.create(env, source.front.file, source.front.identity) { sessionOptions(decoderCrew.workers) } }
        try {
            FastVoice.checkFeatures(front, source.pack.shape.features, session.frames)
            val decoder = inferenceThreads.creating(InferenceStage.DECODER) { NativeDecoder.open(source.pack, config.tier.len, decoderCrew.workers) }
            return FastVoice(front, SpanDecoder(decoder, config.tier, session.frames))
        } catch (t: Throwable) {
            front.closeOwned()
            throw t
        }
    }

    /**
     * 这个音色第一次用：和原来的模型各跑几遍，数值正常、响度对得上、确实更快才用。结论存着，以后只跑一遍热身兼检查。
     * 开始变声前在合成线程上跑，绑的核和变声时一样；热切换之后合成线程正忙，就在后台跑。
     */
    private fun admitFast(session: GeneratorSession, source: FastVoice.Source, voice: FastVoice): FastAdmission.Verdict {
        val setup = fastSetup(session)
        val known = FastAdmission.recall(runCatching { source.memory.readText() }.getOrNull(), setup)
        known?.failure?.let { return FastAdmission.Verdict("上次用它算错过（$it）") }
        val busy = running
        val verdict = onSynthThread {
            val first = voice.probe(env, session.embeddingDim)
            val before = known?.timing
            if (first.problem != null || before != null) {
                FastAdmission.Verdict(first.problem, before ?: FastAdmission.Timing(first.ms, 0L))
            } else {
                val fast = (1..if (busy) 1 else FastAdmission.ROUNDS).map { voice.probe(env, session.embeddingDim) }.minBy { it.ms }
                val (baseMs, reference) = probeBase(session, if (busy) 1 else FIT_ROUNDS)
                val timing = FastAdmission.Timing(fast.ms, baseMs)
                FastAdmission.Verdict(FastAdmission.reject(fast.problem, timing, config.tier.blockMs, fast.loudness, reference), timing)
            }
        }
        // 边变声边量的不准，不存，下次开始变声前重新量。
        if (verdict.reason == null && known == null && !busy) runCatching { source.memory.writeText(FastAdmission.remember(setup, verdict.timing)) }
        return verdict
    }

    /** 原来的模型算一段要多久、有多响。试跑期间租着它，停机要等试完才关。 */
    private fun probeBase(session: GeneratorSession, rounds: Int): Pair<Long, Float> {
        if (!session.acquire()) throw NativeEngineException("这个音色正在关闭")
        try {
            val (phone, pitch, pitchf) = com.rvc.app.pthimport.ModelCheck.voicedProbe(session.embeddingDim)
            var best = Long.MAX_VALUE
            var loudness = 0f
            repeat(rounds) {
                val from = System.nanoTime()
                val wave = fitted(session, runOrt(session.ort, phone, pitch, pitchf))
                best = minOf(best, (System.nanoTime() - from) / 1_000_000L)
                loudness = FastVoice.loudness(wave)
            }
            return best to loudness
        } finally {
            session.release()
        }
    }

    /**
     * 在合成线程上跑完 [work] 再返回；已经在变声就在当前线程跑。中途要求停止也等手上这一遍跑完：
     * 模型不能在用着的时候关掉。还没轮到就停机的，排着的任务会被清掉，直接算取消。
     */
    private fun <R> onSynthThread(work: () -> R): R {
        if (running) return work()
        val taken = AtomicBoolean(false)
        val job = synExec.submit(java.util.concurrent.Callable {
            check(taken.compareAndSet(false, true)) { "试跑已取消" }
            inferenceThreads.keep(InferenceStage.SYNTH)
            work()
        })
        var interrupted = false
        try {
            while (true) {
                try {
                    return job.get(ROUTE_TICK_MS, TimeUnit.MILLISECONDS)
                } catch (e: java.util.concurrent.ExecutionException) {
                    throw e.cause ?: e
                } catch (_: InterruptedException) {
                    interrupted = true
                } catch (_: java.util.concurrent.TimeoutException) {
                }
                if (synExec.isShutdown && taken.compareAndSet(false, true)) throw NativeEngineException("启动已取消")
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /** 【性能 P5】ORT 工作线程继承建会话线程的 nice：候选与基础图用同一档，建完恢复原值。 */
    private inline fun <R> withSessionCreationNice(block: () -> R): R {
        val nice = InferenceSchedulePolicy.sessionCreationNice(schedule) ?: return block()
        val tid = Process.myTid()
        val before = runCatching { Process.getThreadPriority(tid) }.getOrNull()
        runCatching { Process.setThreadPriority(nice) }
        try {
            return block()
        } finally {
            if (before != null) runCatching { Process.setThreadPriority(before) }
        }
    }

    /** T-108 N2：最近一次 QNN 准入的放置证据与建会话方式（遥测用）。 */
    @Volatile private var qnnPlacement: ProviderProfile.Result? = null
    @Volatile private var qnnOpenInfo: String = ""

    private lateinit var role: StreamQdqRole
    private lateinit var env: OrtEnvironment
    private var hubert: OrtSession? = null
    /** 正在用的音高模型连同它的前端、解码、门槛。启动时和特征线程上换，别处只读。 */
    @Volatile private var pitchCore: PitchCore? = null
    /** 停机时记下的频谱是谁算的：报告多半在停下以后才导出，那时音高模型已经关了。 */
    @Volatile private var spectrumNote: String? = null
    /** 冷启动刚建好、还没交给 [activeGenerator] 的基础图；启动半途失败由 [closeSessions] 关。 */
    private var startingBase: OwnedGenerator<OrtSession>? = null
    /** 冷启动冻结的角色声音快照，随初始生成器会话生效。 */
    private var initialVoice: RoleVoiceCell? = null
    private var hubertEmb = 768
    private var netGEmb = 768
    private var index: FaissIvfIndex? = null
    /** T-141：诊断报告里检索那一段。单独存着，停机放掉映射之后还说得出刚才用的是什么；空 = 这个音色没有索引。 */
    @Volatile private var indexNote = ""
    /** 手上这个音高会话到底是哪一种（[F0Core.id]）；点名的没用上时，记的是真正在用的。停机以后还说得出来。 */
    @Volatile private var f0KindInUse = config.f0Kind
    private val pitches = PitchLadder(F0Choice.chain(F0Core.of(config.f0Kind), config.f0Plan))
    /** 跟不上时可以试着换过去的：手机里有、比现在这个小、还没试过。启动和换核时算好，合成线程只看空不空。 */
    @Volatile private var f0Lighter: List<F0Core> = emptyList()
    /** 现在这个核算一窗大约多少微秒（平滑过）；0 = 还没算过。音高线程写。 */
    @Volatile private var f0CostUs = 0f
    /** 已经在换掉的那个，接着几块还是它算不出来，不用再喊一遍。 */
    @Volatile private var pitchLeaving: PitchCore? = null
    private val f0Moves = Any()
    private val f0SwapLock = Any()
    private val generatorLeaseLock = Any()
    private val pendingF0Sessions = ConcurrentHashMap.newKeySet<PitchCore>()
    @Volatile private var activeGenerator: GeneratorSession? = null

    /** 已经出过声的那一个。只归合成线程。 */
    private var voiceHeard: GeneratorSession? = null
    private val generatorLeases = ConcurrentHashMap.newKeySet<GeneratorLease>()
    private var hotSwapCoordinator: NativeRoleHotSwapCoordinator<GeneratorSession>? = null

    private val history = NativeCaptureWindow(WIN48)
    private val windowPool = FeatureWindowPool(MAX_IN_FLIGHT, WIN48)
    /** T-133：高音质档让 HuBERT 多听前面半秒；别的档位没有这一份。 */
    private val longHubert = if (config.tier != NativeEngineConfig.Tier.LONG_CONTEXT) null
    else LongHubertWindow(MAX_IN_FLIGHT, live = config.purpose == GeneratorPurpose.LIVE)
    /** 【性能 P3】特征线程独占：HuBERT 特征包装与 f0 对齐缓冲按会话复用，不再每块新建。 */
    private var hubertFeatureCache: Pair<OrtSession, HubertFeature>? = null
    private val f0Scratch = FloatArray(T)
    /** T-216：特征线程写、合成线程还的固定槽；null = 每块新分配（对照）。 */
    @Volatile private var featureSlots: FeatureSlots? = null
    /** T-216：同一行特征不重查索引（特征线程独占）；null = 每行都查（对照）。 */
    @Volatile private var neighbourMemo: NeighbourMemo? = null
    /** T-227：流式耳朵（特征线程用）；null = 没开、不适用或者没开成，全程用原来的 HuBERT。停机以后留着给报告看。 */
    @Volatile private var ear: StreamListener? = null
    @Volatile private var earMode = StreamEarMode.OFF
    /** 选了却没用上的原因。 */
    @Volatile private var earWhy = ""
    /** 用的是哪一份，见 [StreamListener.origin]。 */
    @Volatile private var earOrigin = ""
    /** T-216：说话时按实测换线程的摆法（合成线程写）；null = 一直用开启时定的那种。 */
    @Volatile private var steady: SteadySchedule? = null
    /** 工作线程不收紧、收紧各待在哪些核上，以及全部的核；开启时排好。 */
    private var workersLoose: Map<InferenceStage, List<Int>> = emptyMap()
    private var workersTight: Map<InferenceStage, List<Int>> = emptyMap()
    private var everyCore: List<Int> = emptyList()
    /** 工作线程现在是不是收紧的；只在 [workerMoves] 锁里读写。 */
    private var workersAreTight = false
    private val workerMoves = Any()
    /** 刚算完的这一块用的是哪张图（合成线程独占）：换音色时旧的块还在排队，不能把它的结果记到新音色头上。 */
    private var steadyGraph: String? = null
    /** 底模的身份：换过底模，以前试出来的摆法不作数。 */
    @Volatile private var baseModels = ""
    /** 【声学 A2】F0 后处理（特征线程单写者）与本次会话的声学开关。 */
    private val f0Refiner = F0Refiner(T)
    /** 【声学 A5】按帧检索 / 保护的缓冲（特征线程独占）。 */
    private val frameEnergy = FloatArray(T)
    private val frameEnergySort = FloatArray(T)
    private val frameLowEnergy = BooleanArray(T)
    private val frameIndexFactor = FloatArray(T)
    private val frameProtectWeight = FloatArray(T)
    /**
     * T-107 C1 / T-110 P1-1：全进程共用的生成器会话额度（含构造中、待应用、探测、在用、退役中的每一张）。
     * 基础图、热切目标、NPU 候选都先占额度再建会话；额度不足时热切在加载线程等旧会话真正关完，候选则放弃、保留基础图。
     */
    private val generatorBudget = GeneratorBudget.process

    /** T-107 A1：所有 D1 驱动共用的诊断计数（换角色不清零）。 */
    private val driverCounters = AdaptiveFrameDriver.Counters()
    /** T-217：这一块音高核的原话（精修前的音高、逐帧置信度、门槛）；D1、清浊判定和活力都从这里取。 */
    private val pitchTrack = F0Track(T)
    private val vitality = VitalityShaper(T)
    /** T-107 A3：逐帧清浊目标（本块播出帧 + 前瞻帧），三块在途各用各的槽。 */
    private val voicingPool = FeatureWindowPool(MAX_IN_FLIGHT, config.tier.block + XF_FR)
    /** 【声学 D2 / D3】耳语 / 气声与瞬态掩码（特征线程独占；与有没有检索无关，T-116 P2-A3）。 */
    private val speechMasks = SpeechMasks(T)
    /** 本次变声起点（每分钟计数用）。 */
    @Volatile private var acousticStartNs = 0L
    private val prosodyCounters = ProsodyCounters()
    /** 【声学 C3】输出侧共振峰偏移（合成线程独占；约 0.2 MB，随引擎建好，变声中第一次拉滑杆时不再分配）。 */
    private val formantShifter = com.rvc.app.audio.FormantShifter(config.tier.blockSamples)
    /** T-133：上一块的共振峰偏移（特征线程独占）。 */
    private var lastFormantSt = 0f
    /** 【声学 A3】实际生效的拼接方式（合成线程写，报告读）。 */
    private val spliceState = SpliceState().also { it.configured = config.splice }
    @Volatile private var acoustic = com.rvc.app.audio.AcousticTuning.EngineSwitches()
    private val decimator = LiveDecimator()
    private val floatResampler = FloatResampler()
    private val speechGate = NativeSpeechGate(SR / 200, GATE_HOLD)
    /** T-140：停顿里只剩平稳底噪时也不推理。转换文件时不用：那里要的是原样，不是省电。 */
    private val roomGate = if (config.purpose == GeneratorPurpose.LIVE) RoomToneGate(config.tier.block, config.tier.ahead) else null
    /** T-142：手机发烫时先省哪样、什么时候还（合成线程独占）。转换文件不赶时间，也就不用省。 */
    private val thermal = if (config.purpose == GeneratorPurpose.LIVE) {
        ThermalGovernor(config.tier.blockMs, listOfNotNull(longHubert?.health, com.rvc.app.AiDenoiseHeatLever))
    } else null
    /** T-187：跟不上时一步一步让（合成线程独占）。 */
    private val relief = if (strain == null) null else OverloadRelief(config.tier.blockMs, reliefLog, ask = { giveWay(it) }) { step ->
        when (step) {
            Relief.LIGHT_DENOISE -> com.rvc.app.AiDenoiseHeatLever.applies() && !com.rvc.app.AudioMixBus.aiDenoiserRest.resting
            Relief.FCPE -> f0Lighter.isNotEmpty()
            Relief.POWER_SAVE -> config.tier != NativeEngineConfig.Tier.POWER_SAVE
            Relief.PAUSE -> true
        }
    }
    /** T-140：刚从底噪跳过里醒来，下一块开头要淡入（合成线程独占）。 */
    private var wakingFromRoom = false
    private val blockOrder = NativeBlockOrder()
    /** 审查 B07：合成线程独占，输出 / 尾巴 / 上一块写进复用缓冲（onOutput 同步拷走后才进入下一块）。 */
    private val sola = NativeSola(reuseBuffers = true)
    /** T-122：高级档、高音质档裁掉两头后的本块（合成线程独占，拼接时同步拷走）。 */
    private var cutBuf = FloatArray(0)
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
    /** T-134 ①：清辅音与呼吸的高频换成真声（实验，默认关；关着时不占内存、不花时间）。 */
    private val uvbBlend = UvbBlend(config.tier.blockSamples, config.tier.emittedStart * UPP)
    private val fadeIn = FloatArray(XF) { i -> (0.5 - 0.5 * cos(PI * (i + 0.5) / XF)).toFloat() }
    private var prevTail: FloatArray? = null
    /** 跨角色 30 ms 淡化与成品尾音（合成线程独占，T-116 P2-A4）。 */
    private val swapFade = SwapFade()
    /** 相位锁定的跨块承接（合成线程独占）。 */
    private val phaseCarry = PhaseCarry()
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

    /** T-130：三条阶段线程与 ORT 工作线程各待在哪些核上。 */
    private val inferenceThreads = InferenceThreads(AndroidCpuPin)

    private val featExec = Executors.newSingleThreadExecutor { r ->
        Thread({
            featNiceActual = boost()
            publishSchedule()
            val pinCores = featStageCores.firstOrNull()?.let { listOf(it) } ?: workerCpuIds
            inferenceThreads.pin(InferenceStage.FEATURE, pinCores)
            featAdpfSession = openInferenceAdpfForCurrentThread()
            r.run()
        }, "whale-feat")
    }
    /** 【性能 P6】音高（RMVPE / FCPE）线程：只在特征任务里被提交并在任务结束前汇合，任何时刻最多一个音高任务。 */
    private val f0Exec = Executors.newSingleThreadExecutor { r ->
        Thread({
            f0NiceActual = boost()
            val pinCores = f0StageCores.firstOrNull()?.let { listOf(it) } ?: workerCpuIds
            inferenceThreads.pin(InferenceStage.PITCH, pinCores)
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
            inferenceThreads.pin(InferenceStage.SYNTH, pinCores)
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
            workersInCluster = prefs.getBoolean(InferenceSchedulePolicy.KEY_WORKERS_IN_CLUSTER, false),
            thermalEase = prefs.getBoolean(InferenceSchedulePolicy.KEY_THERMAL_EASE, true),
            steadyTuning = prefs.getBoolean(InferenceSchedulePolicy.KEY_STEADY_TUNING, true),
            featureSlots = prefs.getBoolean(InferenceSchedulePolicy.KEY_FEATURE_SLOTS, true),
            neighbourMemo = prefs.getBoolean(InferenceSchedulePolicy.KEY_NEIGHBOUR_MEMO, true),
        )
    }

    /**
     * T-216：按开关备好固定槽、近邻缓存和边用边选。摆法只在实时变声里选：转换文件不赶时间，也没有播放环可看。
     * 报告只拿着这三个小东西，不拿着引擎。
     */
    private fun prepareSteady() {
        val slots = if (schedule.featureSlots) FeatureSlots(MAX_IN_FLIGHT, T) else null
        val memo = if (schedule.neighbourMemo) NeighbourMemo() else null
        val choices = InferenceSchedulePolicy.steadyChoices(schedule, f0StageCores, workersLoose, workersTight, everyCore)
        val picker = if (config.purpose != GeneratorPurpose.LIVE || ringProbe == null || choices.isEmpty()) null
        else SteadySchedule(StageLayout(parallelF0Active, schedule.workersInCluster), choices, config.tier.blockMs, steadyMemory)
        featureSlots = slots
        neighbourMemo = memo
        steady = picker
        telemetry?.updateSteadySummary {
            listOfNotNull(
                picker?.let { "摆法 ${it.describe()}" },
                slots?.let { "特征槽 ${it.describe()}" },
                memo?.let { "近邻缓存 ${it.describe()}" },
            ).joinToString(" · ")
        }
    }

    /** 合成线程上只算个摘要、查内存里的那份设置；写盘交给后台线程。 */
    private val steadyMemory = object : SteadySchedule.Memory {
        override fun recall(conditions: Long, heat: SteadySchedule.Heat): SteadySchedule.Verdict? {
            val setup = steadySetup() ?: return null
            return SteadyNotes.recall(steadyPrefs()?.getString(SteadyNotes.KEY, null), setup, heat)
        }

        override fun keep(conditions: Long, heat: SteadySchedule.Heat, verdict: SteadySchedule.Verdict) {
            val setup = steadySetup() ?: return
            Log.i(TAG, "线程摆法：${steady?.describe()}")
            Thread({
                synchronized(SteadyNotes) {
                    val prefs = steadyPrefs() ?: return@synchronized
                    prefs.edit().putString(SteadyNotes.KEY, SteadyNotes.remember(prefs.getString(SteadyNotes.KEY, null), setup, heat, verdict)).apply()
                }
            }, "whale-steady-save").apply { isDaemon = true }.start()
        }
    }

    private fun steadyPrefs() = appContext?.let { ctx -> runCatching { com.rvc.app.AppPrefs.main(ctx) }.getOrNull() }

    private fun steadySetup(): String? {
        val graph = steadyGraph ?: return null
        return SteadyNotes.setupOf(
            android.os.Build.MODEL, android.os.Build.FINGERPRINT, graph, baseModels, f0KindInUse, featStageCores, f0StageCores, synStageCores,
            workersLoose, workersTight, config.tier.name, effF, effS, serial, precisionInUse.name, backendInUse, synthReport.inUse, thermal?.easing,
        )
    }

    /** 合成线程：这一块是在什么条件下算的。哪一样变了，前后的用时都不能放在一起比。 */
    private fun steadyConditions(generator: GeneratorSession): Long =
        (generator.serial * 1024 + precisionInUse.ordinal * 64 + (if (backendInUse == "CPU") 0 else 32) +
            (thermal?.easing ?: 0) * 4 + (if (synthReport.inUse) 2 else 0)) * 2 + f0KindInUse

    /** 摆法换了：音高那一样特征线程下一块自己会看；工作线程的核要翻线程表，另开线程去改，总是改成最新要的那样。 */
    private fun moveWorkers(picker: SteadySchedule) {
        Thread({
            synchronized(workerMoves) {
                val tight = picker.now.tightWorkers
                if (running && tight != workersAreTight) {
                    inferenceThreads.moveWorkers(if (tight) workersTight else workersLoose, everyCore)
                    workersAreTight = tight
                }
            }
        }, "whale-repin").apply { isDaemon = true }.start()
    }

    /** T-142：系统报的热状态变了（任意线程，只记一个数）。 */
    internal fun onThermalStatus(status: Int) {
        thermal?.status = status
    }

    /** T-142：一个采样从引擎收到、到交去播放要多久（毫秒，平滑过）；还没出过声时为 0。 */
    @Volatile var voiceDelayMs = 0f
        private set

    /**
     * 合成线程：输出是连续的，所以每个采样晚的一样多，拿段头那个算：等录满一段 + 接缝和前瞻压着的那几帧 +
     * 就绪到推送 [lagMs] + 前面排着的。刚推进去的这一段还在播放环里，所以「录满一段 + 前面排着的」正好是环里现在有多少。
     */
    private fun noteVoiceDelay(lagMs: Long) {
        val queued = ringProbe?.outRingMs() ?: return
        val now = lagMs + queued + (XF_FR + config.tier.ahead) * UPP / 48f
        voiceDelayMs = if (voiceDelayMs == 0f) now else voiceDelayMs + (now - voiceDelayMs) * 0.1f
    }

    /** 合成线程：每播出一块看一眼要不要先省着；静音没算的块 [workMs] = 0。 */
    private fun watchHeat(doneNs: Long, workMs: Long) {
        thermal?.onBlock(doneNs / 1_000_000L, workMs)?.let { Log.i(TAG, "发热调度：$it") }
        val due = fastDueNs
        relief?.onBlock(workMs, dropped, waiting = due != 0L && doneNs < due)
    }

    /** 合成线程：让出一步。降噪只改标志，音高在后台线程换好、在块与块之间接上；换档和暂停交给外面，外面可能说现在不行。 */
    private fun giveWay(step: Relief): ReliefReply {
        // 换不换得成要试算过才知道，换成了再告诉外面。
        if (step == Relief.FCPE) {
            Log.w(TAG, "跟不上，试试更省力的音高算法")
            tryLighterPitch()
            return ReliefReply.TAKEN
        }
        val reply = strain?.take(step) ?: ReliefReply.TAKEN
        if (reply != ReliefReply.TAKEN) return reply
        Log.w(TAG, "跟不上，退让：${step.label}")
        when (step) {
            Relief.LIGHT_DENOISE -> com.rvc.app.AudioMixBus.abandonAiDenoiser()
            Relief.FCPE, Relief.POWER_SAVE, Relief.PAUSE -> Unit
        }
        return reply
    }

    /** 换引擎时带过去的：现在是哪个音色、什么参数。 */
    internal fun voiceNow(): Pair<File, LiveVoiceParams> =
        (activeGenerator?.role?.dir ?: config.roleDir) to (voiceBoard.activeParams ?: LiveVoiceParams.from(config))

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
            roomGate = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_ROOM_GATE, true),
            octaveEar = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_OCTAVE_EAR, true),
        )
    }

    /** 报告头的声学摘要：只捕获开关快照与 refiner，不捕获引擎本身。 */
    private fun publishAcoustic() {
        val switches = acoustic
        val refiner = f0Refiner
        val splice = spliceState
        val voices = voiceBoard
        val trackerStats = driverCounters
        val prosodyStats = prosodyCounters
        val hubertHealth = longHubert?.health
        val uvbStats = uvbBlend.stats
        val lift = vitality
        val nativeHandled = WhaleHotPath.handledCalls
        val nativeRejected = WhaleHotPath.rejectedCalls
        telemetry?.updateAcousticSummary {
            com.rvc.app.audio.AcousticTuning.engineSummary(
                switches, refiner.octaveFixes, refiner.gapsFilled, refiner.blipsRemoved, refiner.spikesSmoothed,
                spliceLabel = splice.label(),
                trackerLabel = "开（防破音 ${trackerStats.kneeFrames} 帧 · 清音降检索 ${trackerStats.softenedIndexFrames} 帧）",
                prosodyLabel = "开（耳语 / 气声 ${prosodyStats.whisperFrames} 帧 · 气泡音 ${refiner.fryFrames} 帧）",
                cubicResample = com.rvc.app.RvcResampler.cubicEnabled,
                range = voices.activeRange,
                formantSt = voices.activeParams?.formantShift ?: VoiceParamDefaults.FORMANT,
                formantExact = voices.activeParams?.formantExact == true,
                vitality = lift.describe(voices.activeVoice),
                hotPath = WhaleHotPath.describe(nativeHandled, nativeRejected),
                longContext = hubertHealth?.describe().orEmpty(),
                octaveLabel = "开（起疑 ${refiner.octavesAsked} 块 · 认定真跳 ${refiner.octavesKept} 处）",
                uvb = uvbStats.describe(UvbBlend.enabled),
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
                        trackerKneeFrames = trackerStats.kneeFrames,
                        trackerSoftenedFrames = trackerStats.softenedIndexFrames,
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
        telemetry?.updateCoreSummary(inferenceThreads::describe)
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
    /** ORT 工作线程允许跑在哪些核上；此刻实际在哪看 [InferenceThreads.describe]。 */
    fun ortFeatAffinitySnapshot(): String = inferenceThreads.allowance(InferenceStage.FEATURE)
    fun ortSynAffinitySnapshot(): String = inferenceThreads.allowance(InferenceStage.SYNTH)
    fun effFeatThreadsSnapshot(): Int = effF
    fun effSynThreadsSnapshot(): Int = effS
    fun serialModeSnapshot(): Boolean = serial
    fun f0BackendName(): String = pitchNow().label
    fun pitchNow(): F0Core = F0Core.of(f0KindInUse)
    /** 换一台引擎接着变声时，音高模型从现在这个接着用。 */
    fun pitchPlanNow(): F0Plan =
        (config.f0Plan ?: F0Choice.plan(F0Core.of(config.f0Kind), 0, emptySet())).carriedOn(F0Core.of(f0KindInUse), pitches.broken)
    fun tierBlockMsSnapshot(): Int = config.tier.blockMs

    private fun pct(a: List<Long>, p: Double): Long {
        if (a.isEmpty()) return 0
        val s = a.sorted()
        val idx = ((p * (s.size - 1)).toInt()).coerceIn(0, s.size - 1)
        return s[idx]
    }

    /** 声音由谁算；开了 NPU 的多带一句，首页才分得清「本来就用 CPU」和「NPU 没用上」。 */
    private fun backendNote() = "backend:$backendInUse" + if (config.backend == NativeEngineConfig.BackendPreference.QNN) ";npu:1" else ""

    /** 给 UI 状态行：blk 块长 / feat syn lag 中位 / fp95 sp95 lp95 / over 超预算块 / n 推理块 / drop 丢块 / gated 静音块。 */
    @Synchronized
    fun perf(): String {
        val blockMs = config.tier.blockMs
        if (wLag.isEmpty()) return "blk:$blockMs;n:0;gated:$gated;drop:$dropped;${backendNote()}"
        return "blk:$blockMs;feat:${pct(wFeat.toList(), .5)};syn:${pct(wSyn.toList(), .5)};lag:${pct(wLag.toList(), .5)};" +
            "fp95:${pct(wFeat.toList(), .95)};sp95:${pct(wSyn.toList(), .95)};lp95:${pct(wLag.toList(), .95)};" +
            "work:${pct(wWork.toList(), .5)};over:$nOver;n:$nBlocks;drop:$dropped;gated:$gated;${backendNote()}"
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

    /** 工作线程待在哪些核上不归这里管：安卓版 ORT 不执行绑核配置，见 [InferenceThreads]。 */
    private fun sessionOptions(threads: Int) = cpuSessionOptions(threads)

    /** 各阶段用哪些核；音高没有并行时跟着特征走。 */
    private fun stageCores(stage: InferenceStage): List<Int> = when (stage) {
        InferenceStage.FEATURE -> featStageCores
        InferenceStage.PITCH -> if (parallelF0Active) f0StageCores else featStageCores
        InferenceStage.SYNTH -> synStageCores
        InferenceStage.DECODER -> decoderCrew.cores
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
        decoderCrew = CpuTopology.decoderCrew(onlineCores, synStageCores, effS, exact = config.synThreads != 0)
        val totalThreads = effF + effS + if (parallelF0Active) effF else 0
        fun workers(sameCluster: Boolean) = InferenceStage.entries.associateWith { stage ->
            if (stage == InferenceStage.DECODER) decoderCrew.cores
            else CpuTopology.workerCores(
                onlineCores, stageCores(stage), stageThreads = if (stage == InferenceStage.SYNTH) effS else effF,
                totalThreads = totalThreads, sameCluster = sameCluster,
            )
        }
        workersLoose = workers(sameCluster = false)
        workersTight = workers(sameCluster = true)
        everyCore = onlineCores.map { it.id }
        workersAreTight = schedule.workersInCluster
        inferenceThreads.allowWorkers(if (schedule.workersInCluster) workersTight else workersLoose)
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
        thermal?.enabled = schedule.thermalEase
        acoustic = readAcoustic()
        // T-122：在建会话线程上加载并自检 C++ 热路径（全进程一次）；不成也不影响开启，逐样本计算照旧走 Kotlin。
        timeline.step("C++ 自检") { WhaleHotPath.prepare() }
        Log.i(TAG, "数值热路径：${WhaleHotPath.verdict()}")
        acousticStartNs = System.nanoTime()
        f0Refiner.prosodyGuard = acoustic.prosody
        // 【声学 D1】追踪器的角色中心：角色有效参考音高 → 同角色有效 C2 中心 → 180 Hz（T-107 A1，统一口径）。
        // T-116 P2-A1：参数、C2 映射与驱动在这里冻结成本角色的第一份快照，交给初始生成器会话。
        initialVoice = voiceBoard.start(
            com.rvc.app.audio.PitchRangeSession.keyOf(config.roleDir), LiveVoiceParams.from(config), config.roleRange,
            com.rvc.app.RoleReferenceStore.read(config.roleDir).usable(weightsOf(config.roleDir)), weightsOf(config.roleDir),
        )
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
        role = timeline.step("角色复核") { withTierGraph(StreamQdqRole.open(config.roleDir)) }
        val store = config.modelStore
        val hubertFile = store.resolveHubert(filesDir)
            ?: throw NativeEngineException(NativeModelStore.missingBaseModelMessage("HuBERT 特征模型（hubert.onnx）"))
        // 识别音高的模型有一个能用就能变声，按排好的顺序找。
        val f0File = pitches.order.firstNotNullOfOrNull { store.resolve(it, filesDir) } ?: throw NativeEngineException(noPitchModel())
        baseModels = (listOf(hubertFile) + F0Core.entries.map { store.resolve(it, filesDir) }).joinToString("/") { "${it?.name}:${it?.length()}" }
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
        val openings = ArrayList<EarlyOpen<*>>(2)
        try {
            env = timeline.step("推理环境") { OrtEnvironment.getEnvironment() }
            // T-130：HuBERT、音高、生成器三个会话互不依赖，同时开，总用时取决于最慢的一个而不是三个相加。
            // 只在两个基础模型都有现成 .ort 缓存时才同时开：从 .onnx 头一次优化很吃内存，还是一个一个来。
            val together = NativeOrtLoad.isCached(hubertFile) && NativeOrtLoad.isCached(f0File)
            val hubertOpening = earlySession(together, "特征模型", "whale-open-feat", { s: OrtSession -> s.closeOwned() }) {
                inferenceThreads.creating(InferenceStage.FEATURE) { NativeOrtLoad.create(env, hubertFile) { sessionOptions(effF) } }
            }.also { openings += it }
            // 音高会话：排在前面的文件缺失或加载失败时，换后面的并说一声。
            val f0Opening = earlySession(together, "音高模型", "whale-open-f0", { core: PitchCore -> core.close() }) { openF0() }
                .also { openings += it }
            // Load the generator first: its phone input dimension determines RVC v1/v2 feature selection.
            // 附图不经相位改写（它的相位接口由描述符声明）。
            val genForUse = if (config.phaseLock && candidate == null) PhaseLock.prepare(genFile, role.generatorSha256(genFile)) ?: genFile else genFile
            val genIdentity = candidate?.graphSha256 ?: PhaseLock.cacheIdentity(genFile, genForUse, role.generatorSha256(genFile))
            // T-110 P1-1：先占额度再建；停止后马上重开时，在这里等上一次引擎的会话真正关完。
            val baseOwner = timeline.step("生成器") {
                OwnedGenerator.reserve(generatorBudget, "base", START_QUOTA_WAIT_MS, closer = { s: OrtSession -> s.closeOwned() }) {
                    inferenceThreads.creating(InferenceStage.SYNTH) { NativeOrtLoad.create(env, genForUse, genIdentity) { sessionOptions(effS) } }
                }
            } ?: throw NativeEngineException(
                if (Thread.currentThread().isInterrupted) "启动已取消" else "上一次变声的模型还没释放完，请稍等几秒再开启；一直这样请重启应用",
            )
            startingBase = baseOwner
            val genOrt = baseOwner.session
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

            val hubertSession = hubertOpening.take()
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
                val headSession = inferenceThreads.creating(InferenceStage.FEATURE) { NativeOrtLoad.create(env, v1Head) { sessionOptions(effF) } }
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
            holdPitch(f0Opening.take())
            // 检索索引：失败只记警告并跳过（MicMask LiveRvc.kt:486-489 同款：无索引降级，不阻断变声）。
            index = role.indexBin?.let { file ->
                runCatching { timeline.step("检索索引") { FaissIvfIndex.load(file, netGEmb) } }.onFailure {
                    Log.w(TAG, "live 检索索引已跳过：${it.message}")
                    onStatus("检索索引已跳过（${it.message}），继续变声")
                }.getOrNull()
            }
            indexNote = index?.describe().orEmpty()
            val initialGenerator = GeneratorSession(
                role, baseOwner, index, netGEmb, genFrames, genOutputRate,
                voice = initialVoice ?: throw NativeEngineException("引擎没有角色声音快照"),
                serial = generatorSerial.incrementAndGet(), graph = genIdentity,
            )
            // 从这里起基础图归 activeGenerator 所有，启动后半段失败由 closeSessions 统一收尾。
            activeGenerator = initialGenerator
            startingBase = null
            // QNN EP 整图候选（仅 backend=QNN 时尝试；T-108 N2：有执行证据才启用、才标 NPU）。任何失败都留在 CPU，不抛错。
            if (config.backend == NativeEngineConfig.BackendPreference.QNN) {
                openCandidate(initialGenerator, genFile, routes.newTicket(), accept = { true }) { genForUse }
            }
            // T-116：末级 FP32 候选在开始出声之前准入，探针不和实时推理抢核；失败照常用基础图启动。
            if (tail19Requested) openTail19(initialGenerator, routes.newTicket(), accept = { true })
            else timeline.step("快速声码器") { openFast(initialGenerator, routes.newTicket(), accept = { true }) }
            val decoding = synthReport
            telemetry?.updateSynthSummary(decoding::describe)
            // 只交出调度器自己：报告会一直拿着它，不能把引擎也留在内存里。
            val heat = thermal
            telemetry?.updateThermalSummary { heat?.describe().orEmpty() }
            val giving = if (relief == null) null else reliefLog
            telemetry?.updateReliefSummary { giving?.describe().orEmpty() }
            telemetry?.updateRouteSummary {
                val placement = qnnPlacement
                buildString {
                    append("请求 ").append(config.backend.name).append(" · 生效 ").append(backendInUse)
                    append(" · SoC ").append(QnnPack.deviceSoc() ?: "未知").append(" · 精度 ").append(LivePrecisionPolicy.describe(config.precision, precisionInUse, tail19Note))
                    if (synthReport.inUse) append(" · 声码器 FAST_CONV_FP16")
                    append(" · 音高 ").append(pitchNote())
                    if (earMode != StreamEarMode.OFF) append(" · 流式耳朵（").append(earMode.label).append("）").append(ear?.let { "$earOrigin · ${it.describe()}" } ?: earWhy)
                    if (placement != null) append(" · 放置 ").append(placement.summary())
                    if (qnnOpenInfo.isNotBlank()) append(" · 建会话 ").append(qnnOpenInfo)
                    routes.summary()?.let { append(" · ").append(it) }
                    if (indexNote.isNotEmpty()) append(" · 检索 ").append(indexNote).append("，").append(VoiceIndexKernel.verdict())
                    append(" · 生成器会话 ${generatorBudget.active}/${generatorBudget.max}（峰值 ${generatorBudget.peak}，等额度 ${generatorBudget.waits} 次）")
                }
            }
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
            runCatching { timeline.step("首次推理") { warmFeat() } }.onFailure { Log.w(TAG, "引擎预热失败（继续启动，首块可能较慢）", it) }
            settlePitch()
            earMode = wantedEar()
            if (earMode != StreamEarMode.OFF) timeline.step("流式耳朵") { openEar() }
            val listener = strain.takeIf { tryOut }
            if (listener != null) runCatching { timeline.step("真模型试跑") { measureFit(listener, initialGenerator) } }
                .onFailure {
                    if (it is InterruptedException) Thread.currentThread().interrupt()
                    Log.w(TAG, "试跑没成（不影响开启）", it)
                }
            history.clear()
            floatResampler.reset()
            prevTail = null
            swapFade.reset()
            smoothedGain.reset()
            uvbBlend.silence()
            phaseCarry.reset()
            sola.reset()
            speechGate.reset()
            roomGate?.reset()
            prepareSteady()
            // T-110 P1-3：启动途中已经停机就不再拉起来，由下面的 catch 统一收尾。
            if (routes.isStopping) throw NativeEngineException("启动已取消")
            running = true
            timeline.ready()
            onStatus("原生引擎已启动（${config.tier}档 ${config.tier.blockMs}ms，后端 $backendInUse${if (precisionInUse == com.rvc.app.pthimport.Precision.LIVE_TAIL19) "·末级 FP32" else if (synthReport.inUse) "·快速声码器" else ""}，特征 ${effF}线/合成 ${effS}线${if (serial) "·串行" else "·并行"}）")
            Log.i(TAG, "native start role=${role.vid} tier=${config.tier} backend=$backendInUse emb=$netGEmb sr=${role.sr} out=$genOutputRate L=$genFrames index=${index != null}")
        } catch (t: Throwable) {
            routes.stop()
            hotSwapCoordinator?.shutdown()
            hotSwapCoordinator?.closeRetireExecutor()
            hotSwapCoordinator = null
            // 还在后台开着的会话等它开完再关，失败路径里不留半启动的引擎。
            openings.forEach { it.abandon() }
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
        params: LiveVoiceParams,
        range: com.rvc.app.audio.RoleRange? = null,
        onFallback: (String) -> Unit,
    ): Boolean {
        if (!running) return false
        val current = activeGenerator ?: return false
        val roleKey = com.rvc.app.audio.PitchRangeSession.keyOf(targetRoleDir)
        if (current.role.dir.absoluteFile == targetRoleDir.absoluteFile) {
            hotSwapCoordinator?.cancelPending()
            // 作废之后不会再有切换落地；若在那之前恰好已经切走，就不是「保持」，往下按普通热切换换回来。
            if (voiceBoard.returnToActive(roleKey, params, range)) {
                _hotSwapState.value = NativeHotSwapState.Applied(current.role.vid)
                // T-189：刚才准备换走时已经退掉了它的快速声码器，现在又留下来了，重新备好。
                current.route?.let { if (it.kind == CandidateKind.FAST && it.lastReason == null) probeCandidateLater(current) }
                onStatus("已保持当前角色 ${current.role.vid}，音频流保持运行")
                return true
            }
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
                voice = voiceBoard.request(roleKey, params, range, weightsOf(targetRoleDir)),
            ),
        )
    }

    /**
     * T-107 A1 / T-116 P2-A1：某个角色的标签、参考音高或声纹变了（不换生成器）。只更新它自己的快照：
     * 正在出声就从下一块起生效，还在加载就随它一起生效；别的角色与更旧的修订一律忽略。
     */
    fun updateRoleRange(range: com.rvc.app.audio.RoleRange): Boolean = running && voiceBoard.updateRange(range)

    private fun loadGeneratorSession(request: NativeHotSwapRequest, generation: Long): GeneratorSession {
        val old = activeGenerator ?: throw NativeEngineException("热切换时原生引擎没有活动生成器")
        val voice = request.voice ?: throw NativeEngineException("热切换请求没有带角色声音快照")
        ensureHotSwapCurrent(generation)
        // T-108 N2：切角色先退 A 的候选（等 run 真实退出、归还额度），加载期间最多 A-QDQ + B-QDQ 两张；
        // B 的候选在切换生效、A 退役后再按余量后台探测。
        retireCandidateForSwap(old)
        val targetRole = withTierGraph(StreamQdqRole.open(request.roleDir))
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
        var targetOwner: OwnedGenerator<OrtSession>? = null
        try {
            val targetForUse = if (config.phaseLock) PhaseLock.prepare(targetFile, targetRole.generatorSha256(targetFile)) ?: targetFile else targetFile
            val targetIdentity = PhaseLock.cacheIdentity(targetFile, targetForUse, targetRole.generatorSha256(targetFile))
            // T-110 P1-1：先占额度再建。没有额度就在加载线程等旧会话真正关完（A 照常出声）；等待中被更新的请求取代或停机立即放弃。
            val owner = OwnedGenerator.reserve(
                generatorBudget, "hot-swap", HOT_SWAP_QUOTA_WAIT_MS,
                wanted = { running && hotSwapCoordinator?.isCurrent(generation) == true },
                closer = { s: OrtSession -> s.closeOwned() },
            ) {
                inferenceThreads.creating(InferenceStage.SYNTH) { NativeOrtLoad.create(env, targetForUse, targetIdentity) { sessionOptions(effS) } }
            } ?: run {
                ensureHotSwapCurrent(generation)
                throw NativeEngineException("旧角色的模型还没释放完，暂时换不了角色，请稍后再试")
            }
            targetOwner = owner
            val targetOrtSession = owner.session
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
            return GeneratorSession(
                targetRole, owner, targetIndex, targetEmb,
                frames = targetFrames, outputSampleRate = targetOutputRate,
                voice = voice, serial = generatorSerial.incrementAndGet(), graph = targetIdentity,
            )
        } catch (t: Throwable) {
            runCatching { targetOwner?.close() }
            throw t
        }
    }

    /** T-133：这个音色还没有当前档位要用的生成器图，就先补出来；从总线页开始变声时已经补过，这里什么也不做。 */
    private fun withTierGraph(role: StreamQdqRole): StreamQdqRole =
        appContext?.let { com.rvc.app.pthimport.TierGraph.ensure(it, role, config.tier) } ?: role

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
        // T-116 P2-A1：移调 / 检索 / 保护 / 包络、C2 音域与 D1 驱动都在新会话自带的快照里，换这一个指针就同时生效。
        activeGenerator = candidate
        voiceBoard.activate(candidate.voice)
        role = candidate.role
        index = candidate.index
        indexNote = candidate.index?.describe().orEmpty()
        netGEmb = candidate.embeddingDim
        baseInUse()
        swapFade.arm()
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
        val tierName = com.rvc.app.EngineStartFailure.tierName(config.tier)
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

    /** 新线程的优先级不会跟着调用线程走，而 ORT 工作线程继承的正是建会话那条线程的优先级，所以先照抄过去。 */
    private fun <S : Any> earlySession(early: Boolean, label: String, threadName: String, discard: (S) -> Unit, open: () -> S): EarlyOpen<S> {
        val nice = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
        return EarlyOpen(early, threadName, discard = discard) {
            if (nice != null) runCatching { Process.setThreadPriority(nice) }
            timeline.step(label, open)
        }
    }

    /** 诊断报告用：点名要的是哪个、真正在用哪个、算一窗多久。 */
    private fun pitchNote(): String = buildString {
        append(config.f0Plan?.requested?.label ?: "自动").append(" → ").append(f0BackendName())
        val spectrum = pitchCore?.spectrum() ?: spectrumNote
        if (spectrum != null) append("，频谱 ").append(spectrum)
        if (f0CostUs > 0f) append("，一窗约 ").append((f0CostUs / 1_000f).toInt()).append(" ms")
        if (pitches.broken.isNotEmpty()) append("，用不了：").append(pitches.broken.joinToString("、") { it.label })
    }

    private fun noPitchModel(): String = NativeModelStore.missingBaseModelMessage(F0Core.of(config.f0Kind).let { "${it.label} 音高模型（${it.kind.targetName}）" })

    /** 第一个开得起来的音高模型。换了别的就说一声；一个都没有就说清原因。 */
    private fun openF0(among: List<F0Core> = pitches.order): PitchCore {
        val opened = pitches.open(
            among,
            find = { config.modelStore.resolve(it, filesDir) },
            none = { why -> NativeEngineException(if (why == null) noPitchModel() else "音高模型都用不了（${pitches.broken.joinToString("、") { it.label }}）：${why.message}", why) },
        ) { core, model ->
            val session = inferenceThreads.creating(InferenceStage.PITCH) { NativeOrtLoad.create(env, model) { sessionOptions(effF) } }
            try {
                PitchCore(core, env, session)
            } catch (t: Throwable) {
                runCatching { session.closeOwned() }
                throw t
            }
        }
        opened.skipped?.let { onStatus(F0Choice.switched(opened.value.core, "${it.label} 打不开")) }
        return opened.value
    }

    /** 启动时接上，或在特征线程上（两块之间）换上。换下来的那个由调用方关。 */
    private fun holdPitch(next: PitchCore) {
        pitchCore = next
        f0KindInUse = next.core.id
        f0CostUs = 0f
    }

    /** 打开了却算不出来的，趁还没开始就换下一个；都算不出来就不开始。跑一窗弱噪声就知道。 */
    private fun settlePitch() {
        while (true) {
            val core = pitchCore ?: throw NativeEngineException("音高会话未建立")
            if (core.core !in pitches.broken) break
            pitchCore = null
            core.close()
            val next = openF0()
            holdPitch(next)
            onStatus(F0Choice.switched(next.core, "${core.core.label} 算不出来"))
            runCatching { runF0(faintNoise()) }
        }
        findLighter()
    }

    private fun faintNoise() = java.util.Random(7).let { r -> FloatArray(HUBERT_IN) { (r.nextFloat() - 0.5f) * 0.01f } }

    /** 要翻文件，不在实时线程上调。 */
    private fun findLighter() {
        f0Lighter = pitches.lighter(F0Core.of(f0KindInUse)) { config.modelStore.resolve(it, filesDir)?.length() }
    }

    /**
     * 转换文件不赶时间，也不能留一段空白：就地换下一个，这一窗由调用方重算。一个都不剩就先告诉外面，再让这一块失败，
     * 外面收到静音之前就知道这次不能当成果。这时特征线程在等音高，没有别人在用 [pitchCore]。
     */
    private fun replacePitchHere(core: PitchCore, why: Throwable) {
        pitches.broke(core.core, why)
        Log.e(TAG, "offline 音高模型 ${core.core.label} 算不出来，换下一个", why)
        val next = try {
            openF0()
        } catch (t: Throwable) {
            pitchLeaving = core
            onPitchLost?.invoke(t)
            throw t
        }
        holdPitch(next)
        f0Refiner.invalidate()
        core.close()
        onStatus(F0Choice.switched(next.core, "${core.core.label} 算不出来"))
    }

    /** 音高算不出来：这一块由外面补静音，不在这里等；另开线程换下一个能用的，一个都没有就停下来说明原因。 */
    private fun pitchBroke(core: PitchCore, why: Throwable) {
        pitches.broke(core.core, why)
        if (!running || pitchLeaving === core) return
        pitchLeaving = core
        Log.e(TAG, "live 音高模型 ${core.core.label} 算不出来，换下一个", why)
        onPitchThread {
            if (pitchCore !== core) return@onPitchThread
            val next = try {
                openF0()
            } catch (t: Throwable) {
                if (running) onPitchLost?.invoke(t)
                return@onPitchThread
            }
            if (adoptPitch(next)) {
                onStatus(F0Choice.switched(next.core, "${core.core.label} 算不出来"))
            } else if (running) {
                // 没换上：放开这一个，下一块再失败时重新换，不会一直没有声音。
                pitchLeaving = null
            }
        }
    }

    /** T-187：跟不上时换个省力的音高算法。先在旁边试算两遍，真的快出两成才换；都不快就照旧，报告里写「没做成」。 */
    private fun tryLighterPitch() = onPitchThread {
        val trying = f0Lighter
        f0Lighter = emptyList()
        for (kind in trying) {
            val now = f0CostUs
            if (!running) break
            val next = runCatching { openF0(listOf(kind)) }.getOrNull() ?: continue
            val noise = faintNoise()
            val cost = runCatching {
                next.run(noise, 0, confidence = true, fcpeThreshold = acoustic.fcpeThreshold)
                (0 until 2).minOf { val from = System.nanoTime(); next.run(noise, 0, confidence = true, fcpeThreshold = acoustic.fcpeThreshold); (System.nanoTime() - from) / 1_000f }
            }.getOrElse { pitches.broke(kind, it); Float.MAX_VALUE }
            Log.i(TAG, "live 音高试算：${next.core.label} ${cost.toLong()} us，现在的 ${F0Core.of(f0KindInUse).label} ${now.toLong()} us")
            if (!PitchLadder.worthIt(cost, now)) {
                next.close()
                continue
            }
            if (!adoptPitch(next)) break
            strain?.take(Relief.FCPE)
            return@onPitchThread
        }
        reliefLog.undone(Relief.FCPE)
    }

    /** 换音高模型的事一件一件来，都不在实时线程上。 */
    private fun onPitchThread(work: () -> Unit) {
        Thread({
            synchronized(f0Moves) {
                if (running) runCatching(work).onFailure { Log.e(TAG, "live 换音高模型失败（保留 ${f0BackendName()}）", it) }
            }
        }, "whale-f0swap").apply { isDaemon = true; start() }
    }

    /**
     * 在特征线程上、两块之间整套换过去（不停流、不重载 HuBERT 和合成器），等它换完。换成了返回 true；没换成就关掉新的那个。
     * 等太久还没轮到的收回来，不留着让它过后自己换上、却没人知道。
     * 旧的谱缓存跟着旧模型一起没了；音高承接在这里清，追踪器和活力看 [F0Track.epoch] 自己清。
     */
    private fun adoptPitch(next: PitchCore): Boolean {
        pendingF0Sessions.add(next)
        try {
            featExec.submit(Runnable {
                synchronized(f0SwapLock) {
                    // 收回去了，或者停机时已经关掉了。
                    if (!pendingF0Sessions.remove(next)) return@Runnable
                    if (!running) {
                        next.close()
                        return@Runnable
                    }
                    val old = pitchCore
                    holdPitch(next)
                    f0Refiner.invalidate()
                    old?.close()
                }
            }).get(SWAP_LIMIT_S, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            Log.w(TAG, "live 换音高模型等不到结果", t)
        }
        val swapped = synchronized(f0SwapLock) {
            if (pendingF0Sessions.remove(next)) next.close()
            pitchCore === next
        }
        if (swapped) {
            Log.i(TAG, "live 音高算法热切换 → ${next.core.label}")
            findLighter()
        }
        return swapped
    }

    /** 特征线程调用：同一 HuBERT 会话复用同一个特征包装；会话换了（热切换 / 重启）才新建。 */
    private fun hubertFeatureFor(session: OrtSession): HubertFeature {
        hubertFeatureCache?.let { (cached, feature) -> if (cached === session) return feature }
        return HubertFeature(env, session, effF).also { hubertFeatureCache = session to it }
    }

    /** T-227：只给实时变声用；文件变声要的是稳，不拿它试。 */
    private fun wantedEar(): StreamEarMode =
        if (config.purpose != GeneratorPurpose.LIVE) StreamEarMode.OFF
        else StreamEarMode.of(appContext?.let { com.rvc.app.AppPrefs.main(it).getString(StreamEarMode.KEY, null) })

    /** 开始出声之前打开、试算好。原来的 HuBERT 照样开着：哪一步没成都由它接手，所以这里不抛错。 */
    private fun openEar() {
        val context = appContext ?: return
        val model = config.modelStore.resolveStreamEar(filesDir)
        earWhy = "没用上：" + when {
            StreamListener.unfit(config.tier, hubertEmb) != null -> StreamListener.unfit(config.tier, hubertEmb)
            model == null -> "手机里没有 ${NativeBaseModels.Kind.STREAM_EAR.targetName}"
            freeMemoryBytes(context) < StreamListener.memoryNeeded(model.length()) -> "手机剩的内存不够"
            else -> try {
                val opened = inferenceThreads.creating(InferenceStage.FEATURE) { StreamListener.open(model, effF, beside = earMode == StreamEarMode.SHADOW) }
                val slow = opened.tooSlow
                if (slow == null) {
                    earOrigin = StreamListener.origin(NativeBaseModels.isGenuine(model, NativeBaseModels.Kind.STREAM_EAR), model.length())
                    ear = opened
                    return
                }
                opened.close()
                slow
            } catch (t: Throwable) {
                Log.w(TAG, "流式耳朵没开成，用原来的 HuBERT", t)
                t.message ?: t.javaClass.simpleName
            }
        }
        onStatus("流式新耳朵$earWhy，这次用原来的")
    }

    /** 特征模型预热：弱噪声跑 hubert + rmvpe（不输出）一次，逼出 ORT 内核初始化与 .ort 缓存生成。 */
    private fun warmFeat() {
        warmHubert()
        runF0(faintNoise())
    }

    private fun warmHubert() {
        val hub = HubertFeature(env, hubert ?: throw NativeEngineException("HuBERT 会话未就绪，无法预热"), effF)
        val a16 = decimator.process(FloatArray(WIN48) { 0f }, 0)
        if (longHubert?.accepted { hub.runHubert(it, null, 0f, hubertEmb) } != true) hub.runHubert(a16, null, 0f, hubertEmb)
    }

    /** T-227：变声时特征线程真正要算的那些。试用时流式耳朵顶替 HuBERT，只对照时两个都算。 */
    private fun rehearseFeat() {
        val listening = ear
        if (listening == null || earMode != StreamEarMode.LIVE) warmHubert()
        listening?.rehearse()
        runF0(faintNoise())
    }

    /**
     * T-187：第一次用这一档时拿真模型试跑，量出算一段要多久，告诉外面这部手机跟不跟得上。
     * 在真正干活的两条线程上跑：绑的核、给的线程数和变声时一样。第一遍要初始化内核，不算；后两遍取快的。
     * 结果存着，换手机、换档、换音高算法或音色规格才重新量。
     */
    private fun measureFit(listener: StrainListener, generator: GeneratorSession) {
        val prefs = appContext?.let { com.rvc.app.AppPrefs.main(it) }
        val key = "realtime_fit_${config.tier.name}"
        val setup = "${android.os.Build.MODEL}/$f0KindInUse/$netGEmb/${generator.outputSampleRate}/${generator.frames}/$effF+$effS${if (serial) "s" else ""}${if (synthReport.inUse) "/fast" else ""}${if (ear != null) "/ear-${earMode.key}-$earOrigin" else ""}"
        val before = DeviceTierAutoTuner.recallFit(prefs?.getString(key, null), setup)
        val work = before ?: run {
            var feat = Long.MAX_VALUE
            var synth = Long.MAX_VALUE
            for (round in 0..FIT_ROUNDS) {
                val f = featExec.submit(java.util.concurrent.Callable { inferenceThreads.keep(InferenceStage.FEATURE); timed(::rehearseFeat) }).get(FIT_LIMIT_S, TimeUnit.SECONDS)
                val s = synExec.submit(java.util.concurrent.Callable {
                    inferenceThreads.keep(InferenceStage.SYNTH)
                    timed {
                        val expected = generator.frames.toLong() * GeneratorOutputRate.samplesPerFrame(generator.outputSampleRate)
                        if (!probeFast(generator)) {
                            com.rvc.app.pthimport.ModelCheck.probeVoiced(env, generator.ort, netGEmb, expected).problem?.let { throw NativeEngineException(it) }
                        }
                    }
                }).get(FIT_LIMIT_S, TimeUnit.SECONDS)
                if (round > 0) {
                    feat = minOf(feat, f)
                    synth = minOf(synth, s)
                }
            }
            (if (serial) feat + synth else maxOf(feat, synth)).coerceAtLeast(1L)
                .also { prefs?.edit()?.putString(key, DeviceTierAutoTuner.rememberFit(setup, it))?.apply() }
        }
        val fit = DeviceTierAutoTuner.fit(work, config.tier.blockMs)
        val note = "真模型试跑 $work ms / 一段 ${config.tier.blockMs} ms（$fit${if (before != null) "，以前量的" else ""}）"
        Log.i(TAG, note)
        reliefLog.fit = note
        if (fit == DeviceTierAutoTuner.Fit.OVER) relief?.expectTrouble()
        listener.measured(work, config.tier.blockMs)
    }

    /** 快速声码器用上了就拿它试跑；没用上返回 false，由调用方试原来的模型。 */
    private fun probeFast(generator: GeneratorSession): Boolean {
        val lease = generator.route?.lease ?: return false
        val voice = lease.acquire() ?: return false
        try {
            if (voice !is FastVoice) return false
            voice.probe(env, netGEmb).problem?.let { throw NativeEngineException(it) }
            return true
        } finally {
            lease.release()
        }
    }

    private inline fun timed(run: () -> Unit): Long {
        val from = System.nanoTime()
        run()
        return (System.nanoTime() - from) / 1_000_000L
    }

    /** T-189：接下来的一段和前面的接不上了（录音缺了一截、换了麦克风）。和 [submitHop] 同一条线程调。 */
    fun captureBroken() = clock.broken()

    /** T-220：见 [onHeard]。 */
    fun interface HeardListener {
        fun from(at: Long)
    }

    /** 下一次 [submitHop] 的那一段录到哪里为止。只由调 [submitHop] 的那条线程用。 */
    private var nextHeardTo = com.rvc.app.ownvoice.HeardAt.NONE

    /** T-220：紧挨着 [submitHop] 之前说一声，它的最后一个样本之后是录音位置 [at]。不关心的不用叫。 */
    fun heardTo(at: Long) {
        nextHeardTo = at
    }

    /**
     * T-220：这一段录到 [heardTo] 为止时，出来的那一段是从哪一刻开始的：窗口末尾留着接缝和前瞻，再往前一整段；
     * 接缝挪动了 [shift] 个样本就跟着挪。
     */
    private fun tellHeard(heardTo: Long, shift: Int) {
        onHeard?.from(com.rvc.app.ownvoice.HeardAt.shift(heardTo, shift - (XF_FR + config.tier.ahead + config.tier.block) * UPP))
    }

    /**
     * 每 hop 调一次（由 AppAudioPreview 的推理线程调，见 §3.2）。
     * @param pcm48 一 hop 的 float PCM @48k（长度 == tier.blockSamples；不足时调用方先补齐，不得传短块）。
     * @param tAvail 该 hop 凑齐的时刻（elapsedRealtimeNanos，用于 lag 统计）。
     */
    fun submitHop(pcm48: FloatArray, tAvail: Long) {
        val heardTo = nextHeardTo
        nextHeardTo = com.rvc.app.ownvoice.HeardAt.NONE
        if (!running) return
        require(pcm48.size == config.tier.blockSamples) { "submitHop 须整 hop 传入：${pcm48.size} != ${config.tier.blockSamples}" }
        // T-189：收不收得下都先记上，丢掉的那一段才会在时钟上留出空位。
        clock.tick(tAvail)
        val hop = clock.hop
        val stream = clock.stream
        val block = blockOrder.tryAcquire(pcm48.size, MAX_IN_FLIGHT)
        if (block == null) {
            dropped++
            return
        }
        history.append(pcm48)
        // 【性能 P3】整窗快照写进特征线程独占的缓冲环，不再每块新建约 196 KB。
        val win48 = history.snapshotInto(windowPool.next())
        val long48 = longHubert?.append(pcm48)
        val id = ++blkSeq
        val adv = pcm48.size
        val tSubmitMono = System.nanoTime()
        val clockSkewMs = ((tAvail - tSubmitMono) / 1_000_000L)
            .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
        try {
            featExec.execute {
                var synEnqueued = false
                var generatorLease: GeneratorLease? = null
                var slot: FeatureSlot? = null
            try {
                inferenceThreads.keep(InferenceStage.FEATURE)
                val serialBlock = serial
                val t0 = System.nanoTime()
                // 门限用原声判断（RNNoise 降噪已在采集侧过滤底噪毛刺，此处保持用户 gateDb 不误切轻声人声）。
                // 审查 B07：闭包内只用长度 adv，不再引用调用方的 hop 数组（submitHop 返回后调用方即可复写它）。
                val decision = speechGate.inspect(win48, adv, config.gateDb)
                val zeroTail = decision == NativeSpeechGate.Decision.TAIL && hasZeroTail(win48, adv, XF + config.tier.ahead * UPP)
                // T-140：每块都听，才跟得上房间底噪的变化。
                val roomOnly = acoustic.roomGate && roomGate?.hear(win48, adv) == true
                if (decision == NativeSpeechGate.Decision.QUIET || zeroTail) {
                    gated++
                    // 【声学 A2】静音块不进 F0：下一块不再承接旧窗口的 F0。
                    f0Refiner.invalidate()
                    if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "native 块#$id 静音（${"%.0f".format(speechGate.peakDb)}dB < ${config.gateDb}）跳过推理 gate=$decision zeroTail=$zeroTail")
                    ear?.skipped(EarReset.QUIET)
                    emitSilence(block, tAvail, t0, id, tSubmitMono, clockSkewMs, AudioTimelineTelemetry.GATE_QUIET, heardTo)
                    return@execute
                }
                if (roomOnly) {
                    gated++
                    gatedRoom++
                    f0Refiner.invalidate()
                    ear?.skipped(EarReset.ROOM)
                    emitSilence(block, tAvail, t0, id, tSubmitMono, clockSkewMs, AudioTimelineTelemetry.GATE_ROOM, heardTo)
                    return@execute
                }
                val tH = System.nanoTime()
                val a16 = decimator.process(win48, adv)
                val hubertIn = long48?.let { longHubert?.input(it, adv) } ?: a16
                val tR = System.nanoTime()
                val hub = hubertFeatureFor(hubert ?: throw NativeEngineException("HuBERT 会话已关闭（停止 / 热切换中）"))
                // Read the published generator and acquire its session lease as one operation.
                // If synExec published a replacement and began retiring the captured generator
                // between those events, the lease helper rereads the publication and retries.
                val (generatorAtFeature, lease) = acquireActiveGeneratorLease()
                    ?: throw NativeEngineException("热切换/停止期间没有可租用的活动生成器")
                generatorLease = lease
                // T-116 P2-A1：每块只在租到生成器之后读一次它自带的快照，整块（特征 + 合成 + 包络）用同一组
                // 参数、C2 音域与 D1 驱动——旧角色的块读不到新角色的，新角色首块用自己的新驱动（历史为空）。
                val voice = generatorAtFeature.voice.value
                val params = voice.params
                val driver = voice.driver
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
                // T-133：本块的共振峰偏移 = 音色自己的滑杆 + 开发者开关 C3 按移调自动给的量。刚回到 0 的那一块还要再过一次，把旧帧收完。
                val formantSt = params.formant(acoustic.formantShift)
                val formantShift = formantSt != 0f || lastFormantSt != 0f
                lastFormantSt = formantSt
                // T-217：活力开着，或者刚关掉还有差值没撤完。
                val lively = voice.vitality != null || vitality.settling
                if (frameWeighting || driver != null || prosody || transientGuard || formantShift || lively) FrameWeights.frameEnergies(win48, T, UPP, frameEnergy)
                if (frameWeighting || prosody || transientGuard || formantShift || lively) FrameWeights.lowEnergyMask(frameEnergy, T, frameEnergySort, frameLowEnergy)
                if (frameWeighting) FrameWeights.indexFactors(frameLowEnergy, T, frameIndexFactor)
                val f0Advance = if (adv % 3 == 0) adv / 3 else 0
                val needPeaks = acoustic.tracker || formantShift || lively
                var tE = 0L
                // T-216：这一块从头到尾用同一种摆法，算完连同用时一起交给挑摆法的看。
                val layout = steady?.now
                val pitchApart = layout?.parallelF0 ?: parallelF0Active
                val lent = featureSlots?.lend(id, hubertEmb)
                slot = lent
                // 【性能 P6】并行音高：音高在 whale-f0 线程上与 HuBERT 同时算，在 protect 前汇合；
                // 关闭或无同簇闲置核时按旧顺序串行（先 HuBERT 后音高）。汇合在本特征任务结束前完成。
                val (hubOut, f0Result) = ParallelFeature.run(
                    executor = if (pitchApart) f0Exec else null,
                    secondary = java.util.concurrent.Callable {
                        if (pitchApart) inferenceThreads.keep(InferenceStage.PITCH)
                        val f0Start = System.nanoTime()
                        val out = runF0(a16, f0Advance, confidence = needPeaks)
                        val f0End = System.nanoTime()
                        f0CostUs = ((f0End - f0Start) / 1_000f).let { if (f0CostUs == 0f) it else f0CostUs + (it - f0CostUs) * 0.1f }
                        if (pitchApart) reportInferenceAdpf(f0AdpfSession, f0Start, f0End)
                        out to (f0End - f0Start)
                    },
                    primary = {
                        // T-227：流式耳朵先听。试用时它给得出就用它的，给不出这一块还是原来的算；只对照时出声的一直是原来的。
                        val listening = ear
                        val fresh = listening?.hear(a16, hop, stream, generatorAtFeature)
                        hub.runHubert(
                            hubertIn,
                            generatorAtFeature.index,
                            params.indexRate,
                            dimension = hubertEmb,
                            keepRaw = keepRaw,
                            frameIndexFactors = if (frameWeighting) frameIndexFactor else null,
                            slot = lent,
                            memo = neighbourMemo,
                            end = (hop + 1) * config.tier.block,
                            given = if (earMode == StreamEarMode.LIVE) fresh else null,
                            ear = listening,
                        ).also { tE = System.nanoTime() }
                    },
                )
                val phone = hubOut.phone
                val indexUs = hubOut.indexUs
                val f0All = f0Result.first
                val tAfterF0 = tE + f0Result.second
                // phone 第 i 帧与 f0[i]（= f0All[i+1]）对应；清音帧按 protect 混回未检索的原特征（与文件变声同口径）。
                val f0 = f0Scratch
                val core = pitchCore ?: throw NativeEngineException("音高会话未建立")
                pitchTrack.fill(f0All, core.peak, if (needPeaks) core.peaks else 0, core.threshold, core.core.id)
                System.arraycopy(pitchTrack.hz, 0, f0, 0, T)
                // 【声学 A2】F0 后处理 + 跨块连续（上一块已播出的帧原样承接）；protect、f0ToPitch 与相位累进都用这份结果。
                if (acoustic.f0Refine) f0Refiner.refine(f0, id, config.tier.block, config.tier.emittedStart, if (acoustic.octaveEar) a16 else null)
                // 【声学 C2】对数域音域软映射：角色模型锁舒适区（用本块快照里的配置，原地处理、零分配）。
                // 【声学 D1】按帧动态磨合（默认关）：峰值置信度 + 帧能量驱动追踪器（用 C2 映射前的音高估计说话人音域）。
                if (driver != null) {
                    driver.step(
                        id, config.tier.block, config.tier.emittedStart, config.tier.block,
                        f0, pitchTrack.peak, frameEnergy, params.pitchShift, params.indexRate, params.protect, params.rmsMix,
                        pitchTrack.epoch,
                    )
                }
                // T-116 P2-A3：耳语 / 瞬态掩码不看有没有检索；保护权重（有原特征时）、C3 清浊判定和活力都用这一份。
                // 掩码只看有没有音高、不看多高，所以放在映射之前。
                if (hubOut.raw != null || formantShift || lively) {
                    speechMasks.update(prosody, transientGuard, f0, frameLowEnergy, frameEnergy, win48, UPP, prosodyCounters)
                }
                val rangeConfig = if (acoustic.rangeMap) voice.range else null
                if (zoneTaken !== voice) zoneTaken = voice
                if (lively) {
                    // T-217：只有靠得住的浊音才放大起伏；放大、收拢和接缝都在 VitalityShaper 里，C2 的系数不会再乘一遍。
                    FormantVoicing.targets(
                        f0Refined = f0, f0Raw = pitchTrack.hz, lowEnergy = frameLowEnergy,
                        whisper = if (prosody) speechMasks.whisper else null,
                        transient = if (transientGuard) speechMasks.transient else null,
                        confidence = pitchTrack.peak, threshold = pitchTrack.threshold,
                        start = 0, count = T, out = vitality.trust,
                    )
                    vitality.shape(
                        f0, id, config.tier.block, config.tier.emittedStart, params.pitchShift,
                        voice.vitality, rangeConfig, driver, owner = generatorAtFeature.voice, epoch = pitchTrack.epoch,
                    )
                } else {
                    if (rangeConfig != null) {
                        com.rvc.app.audio.PitchRangeSession.addKnee(com.rvc.app.audio.PitchRangeMapper.apply(f0, T, rangeConfig, params.pitchShift))
                    }
                    // 角色模型已由 C2 锁舒适区时不再叠加追踪器的防破音软拐点。
                    if (driver != null && rangeConfig == null) driver.applyPitch(f0)
                }
                hubOut.raw?.let { raw ->
                    if (driver != null || frameWeighting || prosody || transientGuard) {
                        when {
                            driver != null -> driver.weights(f0, if (frameWeighting) frameLowEnergy else null, params.protect >= 0.5f, frameProtectWeight)
                            frameWeighting -> FrameWeights.protectWeights(f0, frameLowEnergy, T, params.protect, frameProtectWeight)
                            else -> FrameWeights.flatWeights(f0, T, params.protect, frameProtectWeight)
                        }
                        // 【声学 D2】耳语 / 气声段：保护拉满、检索为 0。
                        if (prosody) FrameWeights.applyWhisper(speechMasks.whisper, T, frameProtectWeight)
                        // 【声学 D3】爆破音 / 清辅音瞬态：命中后 30ms 保护拉满、检索为 0。
                        if (transientGuard) FrameWeights.applyTransient(speechMasks.transient, T, frameProtectWeight)
                        NativeProtect.applyWeights(phone, raw, hubertEmb, T, frameProtectWeight)
                    } else {
                        NativeProtect.applyFlat(phone, raw, hubertEmb, T, f0, params.protect)
                    }
                }
                // T-107 A3：C3 的逐帧清浊目标（与相位累进同一口径的播出帧 + XF_FR 帧前瞻），随块进在途槽。
                val voicing = if (formantShift) voicingPool.next().also { slot ->
                    FormantVoicing.targets(
                        f0Refined = f0, f0Raw = pitchTrack.hz, lowEnergy = frameLowEnergy,
                        whisper = if (prosody) speechMasks.whisper else null,
                        transient = if (transientGuard) speechMasks.transient else null,
                        confidence = pitchTrack.peak, threshold = pitchTrack.threshold,
                        start = config.tier.emittedStart, count = slot.size, out = slot,
                    )
                } else null
                val pitch = lent?.pitch ?: LongArray(T)
                val pitchf = lent?.pitchf ?: FloatArray(T)
                Rmvpe.f0ToPitch(f0, params.pitchShift, pitch, pitchf)
                // 输入包络取自本 hop 的快照（win48 末尾 adv 个采样）；直通时不计算。
                // 【声学 A4】输入包络取与本块输出同一时间段的窗口帧；开关关闭时保留旧取法作对照。
                // 【声学 D1】开启时用追踪器的本块动态 rmsMix（用户为 1 直通时它也保持 1）。
                val rmsMixEff = driver?.blockRmsMix ?: params.rmsMix
                // T-107 A2：平滑增益实验（默认关，且只在 A4 对齐时）——增益只由这一处决定：用户 r0 为准，
                // D1 只按帧、单向、有限地往直通方向拉（不再整块平均再叠一层 AGC）。
                val rateFrames = if (acoustic.envelopeSmooth && acoustic.rmsAlign && !RmsEnvelopeMix.isBypass(params.rmsMix)) {
                    ratePool.next().also { rates ->
                        val emittedStart = config.tier.emittedStart
                        for (f in rates.indices) {
                            val rD1 = driver?.rmsMixAt(emittedStart + f) ?: params.rmsMix
                            rates[f] = EnvelopeRate.effective(params.rmsMix, rD1, aligned = true)
                        }
                    }
                } else null
                val inputEnvelope = if (rateFrames == null && RmsEnvelopeMix.isBypass(rmsMixEff)) null
                else if (acoustic.rmsAlign) RmsEnvelopeMix.envelopeInto(
                    win48, RmsEnvelopeMix.emittedInputOffset(T, config.tier.block, XF_FR + config.tier.ahead, UPP), config.tier.blockSamples,
                    envelopePool.next(),
                )
                else RmsEnvelopeMix.envelopeInto(win48, win48.size - adv, adv, envelopePool.next())
                val realVoice = uvbBlend.capture(win48)
                val tQ = System.nanoTime()
                reportInferenceAdpf(featAdpfSession, t0, tQ)
                longHubert?.health?.let { health ->
                    if (health.onBlock(tQ - t0, adv)) {
                        Log.w(TAG, "高音质档：${health.describe()}")
                        onStatus("手机有点吃力，高音质档先少听半秒前文，保证不断音")
                    }
                }
                lastFeatMs = (tQ - t0) / 1_000_000
                val featMs = lastFeatMs
                val decimUs = ((tR - tH) / 1_000L).toInt()
                val hubertUs = ((tE - tR) / 1_000L).toInt()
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
                        inferenceThreads.keep(InferenceStage.SYNTH)
                        val t1 = System.nanoTime()
                        val pl = config.phaseLock
                        // Feature/index and generator stay on the same immutable role snapshot.
                        // Frames already in flight may finish after publication; their lease keeps
                        // the old session alive. The first frame using the new snapshot owns fade-in.
                        val generator = generatorAtFeature
                        // 本块播出的第一帧；正弦激励却是从这张图解的第一帧起算的（T-133，见 PhaseCarry）。
                        val emittedStart = config.tier.emittedStart
                        if (pl) ph0Now = phaseCarry.startPhase(pitchf, T - generator.frames, emittedStart)
                        // T-110 P1-4：能不能用候选结果在这里一次定下来，早于相位、尾音和输出；null = 已停机，这一块不输出。
                        val y = runNetG(generator, id, phone, pitch, pitchf, hop, stream) ?: return@execute
                        if (pl) phaseCarry.advance(pitchf, emittedStart, config.tier.block)
                        val t2 = System.nanoTime()
                        lastSynMs = (t2 - t1) / 1_000_000
                        val written = emit(
                            y, generator, seq = id, rmsMix = rmsMixEff, inputEnvelope = inputEnvelope, rateFrames = rateFrames, voicing = voicing,
                            formantSt = formantSt, realVoice = realVoice, heardTo = heardTo,
                        )
                        routeSynth.delivered(generator.route, complete = written == config.tier.blockSamples)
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
                        watchHeat(t3, slow)
                        noteVoiceDelay(monoLag)
                        val picker = steady
                        if (picker != null && layout != null && gateCode == AudioTimelineTelemetry.GATE_ACTIVE) {
                            steadyGraph = generator.graph
                            val moved = picker.onBlock(
                                layout, lagMs = monoLag.coerceAtMost(MAX_LAG_MS).toInt(), workMs = slow.coerceAtMost(MAX_LAG_MS).toInt(),
                                pitchMs = f0Us / 1_000 + 1, slackMs = levelOf(written > 0) { it.outBeforeWriteMs() },
                                trouble = (ringProbe?.outUnderruns() ?: 0L) + dropped, status = thermal?.status ?: 0,
                                conditions = steadyConditions(generator),
                            )
                            if (moved) moveWorkers(picker)
                        }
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
                            outBeforeMs = levelOf(written > 0) { it.outBeforeWriteMs() },
                            outAfterMs = levelOf(written > 0) { it.outAfterWriteMs() },
                        )
                        // T-108 N2：候选算出的块把测量写进本代的预分配槽（零分配），控制线程每 ≤ 20 ms 读一次判失速；尾音块不计入性能窗。
                        val route = generator.route
                        if (route != null && routeSynth.fromCandidate) {
                            val emitMs = (t3 - t2) / 1_000_000f
                            val synMsF = (t2 - t1) / 1_000_000f
                            val cost = if (serialBlock) featMs + synMsF + emitMs else maxOf(featMs.toFloat(), synMsF + emitMs)
                            route.slots.write(
                                id, route.epoch, cost, monoLag.toFloat(), (t1 - tQ) / 1_000_000f, blockOrder.pending,
                                ringProbe?.outUnderruns() ?: 0L,
                                voiced = gateCode == AudioTimelineTelemetry.GATE_ACTIVE &&
                                    (route.kind != CandidateKind.FAST || FastAdmission.blames(synMsF, synthReport.timing.baseMs)),
                                hardError = false,
                            )
                        }
                        if (Log.isLoggable(TAG, Log.DEBUG)) {
                            Log.d(TAG, "native 块#$id hubert=${(tR - tH) / 1_000_000}${if (indexUs > 0) "(检索 ${indexUs / 1000f})" else ""} " +
                                "f0=${(tE - tR) / 1_000_000} 特征=${featMs} 排队=${(t1 - tQ) / 1_000_000} 合成=$lastSynMs " +
                                "推送=${(t3 - t2) / 1_000_000} 就绪到推送=${lag}ms 在途=${blockOrder.pending} blockMs=$blockMs gate=$decision")
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "native 合成失败", t)
                        // 本块已经写过环（之后的统计才出错）就不再补一块静音。
                        if (!routeSynth.hasOutput(id)) {
                            onStatus("合成失败：${t.message}（本块已补静音）")
                            emit(FloatArray(config.tier.len * GeneratorOutputRate.samplesPerFrame(generatorAtFeature.outputSampleRate)), generatorAtFeature, seq = id, applyHotSwapTransition = false, heardTo = heardTo)
                        }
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
                            outBeforeMs = levelOf(routeSynth.hasOutput(id)) { it.outBeforeWriteMs() },
                            outAfterMs = levelOf(routeSynth.hasOutput(id)) { it.outAfterWriteMs() },
                        )
                    } finally {
                        lease.release()
                        // 先还槽再放行名额：名额一放，特征线程就可能来借。
                        lent?.giveBack(id)
                        blockOrder.finish()
                        done?.countDown()
                    }
                }
                synEnqueued = true
                done?.let { runCatching { it.await() } }
            } catch (t: Throwable) {
                if (!synEnqueued) {
                    generatorLease?.cancel()
                    slot?.giveBack(id)
                }
                if (NativeFailurePolicy.suppressFeatureFailure(running, t is java.util.concurrent.RejectedExecutionException)) {
                    Log.d(TAG, "native feature task ended during stop", t)
                    if (!synEnqueued) runCatching { blockOrder.finish() }
                } else {
                    Log.e(TAG, "native 特征失败", t)
                    onStatus("特征失败：${t.message}（本块已补静音）")
                    // 只有合成任务尚未入队时才由这里补静音；已入队时名额归合成任务的 finally 释放。
                    if (!synEnqueued) emitSilence(block, tAvail, System.nanoTime(), id, tSubmitMono, clockSkewMs, AudioTimelineTelemetry.GATE_ERROR, heardTo)
                }
            }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            runCatching { blockOrder.finish() }
        }
    }

    /** 音高：用手上那个模型，输出都是 100 帧/秒（Hz，0 = 清音），1.02 s 窗口 103 帧，见 [PitchCore.run]。
     *  [confidence]：这一块要不要逐帧峰值置信度（D1 追踪器、共振峰的清浊判定、活力才用）。 */
    private fun runF0(x16: FloatArray, advance: Int = 0, confidence: Boolean = false): FloatArray {
        val core = pitchCore ?: throw NativeEngineException("音高会话未建立")
        // 已经坏了、下一个还没换上：这一块直接补静音，不拿它再算一遍。
        if (core === pitchLeaving) throw NativeEngineException("${core.core.label} 算不出来，正在换")
        return try {
            core.run(x16, advance, confidence, acoustic.fcpeThreshold).also { hz ->
                check(hz.isNotEmpty() && hz.all { it.isFinite() && it >= 0f }) { "基频输出无效" }
            }
        } catch (t: Throwable) {
            if (running && config.purpose == GeneratorPurpose.OFFLINE) {
                replacePitchHere(core, t)
                runF0(x16, advance, confidence)
            } else {
                pitchBroke(core, t)
                throw t
            }
        }
    }

    /**
     * 合成：本代有候选（QNN EP 整图 / 末级 FP32 / 快速声码器）且许可还在时用候选，否则走基础 QDQ。返回档位要的那 len 帧。判定全在 [RouteSynth.produce]：
     * 迟到或出错的候选结果不采用，用时没超过一个块长就用基础图补算一次，超过则按缺块处理（抛错，调用方补静音）。
     * 返回 null 表示已停机。输出按名取 "audio"（ORT Java 1.22 规则：get(String) 返回 Optional，必须 .orElse(null)）；
     * 按名取不到时回退按序取第 0 个输出（与 MicMask runOrt 的 res.get(0) 同款）。
     */
    private fun runNetG(
        generator: GeneratorSession, seq: Long, phone: FloatArray, pitch: LongArray, pitchf: FloatArray, hop: Long, stream: Long,
    ): FloatArray? =
        routeSynth.produce(
            generator.route, seq, nowMs = { System.nanoTime() / 1_000_000 },
            candidate = { q ->
                when (q) {
                    is LiveCandidate.Graph -> {
                        val y = runOrt(q.session, phone, pitch, pitchf)
                        val expected = generator.frames * GeneratorOutputRate.samplesPerFrame(generator.outputSampleRate)
                        if (y.size != expected) throw NativeEngineException("${generator.route?.kind?.label} 输出长度 ${y.size} ≠ $expected（截长补短前）")
                        fitted(generator, y)
                    }
                    is FastVoice -> q.render(env, phone, pitch, pitchf, hop, stream, phaseCarry).also {
                        startingClean = !q.continued
                        synthReport.block(q.continued, q.frontNs, q.decodeNs)
                    }
                }
            },
            onHardError = { t ->
                // T-108 N1：运行失败按类别记冷却（落盘放到后台线程，合成线程不做文件 IO）。
                generator.candidateCtx?.let { ctx -> Thread({ NativeQnn.recordFailure(ctx, "run", t) }, "whale-qnn-failure").apply { isDaemon = true; start() } }
                val kind = generator.route?.kind ?: CandidateKind.NPU
                if (kind == CandidateKind.FAST) rememberFastFailure(generator, t)
                Log.e(TAG, "${kind.label} 合成失败，改用基础图", t)
                onStatus("${kind.label} 合成失败，正在改用${kind.fallback}")
            },
            base = { fitted(generator, runOrt(generator.ort, phone, pitch, pitchf)) },
        )

    /** P0：先按图实际长度（L × 每帧点数）对齐，再只取档位需要的尾部 len 帧。 */
    private fun fitted(generator: GeneratorSession, y: FloatArray): FloatArray = GeneratorOutputRate.fitTail(
        fitOutput(y, generator.frames * GeneratorOutputRate.samplesPerFrame(generator.outputSampleRate)),
        generator.frames, config.tier.len, generator.outputSampleRate,
    )

    /** T-189：数值超出半精度是这个音色自己的毛病，记下来，下次直接用原来的；别的错误下次再试。写文件放到后台线程。 */
    private fun rememberFastFailure(generator: GeneratorSession, cause: Throwable) {
        val why = cause.message ?: cause.javaClass.simpleName
        fastTrouble = why
        if ((cause as? NativeDecoder.Failed)?.code != DecoderNative.NOT_FINITE) return
        val memory = fastMemory ?: return
        val note = FastAdmission.rememberFailure(fastSetup(generator), why)
        Thread({ runCatching { memory.writeText(note) } }, "whale-fast-failure").apply { isDaemon = true; start() }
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
     * @return 真正写进输出的 float 采样数：整块写入时等于 BLOCK_S；已停机、本序号已写过或输出环写不下时更少。
     */
    private fun emit(
        y: FloatArray,
        generator: GeneratorSession = activeGenerator
            ?: throw NativeEngineException("播出时没有活动生成器"),
        /** T-110 P1-4：本块序号，每个序号只写一次环。 */
        seq: Long,
        applyHotSwapTransition: Boolean = true,
        rmsMix: Float = VoiceParamDefaults.RMS_MIX,
        inputEnvelope: FloatArray? = null,
        /** 【声学 C3】本块共振峰偏移（半音）；0 = 不偏移。 */
        formantSt: Float = 0f,
        /** T-107 A2：逐帧 rEff（平滑增益实验）；null = 旧路径。 */
        rateFrames: FloatArray? = null,
        /** T-107 A3：C3 逐帧清浊目标（播出帧 + 前瞻帧）；null = 整块偏移（旧行为）。 */
        voicing: FloatArray? = null,
        /** T-134 ①：与本块同一段时间的麦克风声（见 [UvbBlend.capture]）；null = 不混。 */
        realVoice: FloatArray? = null,
        /** T-220：这一段录到哪里为止。 */
        heardTo: Long = com.rvc.app.ownvoice.HeardAt.NONE,
    ): Int {
        if (!running) return 0
        if (generator !== voiceHeard && generator === activeGenerator) {
            voiceHeard = generator
            onVoice?.invoke(generator.role.dir.name)
        }
        val blockSamples = config.tier.blockSamples
        // 角色 sr != 48k 时先把生成器输出重采样到 48k（FloatResampler，与注入口共用 RvcResampler.Core：
        //  默认三次插值、开发者开关可切线性；float 进 float 出，见 FloatResampler 注释）。
        // 重采样后长度恒为 tier.len×480（40k 角色：14,000×48/40=16,800；32k：11,200×48/32=16,800）。
        // P0：按生成器实际输出率判断；pthkit 模板图尾已是 48k → 直通零损耗，真 32/40k 外部图只转一次。
        val y48 = if (generator.outputSampleRate == SR) y else floatResampler.process(y, generator.outputSampleRate)
        // 高级档、高音质档（CUT=5）：丢掉输出最前面 CUT 帧（输出与窗口末端对齐，丢的是最旧的部分；MicMask LiveRvc.kt:95 同款）；
        // 高音质档末尾多解的 AHEAD 帧也不要。标准/省电档两头都不丢。剩下的长度恒为 BLOCK_S + XF
        //（高级：16,800−2,400=14,400=12,000+2,400；高音质：26,400−2,400−2,400=21,600=19,200+2,400）。
        val cutSamples = config.tier.cut * UPP
        val yCut = if (cutSamples > 0) {
            require(y48.size > cutSamples) { "生成器输出 ${y48.size} 短于 CUT $cutSamples" }
            val kept = minOf(y48.size - cutSamples, blockSamples + XF)
            if (cutBuf.size != kept) cutBuf = FloatArray(kept)
            System.arraycopy(y48, cutSamples, cutBuf, 0, kept)
            cutBuf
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
                sola.splice(yFit, blockSamples, adaptive)
            tail == null -> sola.passthrough(yFit, blockSamples)
            // 刚切到 SOLA 的那一块还没有上一块可比：先固定淡化，同时记成 SOLA 的上一块。
            mode == NativeEngineConfig.SpliceMode.SOLA ->
                sola.fixedFade(tail, yFit, blockSamples, fadeIn, adaptive).also { sola.prime(yFit) }
            else -> sola.fixedFade(tail, yFit, blockSamples, fadeIn, adaptive)
        }
        prevTail = spliced.nextTail
        val output = spliced.pcm
        // T-133：滑杆在 0 且上一块也没偏移时完全跳过，输出与没有这个功能时逐点相同。
        val formant = formantSt != 0f || formantShifter.active
        // T-116 P2-A4：先把本块自己的声音走完全部后级，再和旧角色的成品尾音淡化——旧尾音不会再过一遍增益 / C3 / 机架。
        swapFade.finish(output, ownsFade = applyHotSwapTransition && generator === activeGenerator) {
            // T-134 ①：最先换：后面的音量包络、共振峰和机架对两种声音一视同仁。
            uvbBlend.blend(output, yFit, blockSamples + spliced.shift, realVoice)
            // T-140：前面是零，这一块开头是底噪，直接接上会有一点「咔」。
            if (wakingFromRoom) {
                wakingFromRoom = false
                if (tail == null) NativeSola.fadeInFromSilence(output, NativeSola.SILENCE_FADE_SAMPLES)
            } else if (startingClean && tail == null) {
                NativeSola.fadeInFromSilence(output, NativeSola.SILENCE_FADE_SAMPLES)
            }
            startingClean = false
            // RMS 包络混合在合成线程、交给 onOutput 之前完成；rmsMix ≥ 0.999 时为零运算直通。
            // T-107 A2：两条路径都用合成线程自有缓冲，每块零分配；平滑增益只在实验开关 + A4 对齐时走，
            // 旁路、静音与换角色时从 0 dB 重新接入（T-116 P2-A2）。
            if (!smoothedGain.applyBlock(output, inputEnvelope, rateFrames, generator.serial)) {
                // T-130：中间没有共振峰这一步时，包络匹配与后级机架合成一次跨 JNI；做不了就照旧分两步。
                if (!formant && finishInOneCall(output, inputEnvelope, rmsMix)) return@finish
                RmsEnvelopeMix.applyWith(output, inputEnvelope, rmsMix, synthOutEnv, synthGains)
            }
            // 【声学 C3】输出侧共振峰偏移（默认 0 = 不做）：倒谱包络弯折，用生成器 50ms 前视补齐帧，不增加延迟、不改音高。
            // T-107 A3：按对应音频时刻做清浊渐变——掩码按 SOLA 位移对齐，稳定清音逐点等于干声，前视只读不改。
            if (formant) {
                if (voicing != null) formantShifter.processBlend(output, output.size, spliced.nextTail, formantSt, voicing, config.tier.block, spliced.shift)
                else formantShifter.process(output, output.size, spliced.nextTail, formantSt)
            }
            // 【声学 B1】后级机架：EQ / 压缩 / 混响 / 限幅作用在变声后的声音上（合成线程，原生零分配；没有后级时直通）。
            if (detachedPostRack != null) detachedPostRack.processInPlace(output, output.size) else com.rvc.app.EchidnaRack.processPost(output, output.size)
        }
        tellHeard(heardTo, spliced.shift)
        return if (routeSynth.claim(seq)) onOutput(output) else 0
    }

    /** 返回 false = [output] 没有动过：直通、没有包络、开发者对照选了 Kotlin，或没有后级机架。 */
    private fun finishInOneCall(output: FloatArray, inputEnvelope: FloatArray?, rmsMix: Float): Boolean {
        if (inputEnvelope == null || RmsEnvelopeMix.isBypass(rmsMix) || !WhaleHotPath.active) return false
        val done = if (detachedPostRack != null) detachedPostRack.finishInPlace(output, output.size, inputEnvelope, rmsMix)
        else com.rvc.app.EchidnaRack.finishPost(output, output.size, inputEnvelope, rmsMix)
        if (done) WhaleHotPath.countCombined()
        return done
    }

    /** T-215：这一段真写进了播放环，水位才是它的；没写（刚好停下、别的路已经送过）就是没有，不拿上一段的数顶。 */
    private inline fun levelOf(sent: Boolean, read: (AudioTimelineTelemetry.RingProbe) -> Int): Int =
        if (sent && ringProbe != null) read(ringProbe) else AudioTimelineTelemetry.UNMEASURED

    /** 静音块也要更新成品尾音：静音之后切角色时不会淡入一段更早的声音。 */
    private fun rememberOutputTail(pcm: FloatArray) = swapFade.remember(pcm)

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
        seq: Long,
        tSubmitMono: Long = t0,
        clockSkewMs: Int = 0,
        gateCode: Int = AudioTimelineTelemetry.GATE_QUIET,
        heardTo: Long = com.rvc.app.ownvoice.HeardAt.NONE,
    ) {
        try {
            synExec.execute {
                try {
                    if (!running) return@execute
                    val t1 = System.nanoTime()
                    // T-140：底噪收得慢一点（整段 50 ms 尾巴都用上），听不出是突然断的。
                    val room = gateCode == AudioTimelineTelemetry.GATE_ROOM
                    val output = NativeSola.fadeOutToSilence(
                        previousTail = prevTail,
                        outputSamples = config.tier.blockSamples,
                        fadeSamples = if (room) XF else NativeSola.SILENCE_FADE_SAMPLES,
                        into = silenceBuf,
                    )
                    if (room) wakingFromRoom = true
                    prevTail = null
                    sola.reset()
                    formantShifter.reset()
                    // T-116 P2-A2：静音之后平滑增益从 0 dB 重新接入。
                    smoothedGain.reset()
                    uvbBlend.silence()
                    // 【声学 B1】静音块也过后级：混响尾巴与压缩释放自然收尾，不在门限处被一刀切断。
                    if (detachedPostRack != null) detachedPostRack.processInPlace(output, output.size) else com.rvc.app.EchidnaRack.processPost(output, output.size)
                    rememberOutputTail(output)
                    onIdleBlock?.invoke()
                    tellHeard(heardTo, shift = 0)
                    val sent = if (routeSynth.claim(seq)) onOutput(output) else 0
                    val t3 = System.nanoTime()
                    val lag = (t3 - tAvail) / 1_000_000
                    lastLagMs = lag
                    watchHeat(t3, 0L)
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
                        outBeforeMs = levelOf(sent > 0) { it.outBeforeWriteMs() },
                        outAfterMs = levelOf(sent > 0) { it.outAfterWriteMs() },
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
        if (featExec.isTerminated && f0Exec.isTerminated && synExec.isTerminated && routes.isTerminated) {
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
            // 基础图先关、额度先还（马上重开要用）；探测还在建会话时再等它退出并关掉候选，才算清理完成。
            closeSessions()
            while (!routes.isTerminated) {
                try {
                    routes.awaitExit(1_000L)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            hotSwapCoordinator?.closeRetireExecutor()
            notifyWorkersExited()
            if (interrupted) Thread.currentThread().interrupt()
        }, "whale-native-close").apply { isDaemon = true; start() }
    }

    /** 停止引擎：中断两个执行器，等会话调用真正退出后关 owned sessions；进程级 ORT Environment 不归本引擎所有。 */
    fun stop(silent: Boolean = false) {
        // T-108 N2：停机优先于一切恢复操作。T-110 P1-3：先在路由边界里标记停止——进行中的探测作废、在途候选结果不再采用、
        // 控制线程关掉且不会再建；迟到的候选只会被关掉并归还额度。
        routes.stop()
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
        runCatching { ear?.close() }
        pitchCore?.let { spectrumNote = it.spectrum() }
        pitchCore?.close()
        activeGenerator?.closeWhenIdle()
        // 冷启动半途失败：基础图还没移交，由这里关（只关一次，额度随之归还）。
        runCatching { startingBase?.close() }
        hubert = null; pitchCore = null; pitchLeaving = null; startingBase = null
        activeGenerator = null
        index = null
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
