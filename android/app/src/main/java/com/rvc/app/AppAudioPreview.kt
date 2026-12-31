package com.rvc.app

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.rvc.app.inject.WhaleShizukuLauncher
import com.rvc.app.nativeengine.AdpfHint
import com.rvc.app.nativeengine.AndroidCpuPin
import com.rvc.app.nativeengine.AudioTimelineTelemetry
import com.rvc.app.nativeengine.CpuTopology
import com.rvc.app.nativeengine.NativeEngineConfig
import com.rvc.app.nativeengine.NativeModelStore
import com.rvc.app.nativeengine.NativeRvcEngine
import com.rvc.app.nativeengine.NativeHotSwapState
import kotlinx.coroutines.flow.StateFlow

/**
 * App 内试听链路：48k 麦克风 → RNNoise/音频机架 → 原生 48kHz RVC 流式引擎 → AudioTrack。
 *
 * 仅使用 RECORD_AUDIO 与应用私有目录的模型/QNN 资产；不连接 HAL、
 * 不调用 su，也不改写任何 system/vendor/odm 分区。
 *
 * 当前 RVCStream 本身需要前瞻（默认约 670ms）才会产生第一段输出，
 * 因此这是低延迟试听基础设施，不把它标称为 50–80ms 通话级方案。
 */
object AppAudioPreview {
    private const val TAG = "RvcAppPreview"

    /** T-215：声卡一次取多少帧，只写进诊断报告；系统不说就是没问到。 */
    private fun hardwareBurst(context: Context): Int = runCatching {
        context.getSystemService(AudioManager::class.java)?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toInt()
    }.getOrNull() ?: TrackGauge.UNKNOWN

    /** 【v232】AudioSource 数字 → 可读名，便于日志直接对照。 */
    private fun sourceName(s: Int): String = when (s) {
        0 -> "DEFAULT"
        1 -> "MIC"
        6 -> "VOICE_RECOGNITION"
        7 -> "VOICE_COMMUNICATION"
        5 -> "CAMCORDER"
        9 -> "UNPROCESSED"
        10 -> "VOICE_PERFORMANCE"
        else -> "OTHER($s)"
    }

    private const val INPUT_RATE = 48_000
    private const val OUTPUT_RATE = 48_000
    private const val INPUT_BLOCK = 960 // 20ms @ 48k，避免 AudioRecord 大块堆积
    /** Native output and playback quantum: 20ms @48k. */
    private const val PLAY_BLOCK = 960
    private const val PLAY_BLOCK_NANOS = 20_000_000L
    /** 换引擎时等旧的把模型放完，最多这么久；还没放完就不开新的，两台挤在一起内存不够（T-196）。 */
    private const val RETIRE_WAIT_MS = 15_000L

    @Volatile private var running = false
    @Volatile var localPlaybackGain: Float = 1.0f
        private set

    /** T-130 耳返音量（[EarbackVolume.gain]）。和自激保护相乘，只作用在本机监听这一路，注入与回听都不碰。 */
    @Volatile var earbackGain: Float = 1.0f

    private fun localOutputGain(): Float = localPlaybackGain * earbackGain

    @Volatile var useTripleThreading: Boolean = true
    private var worker: Thread? = null
    private var recorder: MicRecord? = null
    private var player: AudioTrack? = null
    private var activeThreading: ThreadingSession? = null

    private class ThreadingSession(
        val input: InputSpscRing = InputSpscRing(),
        val output: OutputSpscRing = OutputSpscRing(),
    ) {
        /** 引擎写、播放线程读，都从这里过：没有引擎该出声时送出去的是真正的静音。 */
        val outlet = VoiceOutlet(output)
        val rackConfig = RackConfigMailbox()
        @Volatile var stopping = false
        val fatalReported = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile var captureThread: Thread? = null
        @Volatile var playbackThread: Thread? = null
        @Volatile var inferenceThread: Thread? = null
        @Volatile var inputRate = 48_000
        @Volatile var outputRate = 48_000
        @Volatile var localOutputMuted = false
        /** T-198：这一刻本机有没有在出声（播放线程写）；没有的话由静音轨顶着，见 [SilentAnchor]。 */
        @Volatile var heardHere = false
        @Volatile var anchorThread: Thread? = null
        /** 引擎一段有多长；换了档位跟着变。 */
        @Volatile var hopSamples = 14_400
        /** 正在出声的那台引擎的座位：换引擎、暂停都经过它。 */
        @Volatile var seat: com.rvc.app.nativeengine.EngineHandover<NativeRvcEngine>? = null
        /** 每台引擎的线程全退出、模型放完，对应的那把锁就开。它也是这台引擎进 [outlet] 的票。 */
        val exits = java.util.concurrent.ConcurrentHashMap<NativeRvcEngine, java.util.concurrent.CountDownLatch>()
        /** T-205：播放线程上的人声后级；null = 这一次用旧位置，或者不分前后级。 */
        @Volatile var rack: com.rvc.app.rack.RackStage? = null
        /** T-220：「防串麦」的旁路挂在这里；没开时里面是空的。 */
        val gate = com.rvc.app.ownvoice.GateSeat()
        /** 系统最近一次报的热状态：换上来的引擎要接着知道。 */
        @Volatile var thermalStatus = 0
        /** T-218：点名要的音高算法没用上，等声音通了说一声；启动途中说会被进度盖掉。 */
        @Volatile var pitchPlan: com.rvc.app.nativeengine.F0Plan? = null
        /** B05：本机 AudioTrack 补写统计（播放线程单写者）；连续零进展后 suspended 置位，本机按静音走软件时钟。 */
        val localWrite = LocalTrackWriter.Stats()
        /** T-215：Oboe 走到了哪一步，本机 AudioTrack 的水位；都只给诊断报告看。 */
        val oboePath = OboeJourney()
        val trackGauge = TrackGauge(OUTPUT_RATE)
        @Volatile var captureHandoff: DelayedCloseHandoff? = null
        @Volatile var playbackHandoff: DelayedCloseHandoff? = null
        fun wakeInput() { inferenceThread?.let(java.util.concurrent.locks.LockSupport::unpark) }
        fun snapshot(): ThreadingMetricsSnapshot = ThreadingMetricsSnapshot(
            threadingMode = "triple",
            inputOverruns = input.overrunCount(),
            inputDroppedSlots = input.droppedSlots(),
            outputOverruns = output.overrunCount(),
            outputUnderruns = output.underrunCount(),
            inRingMs = input.bufferedMs(inputRate),
            outRingMs = output.bufferedMs(48_000),
            inRingPeakMs = input.peakBufferedMs(inputRate),
            outRingPeakMs = output.peakBufferedMs(outputRate),
            localShortWrites = localWrite.shortWrites,
            localDroppedSamples = localWrite.droppedSamples,
            localWriteError = localWrite.lastError,
            localOutputSuspended = localWrite.suspended,
        )
        fun interruptAndUnpark() {
            stopping = true
            listOf(captureThread, playbackThread, inferenceThread, anchorThread).forEach { t ->
                if (t != null) { t.interrupt(); java.util.concurrent.locks.LockSupport.unpark(t) }
            }
        }
    }

    /**
     * 【P0-03 死锁防护】worker/recorder/player 这几个字段的**专用**锁。
     *
     * 为什么不能用 `@Synchronized`（= synchronized(AppAudioPreview)）：
     *   start()/stop() 需要 join 旧 worker，而 worker 的 finally 要写这些字段。
     *   若两边都用同一把锁 → 「持锁 join，被 join 的线程在等锁」= 必然死锁，
     *   3 秒超时后会带着半清理的状态继续跑（比不加锁更危险）。
     *
     * 规则：只用它保护几次引用赋值，绝不在持锁期间 join 或做 IO。
     */
    private val stateLock = Any()

    /**
     * PR-D3B：进程级全局采集资源（单例 `EchidnaRack` 原生机架、`AudioMixBus` 的 DPDF 状态）的会话 owner。
     * 超时被移交收尾权的旧 capture 子线程可能在新会话已建好这些全局资源之后才退出；
     * 只有仍是 owner 的会话才能释放它们，迟到的旧会话收尾一律变成 no-op。
     * （shell 并发麦本身按 sessionToken 在注入服务侧做代际门，旧 token 的 stop 不会影响新会话。）
     */
    private val globalCaptureResources = SessionResourceOwner()

    /** T-133：引擎还在加载时改的音色参数，发布后补送。 */
    private val startupParams = LatestUntilReady<Pair<java.io.File?, com.rvc.app.nativeengine.LiveVoiceParams>>()

    /** 会话已被取代或已请求停止：本地资源就地释放，绝不发布到全局字段，也不向用户报“试听失败”。 */
    private class PreviewSupersededException(stage: String) : IllegalStateException("预览会话已失效（$stage）")

    private fun releaseGlobalCaptureResources(sid: Int) {
        globalCaptureResources.releaseIfOwner(sid) {
            runCatching { EchidnaRack.release() }
            runCatching { AudioMixBus.resetDpdf() }
            // PR-D3C：VAD / ambient 的跨会话状态同样只由 owner 请求重置（由各自写者在块边界应用）。
            runCatching { AudioMixBus.requestSessionReset() }
        }
    }

    /**
     * 【P0-03 关键】每一代会话**自己**登记的资源句柄（key = session）。
     *
     * 为什么必须有：
     *   旧实现只用一个 `recorder` 字段。start() 为了建新会话会把它置 null，
     *   而旧 worker 仍然阻塞在自己的 `rec.read()` 里 —— 于是 stop() 再也
     *   拿不到那个 AudioRecord，**无法 stop 它来解阻塞**，旧线程就永久卡死。
     *   真机实测（v0.4.5a，23:40）：同一进程里堆了 **28 个 rvc-app-preview**
     *   线程，每个都还握着麦克风 → 既泄漏线程，又加剧"麦克风被占用"。
     *
     * 有了这张表，无论字段被谁清空，都能找到**任何一代**的 AudioRecord 并 stop。
     */
    private class Holder {
        @Volatile var rec: MicRecord? = null
        @Volatile var track: AudioTrack? = null
        @Volatile var captureThread: Thread? = null
        @Volatile var playbackThread: Thread? = null
    }

    private val holders = HashMap<Int, Holder>()

    /**
     * 【P0-03】所有尚未退出的 worker 线程（按会话号索引）。
     *
     * 只跟踪单个 `worker` 字段是不够的：真机实测残留过 28 个线程，
     * 每次 start() 只 join 最后那一个，前面 27 个永远没人管。
     * 这些线程可能仍持有麦克风或播放句柄 —— 必须能全部收敛并延迟释放。
     */
    private val liveWorkers = HashMap<Int, Thread>()
    /** Triple-mode audio children outlive their parent after a bounded join timeout. Track them too. */
    private val liveAudioChildren = java.util.IdentityHashMap<Thread, Boolean>()

    /** 允许同时残留的旧 worker 上限。超出即拒绝启动（NPU 调用无法被 interrupt 打断）。 */
    private const val MAX_STALE_WORKERS = 3

    /** 停录音要等音频服务；从主线程叫停时（退出应用、点开始前清旧的）排到这条后台线程上，见 [AudioLane]。 */
    private val deviceLane = AudioLane("rvc-preview-device") { android.os.Looper.myLooper() == android.os.Looper.getMainLooper() }

    /**
     * 停掉所有登记在册的 AudioRecord（解阻塞各自的 read）并清表，[also] 是字段里那只。
     * 句柄当场就取出来，停可能晚一步才做：停的一定是这一刻之前的，碰不到马上要新建的那只；
     * 轮到时会话自己已经把它放掉了的，由 [StreamGate] 跳过。
     */
    private fun reapAllHolders(also: MicRecord? = null) {
        val all = synchronized(stateLock) {
            val v = holders.values.toList()
            holders.clear()
            v
        }
        for (holder in all) {
            for (t in listOf(holder.captureThread, holder.playbackThread)) {
                if (t != null) { t.interrupt(); java.util.concurrent.locks.LockSupport.unpark(t) }
            }
        }
        val recorders = (all.map { it.rec } + also).filterNotNull().distinct()
        if (recorders.isNotEmpty()) deviceLane.run { for (rec in recorders) rec.stop() }
    }

    /**
     * 当前会话代际。0 = 无活跃会话。
     *
     * 【P0-03】只在 [start] 里领号，在 worker 的 finally 里由**同代际**让位。
     * 一切“改 worker 引用 / 清 recorder·player / 停止原生引擎”的动作都必须先校验世代。
     */
    @Volatile private var session: Int = 0

    /** worker 已提交退出的代际（用于 stop 判断"这轮是否真的结束了"）。 */
    @Volatile private var exitedSession: Int = 0

    /** 累计已灌入虚拟声卡注入通道的样本数（PCM16 @48k）。 */
    @Volatile var injectWritten: Long = 0L
        private set

    /** 累计 RVC 引擎产出的样本数（float @40k）。为 0 = 引擎根本没出声音。 */
    @Volatile var engineProduced: Long = 0L
        private set

    /** RVC 每块推理耗时（毫秒），用于判断是否跑得动。 */
    @Volatile var lastBlockMs: Long = 0L
        private set

    /** ADPF 性能提示会话是否已绑定大核调度（API 31+）。 */
    @Volatile var adpfActive: Boolean = false
        private set

    /**
     * 【v0.4.20a / 磨砂 UI】输入/输出实时电平（RMS，0..1 float）。
     * 供 UI 波形动画与 dB 条读取 —— 原型（RVC Mobile.html）首页的双波形 +
     * 输入/输出电平条需要真实数据源，这里在每块采集/输出时顺带写入。
     * 写入频率 = 采集块频率（~75Hz@48k/640），@Volatile 单写多读足够。
     */
    @Volatile var inputLevel: Float = 0f
        private set
    @Volatile var outputLevel: Float = 0f
        private set

    /** UI 每秒刷新时调用，采样值保持只读、不会影响推理。 */
    fun liveLevels(): Pair<Float, Float> = inputLevel to outputLevel

    /** 灌进注入通道的额外增益。1.0 = 与本地扬声器同音量。 */
    @Volatile var injectGain: Float = 1.0f

    /**
     * 【v229 / E4-3】输出静音自检开关。
     *
     * 存在的唯一目的：验证"回灌"假设。
     * 开启后引擎照常推理、照常写注入通道，但**不往本地扬声器播放**。
     * 如果此时麦克风采到的输入从"高音"变回"正常男声"，
     * 就证明之前采到的内容里有引擎自己的输出（扬声器→麦克风的声学回灌）。
     *
     * 只读一个 @Volatile 布尔，不参与任何数值计算。
     */
    @Volatile var muteLocalPlayback: Boolean = false

    fun isRunning(): Boolean = running

    fun threadingMetricsSnapshot(): ThreadingMetricsSnapshot =
        activeThreading?.snapshot() ?: ThreadingMetricsSnapshot(threadingMode = "single")

    /**
     * 【v224 / C2】音频路径分段测量：只读系统回报，不碰音频数据。
     *
     * 为什么必须先做这一步：C1 的端到端脉冲回环要算 Δt = t_out - t_in，
     * 但"t_out"到底是什么时刻，取决于 AudioTrack 的时间戳是否可靠。
     * 若 framePosition 不递增或 nanoTime 不单调，Δt 就没有意义。
     * 这里先把底层可观测性确认清楚，再让用户做回环。
     */
    data class PathProbe(
        val inRate: Int, val inBufFrames: Int, val inSource: String, val inTsText: String,
        val outRate: Int, val outBufFrames: Int, val underrunCount: Int, val outTsText: String,
        /** 【v233】实际采集编码名（PCM16 / FLOAT）。空字符串表示引擎未运行。 */
        val inEncoding: String = "",
    )

    fun probeAudioPath(): PathProbe {
        val (rec, trk) = synchronized(stateLock) {
            val h = holders.values.lastOrNull()
            if (h == null) null to null else h.rec?.live to h.track
        }
        val inRate = rec?.sampleRate ?: 48000
        val outRate = trk?.sampleRate ?: 40000
        val inBuf = runCatching { rec?.bufferSizeInFrames ?: 0 }.getOrDefault(0)
        val outBuf = runCatching { trk?.bufferSizeInFrames ?: 0 }.getOrDefault(0)
        val under = runCatching { trk?.underrunCount ?: -1 }.getOrDefault(-1)
        val src = runCatching { rec?.audioSource?.toString() ?: "?" }.getOrDefault("?")
        // 【v233】同时报告实际编码 —— 这是"响亮噪声"的根因变量
        val encName = runCatching {
            when (rec?.format?.encoding) {
                AudioFormat.ENCODING_PCM_16BIT -> "PCM16"
                AudioFormat.ENCODING_PCM_FLOAT -> "FLOAT"
                AudioFormat.ENCODING_PCM_8BIT -> "PCM8"
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM24"
                AudioFormat.ENCODING_PCM_32BIT -> "PCM32"
                else -> "?(${rec?.format?.encoding})"
            }
        }.getOrDefault("?")

        fun tsText(t: AudioTrack?): String {
            if (t == null) return "无音轨"
            val ts = android.media.AudioTimestamp()
            return if (runCatching { t.getTimestamp(ts) }.getOrDefault(false)) {
                "ok frame=${ts.framePosition} nano=${ts.nanoTime} (距现在 ${
                    (System.nanoTime() - ts.nanoTime) / 1_000_000} ms)"
            } else "不可用（getTimestamp 返回 false）"
        }
        fun tsIn(t: AudioRecord?): String {
            if (t == null) return "无录音端"
            val ts = android.media.AudioTimestamp()
            // AudioRecord.getTimestamp 返回 int（AudioRecord.SUCCESS=0），不是 Boolean。
            val rc = runCatching {
                t.getTimestamp(ts, android.media.AudioTimestamp.TIMEBASE_MONOTONIC)
            }.getOrDefault(-1)
            return if (rc == AudioRecord.SUCCESS) {
                "ok frame=${ts.framePosition} nano=${ts.nanoTime}"
            } else "不可用（rc=$rc）"
        }
        return PathProbe(inRate, inBuf, src, tsIn(rec), outRate, outBuf, under, tsText(trk), encName)
    }

    @Volatile private var activeNativeEngine: NativeRvcEngine? = null

    /** 原生引擎性能快照；引擎未运行时为 null。 */
    fun nativePerf(): String? = activeNativeEngine?.takeIf { it.running }?.perf()

    /** 真正在用的音高算法；没在变声就是 null。 */
    fun pitchInUse(): String? = activeNativeEngine?.takeIf { it.running }?.f0BackendName()
    /** 当前原生引擎的只读热切状态；未运行时为 null。 */
    fun nativeHotSwapState(): StateFlow<NativeHotSwapState>? =
        activeNativeEngine?.takeIf { it.running }?.hotSwapState
    fun nativeLatencyValues(): Pair<Long, Long> = activeNativeEngine?.takeIf { it.running }
        ?.let { engine ->
            val lag = engine.monotonicLagP50Ms.takeIf { it > 0L } ?: engine.lagP50Ms.takeIf { it > 0L } ?: 0L
            engine.inferenceBlockMs to lag
        } ?: (0L to 0L)

    /** T-142：变声本身让声音晚多少毫秒（降噪、录满一段、处理、排队），不含手机的录音和播放；没在变声时为 0。 */
    fun voiceDelayMs(): Int = activeNativeEngine?.takeIf { it.running }?.voiceDelayMs?.takeIf { it > 0f }
        ?.let { (it + AudioMixBus.denoiseDelayMs()).toInt() } ?: 0

    fun activeTierBlockMs(): Int = activeNativeEngine?.takeIf { it.running }?.tierBlockMsSnapshot() ?: 300
    fun activeOutRingMs(): Int = activeThreading?.output?.bufferedMs(OUTPUT_RATE) ?: 0

    /**
     * Forward a compatible-role request without rebuilding AudioRecord/AudioTrack or the
     * injection session. A shadow-load failure uses the existing stop-and-restart UI path.
     */
    fun requestNativeRoleHotSwap(
        roleDir: java.io.File,
        params: com.rvc.app.nativeengine.LiveVoiceParams,
        onFallback: (String) -> Unit,
    ): Boolean {
        val engine = activeNativeEngine?.takeIf { it.running } ?: return false
        // 审查 B01：新角色恢复出的参数随新生成器同一切换点生效，不再沿用旧角色的快照。
        // T-116 P2-A1：音域映射、参考音高与声纹取本角色已发布的快照，和参数、生成器一起生效；加载期间旧角色不受影响。
        return engine.requestRoleHotSwap(roleDir, params, com.rvc.app.audio.PitchRangeSession.forRole(roleDir)) { reason ->
            if (activeNativeEngine === engine && engine.running) {
                stop()
                onFallback(reason)
            }
        }
    }

    /** T-107 A1：某个角色的标签 / 参考音高 / 声纹变了：运行中的引擎只更新该角色自己的快照（不换生成器、不停流）。 */
    fun updateNativeRoleRange(range: com.rvc.app.audio.RoleRange): Boolean =
        activeNativeEngine?.takeIf { it.running }?.updateRoleRange(range) ?: false

    /** T-219：引擎真正用上的音域是哪一份；没在变声返回 null。 */
    internal fun zoneReceipt(): com.rvc.app.audio.ZoneReceipt? = activeNativeEngine?.zoneReceipt()

    /**
     * 滑块实时生效（PR-D2a / P2-13）：把全部音色参数作为一份不可变快照交给正在运行的原生引擎，
     * 下一块开始生效，不重启试听。[roleDir] 是这组参数所属的角色：它还在加载时随它一起生效。
     * 返回 false 表示引擎还没就绪（先记住，就绪后补送），或引擎里已经不是这个角色。
     */
    fun updateLiveParams(roleDir: java.io.File?, params: com.rvc.app.nativeengine.LiveVoiceParams): Boolean {
        return startupParams.offer(roleDir to params) { (dir, latest) -> activeNativeEngine?.takeIf { it.running }?.updateLiveParams(dir, latest) }
    }

    fun start(
        context: Context,
        core: RvcCore,
        params: com.rvc.app.nativeengine.LiveVoiceParams,
        roleDir: String?,
        timeline: com.rvc.app.nativeengine.StartTimeline,
        /** T-187：手机跟不跟得上、让出了什么，说给界面听。 */
        strain: com.rvc.app.nativeengine.StrainListener? = null,
        onStatus: (String) -> Unit,
    ) {
        // ============ 【P1-A】诊断事务在跑 → 快速拒绝（仅提示，不是安全保障） ============
        // 不能阻塞等待：runMicSelfTest 会持租约 6 秒以上（含麦克风录制），
        // 而 start() 由 viewModelScope 调用（可能在主线程）—— 等它必然 ANR。
        // 任务要求里给了两个合法选项："等待其安全退出，**或明确拒绝**本次启动"，
        // 这里选拒绝：用户会看到一句可操作的提示，而不是界面卡死。
        //
        // 【P1-A2 重要】这一句**不能**当作最终安全保障：
        //   它是「读一次 @Volatile 字段」，与下面真正的取号（beginIfNoDiag）
        //   之间隔着 reapAllHolders + join(3000) + 硬上限检查（数秒窗口）。
        //   诊断线程完全可以在中间抢到租约。真正原子的是 L214 的 beginIfNoDiag()。
        //   保留这一句只是为了让用户在绝大多数情况下立刻看到提示、不必等几秒。
        if (PreviewSession.isDiagActive()) {
            PreviewSession.noteStartRejectedByDiag()
            val msg = PreviewSession.busyMessage()
            runCatching { core.logNative("[p1-a] 拒绝启动：$msg") }
            onStatus(msg)
            return
        }

        // 【P0-03 死锁防护】把「取旧 worker / 让位」与「join」分到锁内外。
        // join 绝不能在持有 stateLock 时做 —— worker 的 finally 要拿 stateLock。
        RvcDiagnostics.record("AppAudioPreview.start requested")
        if (running) return
        val prev: Int
        val old: Thread?
        synchronized(stateLock) {
            if (running) return
            startupParams.clear()   // 上一次没启动成时记下的参数作废，这次以传进来的为准
            running = true          // 先占位，阻止并发的第二次 start 走进来
            prev = session
            old = worker
            session = 0
        }
        if (prev != 0) PreviewSession.abandon(prev)
        // 【P0-03】必须停掉**所有**登记在册的 AudioRecord，而不只是 recorder 字段。
        // 字段可能已被上一轮 start 清空，而旧 worker 仍阻塞在那只句柄的 read() 里
        // —— 只停字段会让旧线程永久卡死（真机已复现 28 个线程堆积）。
        reapAllHolders()
        // 【P0-03】收集**所有**存活 worker，不只是字段里那个。
        val doomed: List<Thread> = synchronized(stateLock) {
            val v = liveWorkers.values.toList()
            liveWorkers.clear()
            if (old != null && v.none { it === old }) v + old else v
        }
        for (w in doomed) w.interrupt()
        // 主线程上不许 join（点"开启变声"会卡 → 观感就是卡死）。
        // 让位已完成，session generation 保证旧 worker 不再持有输出写入权。
        val onMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        if (!onMain) {
            for (w in doomed) {
                // 每只最多等 3s：native ORT 当前 hop 与音频队列应安全结束。
                runCatching { w.join(3000) }
            }
        }
        val stillAlive = doomed.count { it.isAlive }
        if (stillAlive > 0) {
            runCatching {
                core.logNative("[p0-03] $stillAlive 个旧 worker 未退出，会在资源清理前继续受跟踪（prev=$prev）")
            }
            // 未退出的也要重新纳入跟踪，否则下一次又忘了它们。
            synchronized(stateLock) { doomed.filter { it.isAlive }.forEachIndexed { i, w ->
                liveWorkers[-1000 - i] = w
            } }
        }

        // ④ 领新代际之前先做硬上限检查（sid 尚未分配，失败也不脏）
        val liveChildrenPending = synchronized(stateLock) {
            liveAudioChildren.keys.removeAll { !it.isAlive }
            liveAudioChildren.size
        }
        val pending = synchronized(stateLock) { liveWorkers.size + liveChildrenPending }
        if (liveChildrenPending > 0 || pending > MAX_STALE_WORKERS) {
            synchronized(stateLock) {
                running = false
                session = 0
            }
            val msg = if (liveChildrenPending > 0)
                "上一轮三线程音频子线程仍在收敛（$liveChildrenPending 个未返回），请稍等几秒再开启"
            else
                "上一轮引擎仍在收敛（$pending 个 NPU 调用未返回），请稍等几秒再开启"
            runCatching { core.logNative("[p0-03] 拒绝启动：$msg") }
            onStatus(msg)
            return
        }

        // ④ 现在才领新代际 —— 【P1-A2】必须用 beginIfNoDiag()：
        //   "查 diagActive" 与 "写 ownerSession" 在同一个 gateLock 临界区内完成，
        //   中间不释放锁。若此刻诊断已抢到租约，这里返回 null，绝不允许
        //   diagActive 与 ownerSession 同时成立（那就是诊断 reset 清掉生产 _ROLE 的成因）。
        val sid = PreviewSession.beginIfNoDiag()
        if (sid == null) {
            // 走到这里说明窗口真的被撞上了（上面的快速检查通过、但取号时诊断已介入）。
            // 必须**完整回滚**：running / session / 之前 phase 里的占位全都要复原，
            // 不能留下"running=true 但永远没有 worker"的死状态
            // （那会让用户此后每次点开启都被 `if (running) return` 静默吞掉）。
            synchronized(stateLock) {
                running = false
                session = 0
                worker = null
                recorder = null
                player = null
            }
            val msg = PreviewSession.busyMessage()
            runCatching { core.logNative("[p1-a2] beginIfNoDiag 拒绝：诊断租约已生效，已完整回滚") }
            onStatus(msg)
            return
        }
        val tripleSession = ThreadingSession()
        core.rackJsonSafe().let(tripleSession.rackConfig::offer)
        synchronized(stateLock) {
            session = sid
            worker = null
            recorder = null
            player = null
            val holder=holders.getOrPut(sid){Holder()}
            if(tripleSession!=null){holder.captureThread=tripleSession.captureThread;holder.playbackThread=tripleSession.playbackThread}
            activeThreading=tripleSession
        }
        running = true
        localPlaybackGain = 1.0f
        injectWritten = 0L
        engineProduced = 0L
        lastBlockMs = 0L
        adpfActive = false
        val th = Thread({
            var rec: MicRecord? = null
            var track: AudioTrack? = null
            var nativeEngine: NativeRvcEngine? = null
            var oboeBridge: OboeAudioBridge? = null
            var rnnRef: java.lang.ref.WeakReference<RNNoiseDenoiser>? = null
            var localOutputSafety: LocalAudioOutputMonitor? = null
            // PR-D3B：输入路由监听（注册后必须在 finally 里严格注销）。
            var routeAudioManager: AudioManager? = null
            var routeCallback: android.media.AudioDeviceCallback? = null
            var thermalWatch: ThermalWatch? = null

            // 【v0.3.7】系统音频后处理器（AGC/NS/AEC）—— 必须在 try 外声明，
            // 因为 finally 里要释放。不释放会导致下次启动 create() 失败。
            var aec: android.media.audiofx.AcousticEchoCanceler? = null
            var ns: android.media.audiofx.NoiseSuppressor? = null
            var agc: android.media.audiofx.AutomaticGainControl? = null
            val failed = java.util.concurrent.atomic.AtomicBoolean(false)
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                // PR-D3B：先认领全局采集资源（机架 / DPDF）。线程被调度得太晚、已被新会话取代时直接退出，
                // 不得抢走新会话的 owner。
                if (!PreviewSession.publishIfOwner(sid) { globalCaptureResources.claim(sid) }) {
                    throw PreviewSupersededException("worker 启动")
                }
                // PR-D3C：新会话从干净的 VAD / ambient / DPDF 状态开始（只发请求，由实时写者在块边界应用）。
                AudioMixBus.requestSessionReset()
                if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    throw SecurityException("缺少麦克风权限，请先允许录音权限")
                }
                WhaleVcTileService.requestSync(context)
                onStatus("正在加载原生 48kHz 角色引擎…")
                val selectedRoleDir = roleDir?.let { java.io.File(it) }
                    ?: throw IllegalArgumentException("请先选择一个 M2 stream-qdq 角色")
                val tier = NativeEngineConfig.Tier.fromPref(core.prefs.getString("tier", "standard"))
                val splice = when (core.prefs.getString("splice_mode", "AUTO")) {
                    "SOLA" -> NativeEngineConfig.SpliceMode.SOLA
                    "FIXED_FADE" -> NativeEngineConfig.SpliceMode.FIXED_FADE
                    else -> NativeEngineConfig.SpliceMode.AUTO
                }
                val f0Plan = com.rvc.app.nativeengine.F0Choice.plan(core.prefs, context.filesDir)
                tripleSession.pitchPlan = f0Plan
                val backend = if (core.prefs.getBoolean("qnn_enabled", false))
                    NativeEngineConfig.BackendPreference.QNN else NativeEngineConfig.BackendPreference.ORT
                val config = NativeEngineConfig(
                    roleDir = selectedRoleDir,
                    tier = tier,
                    modelStore = NativeModelStore(),
                    backend = backend,
                    splice = splice,
                    qnnContext = if (backend == NativeEngineConfig.BackendPreference.QNN) context.applicationContext else null,
                    // T-116：默认关；开了 NPU 时不参与。附图有没有、跟不跟得上由引擎准入时决定，否则一直用基础 QDQ。
                    precision = com.rvc.app.nativeengine.LivePrecisionPolicy.requested(
                        core.prefs.getBoolean(com.rvc.app.nativeengine.LivePrecisionPolicy.KEY, false), backend,
                    ),
                    roleRange = com.rvc.app.audio.PitchRangeSession.forRole(selectedRoleDir),
                ).with(params).withPitch(f0Plan)
                class LiveRingProbe(private val mark: VoiceOutlet.QueueMark) : AudioTimelineTelemetry.RingProbe {
                    override fun inRingMs(): Int = tripleSession.input.bufferedMs(INPUT_RATE)
                    override fun outRingMs(): Int = tripleSession.output.bufferedMs(OUTPUT_RATE)
                    override fun outBeforeWriteMs(): Int = ms(mark.before)
                    override fun outAfterWriteMs(): Int = ms(mark.after)
                    private fun ms(samples: Int) =
                        if (samples == VoiceOutlet.QueueMark.NONE) AudioTimelineTelemetry.UNMEASURED else samples / (OUTPUT_RATE / 1000)
                    override fun outUnderruns(): Long = tripleSession.output.underrunCount()
                    override fun inOverruns(): Long = tripleSession.input.overrunCount()
                    override fun inDrops(): Long = tripleSession.input.droppedSlots()
                }
                // 合成线程上来的：换档和暂停都只是记一笔、另开线程去做，当场返回。
                val pressure = if (strain == null) null else object : com.rvc.app.nativeengine.StrainListener {
                    override fun measured(workMs: Long, blockMs: Int) = strain.measured(workMs, blockMs)
                    override fun take(step: com.rvc.app.nativeengine.Relief): com.rvc.app.nativeengine.ReliefReply {
                        val seat = tripleSession.seat ?: return com.rvc.app.nativeengine.ReliefReply.LATER
                        val reply = when (step) {
                            // 先说「正在换」再动手：换得快时，「换好了」不能抢在它前面。
                            com.rvc.app.nativeengine.Relief.POWER_SAVE -> return seat.switchToLighter { strain.eased(step) }
                            com.rvc.app.nativeengine.Relief.PAUSE -> seat.pause()
                            else -> com.rvc.app.nativeengine.ReliefReply.TAKEN
                        }
                        if (reply == com.rvc.app.nativeengine.ReliefReply.TAKEN) strain.eased(step)
                        return reply
                    }
                }
                val reliefLog = com.rvc.app.nativeengine.ReliefLog()
                val engineFor: (NativeEngineConfig, com.rvc.app.nativeengine.StartTimeline) -> NativeRvcEngine = { wanted, steps ->
                    val gone = java.util.concurrent.CountDownLatch(1)
                    // 换引擎时新旧两台同时在，写的水位各记各的。
                    val mark = VoiceOutlet.QueueMark()
                    NativeRvcEngine(
                        config = wanted,
                        filesDir = context.filesDir,
                        onOutput = { output ->
                            // 已经暂停、或者被换掉的那台，迟到的这一段一个样本都不收，也不算它出过声。
                            val written = tripleSession.outlet.write(gone, output, mark)
                            if (written == VoiceOutlet.REFUSED) return@NativeRvcEngine 0
                            steps.firstOutput()
                            engineProduced += output.size.toLong()
                            if (output.isNotEmpty()) {
                                var power = 0.0
                                for (v in output) power += v.toDouble() * v
                                outputLevel = kotlin.math.sqrt(power / output.size).toFloat()
                            }
                            written
                        },
                        onStatus = onStatus,
                        telemetry = AudioTimelineTelemetry.shared,
                        ringProbe = LiveRingProbe(mark),
                        appContext = context.applicationContext,
                        onWorkersExited = gone::countDown,
                        onIdleBlock = mark::idleNext,
                        onHeard = mark::heardNext,
                        timeline = steps,
                        strain = pressure,
                        // 只在开始变声时试跑；中途换上来的要赶紧接上，不再花这几秒。
                        tryOut = steps === timeline,
                        reliefLog = reliefLog,
                        onVoice = { com.rvc.app.rack.LiveRack.land(it, tripleSession.output.written()) },
                        onPitchLost = { signalTripleFatal(tripleSession, it, onStatus, "播放失败") },
                    ).also { tripleSession.exits[it] = gone }
                }
                nativeEngine = engineFor(config, timeline)
                AudioTimelineTelemetry.shared.updateStartSummary(timeline::describe)
                AudioTimelineTelemetry.shared.updateDenoiseSummary(AudioMixBus::describeDenoise)
                AudioMixBus.frontDenoiser = null
                AudioTimelineTelemetry.shared.updateFrontDenoiser { AudioMixBus.frontDenoiser?.label ?: "还没处理过声音" }
                try {
                    nativeEngine!!.start()
                } catch (t: Throwable) {
                    // T-110：启动途中用户已经停止（例如正在等上一次引擎释放模型）是取消，不是失败。
                    if (PreviewSession.isStopped(sid) || !PreviewSession.isOwner(sid)) throw PreviewSupersededException("原生引擎启动")
                    throw t
                }
                // PR-D3B 二次 owner 检查：start() 可能耗时数秒，期间会话可能已被取代或停止。
                // 失效则不发布到全局 activeNativeEngine，由 finally 就地 stop 本地引擎。
                val engineToPublish = nativeEngine
                if (!PreviewSession.publishIfOwner(sid) { activeNativeEngine = engineToPublish }) {
                    throw PreviewSupersededException("原生引擎启动")
                }
                // T-142：手机热不热由系统报，引擎据此先省算力；收到只记一个数。
                thermalWatch = ThermalWatch.open(context) {
                    tripleSession.thermalStatus = it
                    tripleSession.gate.thermal = it
                    (tripleSession.seat?.current ?: engineToPublish)?.onThermalStatus(it)
                }
                // T-116 P2-A1：启动要几秒，期间改过标签 / 声纹 / 参考音高的按最新快照补一次（更旧的修订会被忽略）。
                com.rvc.app.audio.PitchRangeSession.forRole(selectedRoleDir)?.let { engineToPublish?.updateRoleRange(it) }
                // T-133：这几秒里拖过的滑杆同样补上最后一份。
                startupParams.flush { (dir, latest) -> engineToPublish?.updateLiveParams(dir, latest) }
                onStatus("原生角色就绪：${selectedRoleDir.name} · ${tier.blockMs}ms")

                // 【v233 关键修复：采集编码必须用 HAL 原生的 PCM16】
                //
                // 【可复现的 A/B，同一台机、同一分钟、同一个 source】
                //   VOICE_RECOGNITION + PCM_16BIT → rms=0.0040 pk=0.026  静音帧 100%
                //   VOICE_RECOGNITION + PCM_FLOAT → rms=0.2571 pk=1.0585 静音帧  3.9%
                //                                   平坦度0.727 峰度2.84 = 近高斯稳态噪声
                //
                // 【硬件侧事实】dumpsys media.audio_policy：
                //   built_in_mic@bottom 的 input profile 只有
                //   PCM_16_BIT / PCM_24_BIT_PACKED / PCM_32_BIT，**没有 PCM_FLOAT**；
                //   全系统只有 USB 输入/输出设备声明了 PCM_FLOAT。
                //
                // 结论：以 ENCODING_PCM_FLOAT 请求采集时，AudioFlinger 必须在 HAL
                // 之上做格式转换，而这条 ROM 上的转换路径产出的是响亮、全天候
                // 无静音的稳态噪声 —— 用户听到的"爆炸声/全是高音"就来自这里。
                // 改用 HAL 原生 PCM16（零转换），在 Kotlin 侧转 float 再送引擎。
                val capEnc = core.captureEncoding()
                val inMin = AudioRecord.getMinBufferSize(
                    INPUT_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    capEnc,
                ).coerceAtLeast(INPUT_BLOCK * 4)
                // 【v232】不再硬编码 VOICE_RECOGNITION。
                // 实测同一台机器：系统录音机用 MIC 拿到真实人声，
                // RVC 用 VOICE_RECOGNITION 拿到的是稳态噪声（无基音、无音节包络）。
                // 详见 RvcCore.captureAudioSource() 的注释与被测数字。
                val capSrc = core.captureAudioSource()
                val selectedCaptureId = core.prefs.getInt("vm_capture_id", -1)
                val preferredInput = if (selectedCaptureId >= 0) {
                    runCatching {
                        context.getSystemService(AudioManager::class.java)
                            ?.getDevices(AudioManager.GET_DEVICES_INPUTS)
                            ?.firstOrNull { it.id == selectedCaptureId && it.isSource }
                    }.getOrNull()
                } else null
                if (selectedCaptureId >= 0 && preferredInput == null) {
                    core.logNative("[capture-route] selected input id=$selectedCaptureId unavailable; using platform default")
                }
                val openRecordOn: (android.media.AudioDeviceInfo?) -> MicRecord = { routeTo ->
                    val captureBuilder = AudioRecord.Builder()
                        .setAudioSource(capSrc)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(INPUT_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                .setEncoding(capEnc)
                                .build(),
                        )
                        .setBufferSizeInBytes(maxOf(inMin * 2, INPUT_BLOCK * 8 * 4))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        runCatching { captureBuilder.setPrivacySensitive(false) }
                    }
                    val built = captureBuilder.build()
                    check(built.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord 初始化失败" }
                    if (routeTo != null) {
                        val accepted = runCatching { built.setPreferredDevice(routeTo) }.getOrDefault(false)
                        if (!accepted) {
                            core.logNative("[capture-route] setPreferredDevice rejected id=${routeTo.id}; default route retained")
                            runCatching { built.setPreferredDevice(null) }
                        } else {
                            core.logNative("[capture-route] preferred input accepted id=${routeTo.id} name=${routeTo.productName}")
                        }
                    }
                    MicRecord(built)
                }
                // T-130：连着蓝牙时手机麦克风可能被占住、读到的全是零；占住过之后再开本地录音都指定手机自己的麦克风。
                val bluetoothMic = BluetoothMicGuard()
                // PR-D3B：输入路由丢失后的受控重建 —— 仍在的用户首选输入 > 内置麦 > 平台默认路由。
                val openRecoveryRecord: () -> MicRecord = {
                    val inputs = runCatching {
                        context.getSystemService(AudioManager::class.java)
                            ?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.toList()
                    }.getOrNull().orEmpty()
                    val pickedId = InputRouteRecoveryPolicy.pickRecoveryInput(
                        inputs.map { InputCandidate(it.id, it.type, it.isSource) },
                        if (bluetoothMic.phoneMicOnly) -1 else selectedCaptureId,
                    )
                    val target = inputs.firstOrNull { it.id == pickedId }
                    core.logNative("[route-recover] 重建采集路由 → ${target?.let { "${it.id}/${it.type}/${it.productName}" } ?: "平台默认"}")
                    openRecordOn(target)
                }
                val openLocalRecord: () -> MicRecord = {
                    if (bluetoothMic.phoneMicOnly) openRecoveryRecord() else openRecordOn(preferredInput)
                }
                val watchedInputIds = java.util.concurrent.atomic.AtomicReference<Set<Int>>(emptySet())
                val noteCaptureRoute: (AudioRecord) -> Unit = { r ->
                    val routed = runCatching { r.routedDevice?.id }.getOrNull()
                    watchedInputIds.set(setOfNotNull(routed, selectedCaptureId.takeIf { it >= 0 }))
                }
                val builtRecord = openLocalRecord()
                rec = builtRecord
                val mic = builtRecord.record
                val capIsFloat = capEnc == AudioFormat.ENCODING_PCM_FLOAT

                val outMin = AudioTrack.getMinBufferSize(
                    OUTPUT_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_FLOAT,
                ).coerceAtLeast(OUTPUT_RATE / 10 * 4)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(OUTPUT_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(outMin * 2, OUTPUT_RATE / 5 * 4))
                    .build()
                check(track.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack 初始化失败" }
                tripleSession.trackGauge.opened(
                    capacity = runCatching { track.bufferCapacityInFrames }.getOrDefault(TrackGauge.UNKNOWN),
                    effective = runCatching { track.bufferSizeInFrames }.getOrDefault(TrackGauge.UNKNOWN),
                    burst = hardwareBurst(context),
                )

                // 【P0-03】先登记到本代 holders（reapAllHolders 才能找到并 stop 它解阻塞）；
                // 发布到共享 recorder/player 推迟到 startRecording() 之后的二次 owner 检查（PR-D3B）。
                synchronized(stateLock) {
                    val h = holders.getOrPut(sid) { Holder() }
                    h.rec = rec
                    h.track = track
                }
                val input = FloatArray(INPUT_BLOCK)
                // 【v232】[e4-route] 移到 rec.startRecording() 之后（见下方）。
                // 旧位置在 startRecording() 之前，routedDevice 必然为 null，
                // 于是这条唯一能证明"到底用了哪个麦克风"的日志一直是空的。
                var gainProbe = 0
                // 【v0.3.7】贴顶统计累加器 + 诊断打点计数（见 ①read 处）
                var clipAccum = 0L
                var clipTotal = 0L
                var dbgCount = 0
                // 【v231】采集侧语音活动判定的打点计数（见 [vad]）
                var vaCount = 0
                // 机架自动体检状态（本会话内有效）
                var rackBadCount = 0
                var rackBypassed = false
                // 降噪按设置备好，后台预热过的话这里只是确认一遍。轻度降噪总是建好：说话中途换档不用重开变声，AI 没跑起来时也由它顶上。
                AudioMixBus.tailGate.enabled = core.tailGateEnabled()
                val denoise = timeline.step("降噪") { core.prepareDenoise() }
                var rnn: RNNoiseDenoiser? = null
                if (RNNoiseDenoiser.load()) {
                    val d = RNNoiseDenoiser()
                    if (d.create()) {
                        rnn = d
                        rnnRef = java.lang.ref.WeakReference(d)
                    } else {
                        onStatus("轻度降噪创建失败，本次不启用")
                    }
                }
                if (denoise != DenoiseLevel.OFF) onStatus(if (denoise == DenoiseLevel.AI) "AI 降噪已启用" else "轻度降噪已启用")
                val rnnOut = FloatArray(INPUT_BLOCK + 480)
                // WhaleVC 自研 DSP 机架：开启时建引擎，麦克风先过机架再进 RVC
                // 【声学 B1】本次会话是否前后级拆分：先定下来，前级配置与后级引擎都按它来。
                EchidnaRack.splitStages = core.prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_POST_RACK, true)
                val rackJson = core.rackJsonSafe()
                var rack: EchidnaRack? = null
                AudioTimelineTelemetry.shared.updateRackSummary { "没建起来，这一次不加工" }
                // Keep a transparent native rack alive even when disabled at session start,
                // so enable/disable and slider changes need no stop/restart or allocation on RT.
                if (EchidnaRack.load()) {
                    if (EchidnaRack.ensureEngine(INPUT_RATE, 1, rackJson)) {
                        rack = EchidnaRack
                        // 后级只在合成线程上处理变声后的输出；建失败时照常运行（后级原样直通）。
                        // T-205：能在播放线程上跑就在那边跑，一段声音只在一处加工；建不起来或上次跟不上就用旧位置。
                        val stage = when (
                            com.rvc.app.rack.RackPlacement.choose(
                                split = EchidnaRack.splitStages,
                                wanted = core.prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_RACK_PLAYBACK, true),
                                overloaded = core.prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_RACK_OVERLOADED, false),
                            )
                        ) {
                            com.rvc.app.rack.RackPlacement.PLAYBACK -> com.rvc.app.rack.RackStage.open(OUTPUT_RATE, PLAY_BLOCK)
                            else -> null
                        }
                        if (stage != null) {
                            EchidnaRack.clearPostEngine()
                            tripleSession.rack = stage
                        } else if (EchidnaRack.splitStages && !EchidnaRack.ensurePostEngine(OUTPUT_RATE, core.rackPostJsonSafe())) {
                            core.logNative("[rack] 后级机架创建失败，本次后级直通")
                        }
                        // 只动了变声后的那一级，麦克风那一头就不用再收一遍。
                        var micSent: String? = rackJson
                        com.rvc.app.rack.LiveRack.attach(
                            tripleSession, stage,
                            others = {
                                val mic = EchidnaRack.captureJson(it)
                                if (mic != micSent) tripleSession.rackConfig.offer(mic)
                                micSent = mic
                                if (stage == null && EchidnaRack.splitStages) EchidnaRack.requestPostConfiguration(it.toPostJson())
                            },
                        ) { EchidnaRack.fromPreferences(core.prefs) }
                        val where = when {
                            stage != null -> null
                            EchidnaRack.splitStages -> "跟着合成走，一次一整段"
                            else -> "不分级，全部在变声前"
                        }
                        AudioTimelineTelemetry.shared.updateRackSummary { where ?: stage?.describe().orEmpty() }
                        onStatus("实时机架就绪（参数可无缝更新）")
                    } else {
                        onStatus("机架引擎创建失败，本次不启用机架")
                    }
                }
                val rackOut = FloatArray(INPUT_BLOCK)
                mic.startRecording()
                // PR-D3B 二次 owner 检查：只在自己仍是 owner 且未请求停止时才发布共享 recorder/player
                // （与 begin/abandon 同一把锁，检查与发布之间 owner 不会变）。否则旧 worker 迟到走到这里，
                // 会把**新会话**正在用的 recorder/player 覆盖成自己的，导致 stop() 停错对象、新会话被静音。
                val recToPublish = builtRecord
                val trackToPublish = track
                if (!PreviewSession.publishIfOwner(sid) {
                        synchronized(stateLock) {
                            recorder = recToPublish
                            player = trackToPublish
                        }
                    }
                ) {
                    throw PreviewSupersededException("AudioRecord.startRecording")
                }
                noteCaptureRoute(mic)

                // ============ 【v0.3.7 关键修复：禁用系统音频后处理 ============】
                // 用户症状："咿咿呀呀 / 机械声 / 说话大了才听得见"
                //
                // 根因之一（真机日志实测）：
                //   [gain] 收到 x48 rms=0.38758 pk=0.90000
                //   rms/pk = 0.43 —— 正常语音应该是 0.10~0.15。
                //   这个比值说明信号大部分时间**贴着天花板**，已经接近方波。
                //
                // 为什么会这样：VOICE_RECOGNITION 这个 AudioSource 在多数机型上
                // 会强制启用系统级 AGC（自动增益）+ NS（降噪）+ AEC（回声消除）。
                // 系统 AGC 为了"让远端听清"，会把小声段猛推到接近满幅，
                // 结果就是：安静处被放大成噪声、说话处被压成方波。
                // 后面接 RVC 时，模型拿到的是**已经不是自然语音**的信号，
                // 只能自己脑补 → 用户听到的就是"我说话他说别的"。
                //
                // 修法：拿到 AudioRecord 后立即关掉这三项。
                // 必须在 startRecording() 之后、read() 之前调用才生效。
                // 关掉后拿到的是麦克风原始信号，RVC 的输入才和训练分布一致。
                //
                // 【v234 关键修正：外放时**必须保留 AEC**】
                // 真机事故（2026-11-16 22:05，v233）：
                //   [e4-route] rec_dev=15/2410DPN6CC/bottom  track_dev=2/2410DPN6CC/
                //   15 = AUDIO_DEVICE_IN_BUILTIN_MIC（底部麦克风）
                //    2 = AUDIO_DEVICE_OUT_SPEAKER（外放）
                // 采集与播放走的是"同一台手机的底部麦克风 + 外放"。
                // 结果采集波形（in_raw_*.f32）在 0.28s（引擎开始出声）瞬间从 0
                // 跳到 rms 0.245，之后全程恒定 0.29~0.34、无一帧静音、
                // 平坦度 0.750、峰度 2.65 —— 这不是说话，是**自激回灌**：
                //   引擎输出 → 外放 → 底部麦克风 → 再进引擎 → 再输出 → …
                // 而这段代码恰好把所有 AEC（回声消除）关掉了，回流没有任何抑制。
                //
                // 所以策略改为按路由决定：
                //   · 输出是外放/听筒（会在物理上回到麦克风）→ **保留 AEC**
                //   · 输出是耳机/蓝牙（物理隔离）→ 关掉 AEC 拿原始信号
                // NS/AGC 仍然一律关（它们会改变语音的自然动态，hurt RVC 输入）。
                val outDevType = runCatching { track.routedDevice?.type ?: -1 }.getOrDefault(-1)
                val speakerLike = outDevType == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
                    outDevType == android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                runCatching {
                    if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                        aec = android.media.audiofx.AcousticEchoCanceler.create(mic.audioSessionId)
                        // 外放时必须开着，否则自己的声音会被录回来形成自激
                        aec?.enabled = speakerLike
                    }
                    if (android.media.audiofx.NoiseSuppressor.isAvailable()) {
                        ns = android.media.audiofx.NoiseSuppressor.create(mic.audioSessionId)
                        ns?.enabled = false
                    }
                    if (android.media.audiofx.AutomaticGainControl.isAvailable()) {
                        agc = android.media.audiofx.AutomaticGainControl.create(mic.audioSessionId)
                        agc?.enabled = false
                    }
                    onStatus(
                        if (speakerLike)
                            "输出走外放 → 已启用回声消除（防止自己的声音被录回来）"
                        else
                            "输出走耳机 → 已关闭系统 AGC/降噪/回声消除（保留原始麦克风信号）"
                    )
                    core.logNative(
                        "[fx] AEC=${aec?.enabled} NS=${ns?.enabled} AGC=${agc?.enabled} " +
                            "outDev=$outDevType speakerLike=$speakerLike " +
                            "（可用 AEC=${android.media.audiofx.AcousticEchoCanceler.isAvailable()}）"
                    )
                }.onFailure {
                    // 部分厂商 ROM 会拒绝创建，不致命 —— 记录后继续
                    core.logNative("[fx] 设置系统音效失败: ${it.message}")
                }
                val oboeRequested = core.prefs.getBoolean(
                    OboeOutputPolicy.PREFERENCE_KEY,
                    OboeOutputPolicy.DEFAULT_ENABLED,
                )
                val oboePath = tripleSession.oboePath
                oboePath.asked(
                    oboeRequested,
                    OboeOutputPolicy.refusalBefore(
                        oboeRequested,
                        Build.VERSION.SDK_INT,
                        android.media.audiofx.AcousticEchoCanceler.isAvailable(),
                    ),
                )
                if (oboePath.attempted) {
                    val candidate = runCatching {
                        OboeAudioBridge(OUTPUT_RATE, channels = 1, inputEnabled = false)
                    }.getOrNull()
                    if (candidate == null) {
                        oboePath.tried(OboeStop.BRIDGE)
                    } else {
                        candidate.setOutputMuted(true)
                        val echoControlActive = runCatching {
                            aec?.enabled = true
                            aec?.enabled == true
                        }.getOrDefault(false)
                        val started = echoControlActive && candidate.isAvailable() && candidate.start(
                            exclusive = core.prefs.getBoolean(
                                OboeOutputPolicy.EXCLUSIVE_KEY,
                                OboeOutputPolicy.EXCLUSIVE_DEFAULT,
                            ),
                        )
                        val refusal = OboeOutputPolicy.refusalAfter(
                            available = candidate.isAvailable(),
                            started = started,
                            echoControlActive = echoControlActive,
                        )
                        oboePath.tried(refusal)
                        if (refusal == null) {
                            oboeBridge = candidate
                            core.logNative("[oboe] opted-in output-only AAudio active; capture remains AudioRecord")
                            onStatus("Oboe 输出实验已启用；麦克风仍走原 AudioRecord")
                        } else {
                            candidate.close()
                            runCatching { aec?.enabled = speakerLike }
                            core.logNative("[oboe] not used: $refusal; keeping AudioTrack")
                        }
                    }
                }
                // T-196：出声之前先问清楚是耳机还是外放，外放先不出声。
                Earback.checkNow()
                localOutputSafety = LocalAudioOutputMonitor(context) { safetyMuted ->
                    if (PreviewSession.isOwner(sid) && !PreviewSession.isStopped(sid)) {
                        // 这里多半在主线程：只改标记，不碰声卡。播放线程写完手上这一块，就照它调音量、静音；声卡卡着时要等它让开。
                        tripleSession.localOutputMuted = safetyMuted
                        core.logNative("[local-output] safetyMuted=$safetyMuted effectiveMuted=${safetyMuted || muteLocalPlayback} session=$sid")
                    }
                }
                tripleSession.localOutputMuted = localOutputSafety!!.start()
                val initialEffectiveMuted = tripleSession.localOutputMuted || muteLocalPlayback
                runCatching { track.setVolume(if (initialEffectiveMuted) 0f else localOutputGain()) }
                oboeBridge?.setOutputMuted(initialEffectiveMuted)
                // AudioTrack.play() is started in rvc-playback right after startup pre-roll fills
                // OutputSpscRing, preventing ~30 dry-run startup underruns before the first RVC block arrives.
                // 【v232 / E4-1】记录采集与播放实际路由到的设备。
                // 必须在 rec.startRecording() **之后**读 —— 启动前 routedDevice 为 null。
                // 这是判断"到底用了哪个麦克风 / 是否回灌"的唯一可信证据。
                var recRouteDesc = "unknown"
                var playRouteDesc = "unknown"
                runCatching {
                    val rd = mic.routedDevice
                    val td = track.routedDevice
                    recRouteDesc = "${rd?.type}/${rd?.productName}/${rd?.address}"
                    playRouteDesc = "${td?.type}/${td?.productName}/${td?.address}"
                    core.logNative(
                        "[e4-route] rec_dev=$recRouteDesc " +
                            "track_dev=$playRouteDesc " +
                            "src=$capSrc name=${sourceName(capSrc)}"
                    )
                }
                val engine = nativeEngine!!
                tripleSession.hopSamples = tier.blockSamples
                val seat = com.rvc.app.nativeengine.EngineHandover(engine, object : com.rvc.app.nativeengine.EngineHandover.Ops<NativeRvcEngine> {
                    private var dir = selectedRoleDir
                    private var voice = com.rvc.app.nativeengine.LiveVoiceParams.from(config)
                    private var f0 = f0Plan

                    override fun prepare(): Boolean {
                        val saving = NativeEngineConfig.Tier.POWER_SAVE
                        val role = com.rvc.app.nativeengine.StreamQdqRole.open((tripleSession.seat?.current ?: engine).voiceNow().first)
                        val ready = com.rvc.app.pthimport.TierGraph.ensure(context, role, saving)
                        return EngineStartFailure.tierPreflight(ready.generatorFrames(ready.generatorFor(saving)), saving) == null
                    }

                    override fun onAir(engine: NativeRvcEngine?) = tripleSession.outlet.admit(engine?.let { tripleSession.exits[it] })

                    override fun retire(engine: NativeRvcEngine): Boolean {
                        val (nowDir, nowVoice) = engine.voiceNow()
                        dir = nowDir
                        voice = nowVoice
                        f0 = engine.pitchPlanNow()
                        engine.stop(silent = true)
                        return tripleSession.exits[engine]?.await(RETIRE_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) ?: true
                    }

                    override fun create(lighter: Boolean): NativeRvcEngine = engineFor(
                        config.copy(
                            roleDir = dir, tier = if (lighter) NativeEngineConfig.Tier.POWER_SAVE else tier,
                            roleRange = com.rvc.app.audio.PitchRangeSession.forRole(dir),
                        ).with(voice).withPitch(f0),
                        com.rvc.app.nativeengine.StartTimeline(),
                    )

                    override fun start(engine: NativeRvcEngine) = engine.start()
                    override fun abort(engine: NativeRvcEngine) = engine.stop(silent = true)

                    override fun adopted(engine: NativeRvcEngine, lighter: Boolean) {
                        if (!PreviewSession.publishIfOwner(sid) { activeNativeEngine = engine }) return
                        engine.onThermalStatus(tripleSession.thermalStatus)
                        com.rvc.app.audio.PitchRangeSession.forRole(dir)?.let(engine::updateRoleRange)
                        AudioTimelineTelemetry.shared.updateSessionTier(if (lighter) NativeEngineConfig.Tier.POWER_SAVE else tier)
                        if (!lighter) reliefLog.undone(com.rvc.app.nativeengine.Relief.POWER_SAVE)
                        core.logNative("[relief] 已接上新引擎 lighter=$lighter，拒收旧引擎迟到的 ${tripleSession.outlet.refused} 段")
                        strain?.switched(lighter)
                    }

                    override fun kept() {
                        reliefLog.undone(com.rvc.app.nativeengine.Relief.POWER_SAVE)
                        core.logNative("[relief] 备不出省电档要用的模型，继续用原来那一档")
                        strain?.switched(false)
                    }

                    override fun stuck() {
                        reliefLog.undone(com.rvc.app.nativeengine.Relief.POWER_SAVE)
                        core.logNative("[relief] 等了 ${RETIRE_WAIT_MS / 1000} 秒旧引擎还没退干净，不再开新的，继续送静音")
                        strain?.stuck()
                    }

                    override fun failed(error: Throwable) {
                        failed.set(true)
                        signalTripleFatal(tripleSession, error, onStatus, "试听失败")
                    }
                }) { work ->
                    Thread({
                        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                        work()
                    }, "rvc-engine-switch").apply { isDaemon = true }.start()
                }
                tripleSession.seat = seat
                runCatching {
                    val onlineCoresDesc = CpuTopology.describe(CpuTopology.readOnlineCores())
                    AudioTimelineTelemetry.shared.beginSession(
                        AudioTimelineTelemetry.SessionMeta(
                            startedAtMs = System.currentTimeMillis(),
                            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                            soc = runCatching { RoleManager.effectiveSoc() }.getOrDefault(""),
                            sdkInt = Build.VERSION.SDK_INT,
                            onlineCoresDesc = onlineCoresDesc,
                            workerCpuIds = engine.workerCpuIdsSnapshot().toString(),
                            ortFeatAffinity = engine.ortFeatAffinitySnapshot(),
                            ortSynAffinity = engine.ortSynAffinitySnapshot(),
                            tierName = tier.name,
                            blockMs = tier.blockMs,
                            backend = engine.backendInUse,
                            f0Backend = engine.f0BackendName(),
                            effFeatThreads = engine.effFeatThreadsSnapshot(),
                            effSynThreads = engine.effSynThreadsSnapshot(),
                            serial = engine.serialModeSnapshot(),
                            spliceMode = splice.name,
                            captureSource = "${sourceName(capSrc)}($capSrc)",
                            captureEncoding = if (capIsFloat) "FLOAT" else "PCM16",
                            captureDevice = recRouteDesc,
                            playbackDevice = playRouteDesc,
                            oboeRequested = oboeRequested,
                            oboeActive = oboeBridge != null,
                            adpfActive = adpfActive,
                            aecEnabled = runCatching { aec?.enabled }.getOrNull(),
                            nsEnabled = runCatching { ns?.enabled }.getOrNull(),
                            agcEnabled = runCatching { agc?.enabled }.getOrNull(),
                            rackReady = rack != null,
                            vadEnabled = AudioMixBus.vad.enabled,
                            earbackEnabled = !muteLocalPlayback,
                            injectMode = VirtualMicEngine.currentMode.name,
                            injectRunning = VirtualMicEngine.isRunning(),
                        ),
                    )
                }
                onStatus("原生 48 kHz 角色试听已启动（${tier.blockMs} ms hop）")

                // M3 零输出熔断在 runTriplePipeline 按 engineProduced 的单调计数追踪。
                // 输入全零熔断与回灌检测也在 capture 子线程中实现；这里不保留 Python 单线程死变量。
                // M3 production path: native inference on the dedicated SPSC pipeline.
                // PR-D3B：输入设备移除监听（蓝牙 / 有线耳机 / USB 麦拔出）。回调在主线程，只做防抖登记；
                // 真正的重建由 capture 线程按 InputRouteRecoveryPolicy 受控执行。
                // 与输出侧“耳机拔出变吵”静音广播（LocalAudioOutputMonitor）完全解耦。
                val routeRecovery = InputRouteRecoveryPolicy()
                val callback = object : android.media.AudioDeviceCallback() {
                    // 注册时系统会先把已经连着的设备整个报一遍，开变声之前就连上的蓝牙也算数。
                    override fun onAudioDevicesAdded(addedDevices: Array<out android.media.AudioDeviceInfo>?) {
                        bluetoothMic.onDevicesAdded(addedDevices.orEmpty().map { InputCandidate(it.id, it.type, it.isSource) })
                    }

                    override fun onAudioDevicesRemoved(removedDevices: Array<out android.media.AudioDeviceInfo>?) {
                        val removed = removedDevices.orEmpty().map { InputCandidate(it.id, it.type, it.isSource) }
                        bluetoothMic.onDevicesRemoved(removed)
                        if (tripleSession.stopping || !PreviewSession.isOwner(sid) || PreviewSession.isStopped(sid)) return
                        if (routeRecovery.onInputDevicesRemoved(removed, watchedInputIds.get(), SystemClock.elapsedRealtime())) {
                            runCatching { core.logNative("[route-recover] 输入设备已移除：${removed.filter { it.isSource }.joinToString { "${it.id}/${it.type}" }}，${InputRouteRecoveryPolicy.DEBOUNCE_MS}ms 防抖后重建采集") }
                        }
                    }
                }
                val am = context.getSystemService(AudioManager::class.java)
                if (am != null && runCatching { am.registerAudioDeviceCallback(callback, null) }.isSuccess) {
                    routeAudioManager = am
                    routeCallback = callback
                }
                com.rvc.app.ownvoice.OwnerGate.desk(context).attach(tripleSession.gate)
                runTriplePipeline(
                    tripleSession, sid, rec, capSrc, openLocalRecord, track, oboeBridge, capIsFloat, rnn, rack,
                    core, context, onStatus, seat, failed,
                    routeRecovery, openRecoveryRecord, noteCaptureRoute, bluetoothMic,
                )
            } catch (t: Throwable) {
                failed.set(true)
                if (t is PreviewSupersededException) {
                    // 会话已被取代 / 已停止：只就地释放本地资源，不向用户报“试听失败”。
                    runCatching { core.logNative("[d3b] ${t.message}，本地资源就地释放（session=$sid）") }
                } else {
                    Log.e(TAG, "preview failed", t)
                    onStatus("试听失败：${t.message ?: t.javaClass.simpleName}")
                }
            } finally {
                // PR-D3B：先严格注销输入路由监听，之后才释放 AudioRecord。
                routeCallback?.let { cb -> runCatching { routeAudioManager?.unregisterAudioDeviceCallback(cb) } }
                routeCallback = null
                thermalWatch?.close()
                tripleSession?.let { com.rvc.app.ownvoice.OwnerGate.desk(context).detach(it.gate) }
                runCatching { localOutputSafety?.close() }
                // 【v0.6.0 阶段 2】先停子线程并**有上限 join**，确认它们不再读 rec /
                // 调 rnn·rack / 写 track·writeRvcOutput，之后才释放这些资源。
                var captureGroupHandedOff = false
                var playbackHandedOff = false
                // Stop inference executors and close their owned model sessions before releasing audio IO.
                val seated = tripleSession.seat
                val lastEngine = if (seated != null) seated.close() else nativeEngine
                runCatching { lastEngine?.stop(silent = failed.get()) }
                // 中途换过引擎的话，留在外面的可能是这一代里的任意一台。
                if (activeNativeEngine?.let(tripleSession.exits::containsKey) == true) activeNativeEngine = null
                tripleSession?.let { sess ->
                    sess.stopping = true
                    val activeRec = synchronized(stateLock) { holders[sid]?.rec }
                    activeRec?.stop()
                    // pause() unblocks a blocking track.write(); flush()/release() stay in the
                    // playback handoff closure so they never race a live child.
                    runCatching { track?.pause() }
                    sess.interruptAndUnpark()
                    for (t2 in listOf(sess.captureThread, sess.playbackThread)) {
                        if (t2 != null && t2 !== Thread.currentThread()) runCatching { t2.join(1500) }
                    }
                    // T-205：播放线程停下以后才拆后级；真没停下来，它手里的那一块做完再拆。
                    com.rvc.app.rack.LiveRack.detach(sess)
                    sess.rack?.close()
                    val captureAlive = sess.captureThread?.isAlive == true
                    val playbackAlive = sess.playbackThread?.isAlive == true
                    // A timed-out child keeps sole ownership of its resource group and releases it on exit.
                    captureGroupHandedOff = captureAlive
                    playbackHandedOff = playbackAlive
                    synchronized(stateLock) {
                        if (activeThreading === sess) activeThreading = null
                    }
                }
                // ============ 【P0-03】资源释放顺序 ============
                // 先释放"只属于本线程"的东西（adpf/aec/ns/agc/rnn/rack），
                // 再碰共享字段 recorder/player —— 并且必须校验代际。
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { agc?.release() }
                if (tripleSession != null) {
                    val sess = tripleSession
                    val captureClose = sess.captureHandoff
                    if (captureClose != null) {
                        if (captureGroupHandedOff) handoffAfterJoinTimedOut(true, captureClose)
                        else captureClose.closeByParent()
                    } else {
                        rec?.close()
                        runCatching { rnnRef?.get()?.destroy() }
                        releaseGlobalCaptureResources(sid)
                        runCatching { oboeBridge?.close() }
                    }
                    val playbackClose = sess.playbackHandoff
                    if (playbackClose != null) {
                        if (playbackHandedOff) handoffAfterJoinTimedOut(true, playbackClose)
                        else playbackClose.closeByParent()
                    } else {
                        runCatching { track?.pause() }; runCatching { track?.flush() }; runCatching { track?.release() }
                        runCatching { oboeBridge?.close() }
                    }
                } else {
                    rec?.close()
                    runCatching { track?.pause() }
                    runCatching { track?.flush() }
                    runCatching { track?.release() }
                    runCatching { oboeBridge?.close() }
                }
                // 【P0-03】注销本代的句柄登记 —— 否则表会随着启停次数一直长。
                synchronized(stateLock) {
                    holders.remove(sid)
                    liveWorkers.remove(sid)
                }
                if (tripleSession == null) {
                    runCatching<Unit> { rnnRef?.get()?.destroy() }
                    releaseGlobalCaptureResources(sid)
                }

                // Only the owning generation may clear shared audio handles.
                if (PreviewSession.endIfOwner(sid) {}) {
                    synchronized(stateLock) {
                        recorder = null
                        player = null
                    }
                } else {
                    core.logNative("[native] 旧会话 finally 跳过共享句柄清理（session=$sid 已被取代）")
                }

                // 让位 + 标记退出。顺序：
                //   ① abandon(sid) —— 只有仍是 owner 才真的清 ownerSession
                //   ② exitedSession 记录"这一代已经走完 finally"
                //   ③ running 仅当自己是 owner 时才置 false
                PreviewSession.abandon(sid)
                exitedSession = sid
                if (PreviewSession.ownerSession == 0 || PreviewSession.ownerSession == sid) {
                    running = false
                    adpfActive = false
                }
                WhaleVcTileService.requestSync(context)
            }
        }, "rvc-app-preview")
        synchronized(stateLock) {
            worker = th
            liveWorkers[sid] = th
        }
        // 【P0-03】start() 失败必须回滚，否则 running 永久为 true：
        //   ① Thread.start() 抛 OutOfMemoryError（线程数耗尽）
        //   ② 极限情况下 SecurityException
        // 之后用户每次点"开启"都会在 `if (running) return` 被静默吞掉，
        // 界面毫无反应 —— 这正是"点了没反应、重启 App 才好"的经典成因。
        try {
            th.start()
        } catch (t: Throwable) {
            synchronized(stateLock) {
                if (worker === th) worker = null
                session = 0
                running = false
            }
            PreviewSession.abandon(sid)
            runCatching { core.logNative("[p0-03] worker 启动失败，已回滚: ${t.message}") }
            onStatus("试听启动失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * M3 三线程 SPSC 管线，采集/推理/播放各司其职，生产默认启用。
     *
     * 线程职责严格分离：
     *   · rvc-capture(-19)：只读 AudioRecord（或在 Shizuku 注入态切换为 shell 并发麦）、跑 RNNoise/机架、投递 inputRing；不写播放设备。
     *   · 本函数线程：唯一消费 inputRing 并聚齐 native hop，再调用 submitHop。
     *   · rvc-playback(-19)：唯一调用 track.write 与 VirtualMicEngine.writeRvcOutput 的线程，
     *                        保持 RvcResampler / InjectComfortNoise / sinkStream 的单写者状态。
     */
    private fun runTriplePipeline(
        sess: ThreadingSession,
        sid: Int,
        rec: MicRecord,
        capSrc: Int,
        openLocalRecord: () -> MicRecord,
        track: AudioTrack,
        oboeBridge: OboeAudioBridge?,
        capIsFloat: Boolean,
        rnn: RNNoiseDenoiser?,
        rack: EchidnaRack?,
        core: RvcCore,
        context: Context,
        onStatus: (String) -> Unit,
        seat: com.rvc.app.nativeengine.EngineHandover<NativeRvcEngine>,
        failed: java.util.concurrent.atomic.AtomicBoolean,
        routeRecovery: InputRouteRecoveryPolicy,
        openRecoveryRecord: () -> MicRecord,
        noteCaptureRoute: (AudioRecord) -> Unit,
        bluetoothMic: BluetoothMicGuard,
    ) {
        sess.inputRate = INPUT_RATE
        sess.outputRate = OUTPUT_RATE
        val activeLocalRecRef = java.util.concurrent.atomic.AtomicReference<MicRecord?>(rec)
        // 路由重建后为新 AudioRecord 重新挂的回声消除（原 AEC 绑定在旧 audioSessionId 上）。
        val rebuiltAec = java.util.concurrent.atomic.AtomicReference<android.media.audiofx.AcousticEchoCanceler?>(null)
        val shellPullBytes = ByteArray(INPUT_BLOCK * 2)
        // B06：shell 并发麦的同步 Binder 拉取在独立读取线程上做（每会话一个，懒启动），采集线程只取现成数据。
        val shellReader = ShellMicReader(
            pull = { token, dst, scratch, max -> WhaleShizukuLauncher.pullShellMic(token, dst, scratch, max) },
            scratch = shellPullBytes,
            // 读取线程只等 Binder 回复、不是实时采集线程：用 AUDIO（-16），URGENT_AUDIO 仍只留给采集 / 播放两条实时线程。
            onReaderThreadStart = { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) },
        )
        fun shellSessionAlive(): Boolean = !sess.stopping && PreviewSession.isOwner(sid) && !PreviewSession.isStopped(sid)
        // 复审 #3：shell 麦远端启停、本地录音的停止 / 重开都在控制线程上做，采集线程只投递请求、交换录音快照。
        val shellControl = ShellMicControl(
            reader = shellReader,
            ops = object : ShellMicControl.Ops<MicRecord> {
                override fun start(): ShellMicControl.StartResult {
                    val r = WhaleShizukuLauncher.startShellMic(capSrc, INPUT_RATE)
                    return ShellMicControl.StartResult(r.sessionToken, r.effectiveSource, r.a11yActive, r.error)
                }
                override fun stop(token: Long) = WhaleShizukuLauncher.stopShellMic(token)
                override fun sessionAlive(): Boolean = shellSessionAlive()
                override fun openLocal(): MicRecord? {
                    val r = openLocalRecord()
                    val started = runCatching {
                        r.record.startRecording()
                        r.record.recordingState == AudioRecord.RECORDSTATE_RECORDING
                    }
                    if (started.getOrDefault(false)) return r
                    // 没录起来的也要放掉，再把原因交出去写日志。
                    r.close()
                    started.getOrThrow()
                    return null
                }
                override fun publishLocal(r: MicRecord): Boolean = synchronized(stateLock) {
                    if (!shellSessionAlive()) {
                        false
                    } else {
                        activeLocalRecRef.set(r)
                        holders[sid]?.rec = r
                        recorder = r
                        true
                    }
                }
                override fun releaseLocal(r: MicRecord) {
                    synchronized(stateLock) {
                        if (holders[sid]?.rec === r) holders[sid]?.rec = null
                        if (recorder === r) recorder = null
                    }
                    r.close()
                }
                override fun log(msg: String) { runCatching { core.logNative(msg) } }
            },
            onControlThreadStart = { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) },
        )
        val captureClose = DelayedCloseHandoff {
            // 本会话私有：本地 AudioRecord、按 token 代际门控的 shell 并发麦、RNNoise 实例、重建后的 AEC。
            // B06 / 复审 #3：读取 / 控制线程可能还阻塞在远端调用里——只撤销代际、置关闭，不等待；
            // 仍持有的 shell token 由控制线程在远端调用返回后按本会话 token 停一次（shellControl.ownedToken）。
            shellControl.shutdown()
            activeLocalRecRef.getAndSet(null)?.close()
            runCatching { rebuiltAec.getAndSet(null)?.release() }
            runCatching { rnn?.destroy() }
            // PR-D3B：进程级全局（EchidnaRack / DPDF）只在本会话仍是 owner 时释放；
            // 超时移交后迟到退出的旧 capture 子线程不会再砸掉新会话的机架与降噪状态。
            releaseGlobalCaptureResources(sid)
        }
        val playbackClose = DelayedCloseHandoff {
            runCatching { oboeBridge?.close() }
            runCatching { track.pause() }; runCatching { track.flush() }; runCatching { track.release() }
        }
        val readPolicy = CaptureReadPolicy(
            park = { java.util.concurrent.locks.LockSupport.parkNanos(it) },
            fail = { reason ->
                failed.set(true)
                signalTripleFatal(sess, IllegalStateException(reason), onStatus, "采集失败")
            },
        )
        sess.captureHandoff = captureClose
        sess.playbackHandoff = playbackClose
        AudioMixBus.resetDpdf()
        val captureBuf = FloatArray(INPUT_BLOCK)
        val inferBuf = FloatArray(INPUT_BLOCK)
        val pcm16 = ShortArray(INPUT_BLOCK)
        val rawCopy = FloatArray(INPUT_BLOCK)
        val gtcrnOut = FloatArray(INPUT_BLOCK)
        val rnnOut = FloatArray(INPUT_BLOCK + 480)
        val rackOut = FloatArray(INPUT_BLOCK + 480)
        val rackPeaks = FloatArray(2)
        val playBuf = FloatArray(PLAY_BLOCK)
        val localPlaybackBuf = FloatArray(PLAY_BLOCK)
        // T-117：最近 10 秒成品的写端（缓冲进程内只分配一次，这里不在实时线程）；回听期间由 replayHold 暂停收音。
        val replayWriter = LiveReplay.shelf.ring.openWriter()
        val replayHold = LiveReplay.hold
        val STARVE_LIMIT = 250
        val SILENT_LIMIT = InputDeadFuse.DEFAULT_LIMIT_BLOCKS
        val capture = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            // 只统计「同一代注入开着」期间的连续全零（注入关闭 / 重建期间被系统静音的全零不计）。
            val inputDeadFuse = InputDeadFuse(SILENT_LIMIT)
            val freeze = FreezeWatch()
            // T-220：录到的每个样本都有号，变声出来的每一段才查得到是哪一刻说的。
            val captured = com.rvc.app.ownvoice.CaptureClock()
            val rnnHeld = com.rvc.app.ownvoice.HeldBack()
            var echoScore = 0
            var echoWarned = false
            var rackBad = 0
            var rackBypassed = false
            // 轻度降噪停用期间（换成 AI 或关掉），里面停着切换前的几十毫秒旧声音，再用之前要清掉。
            var rnnStale = false
            AudioMixBus.aiDenoiseLoad.reset()
            var usingShellMic = false
            var heardFrom: Any? = null
            var lastShellMicFailMs = 0L
            // 「通话」录音源自带降噪，安静时本来就会给出全零，不能当成麦克风被占。
            val localNoiseGated = capSrc == android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION
            bluetoothMic.onInputOpened(noiseGated = localNoiseGated)
            // B06：shell 代际（读取线程按它拒收迟到包）；pending = 已启动 shell 麦、等首个有效包再交接。
            var shellGen = 0L
            var shellPending = false
            var shellPendingSinceMs = 0L
            var shellStartedA11y = false
            var shellStartedSource = capSrc
            // 复审 #3：已向控制线程请求启动、还没拿到结果（期间不重复请求）。
            var shellStartRequested = false
            var seenShellStartSeq = shellControl.startSeq

            // 放弃 / 回退 shell 麦：当场撤销代际（迟到包作废），远端 stop 交控制线程，token 只停一次。
            // reopenLocal = 同时请求控制线程重开本地录音（先于远端 stop 执行）；返回是否已排队。
            fun dropShellMic(reopenLocal: Boolean = false): Boolean {
                val queued = shellControl.drop(reopenLocal)
                shellGen = 0L
                shellPending = false
                return queued
            }

            // 离开 shell 麦、回到本地录音。复审 #3：本地录音由控制线程重开并 owner 校验发布，优先于远端 stop，不等远端返回；
            // 采集线程在结果出来前不读本地、不触发路由重建。控制线程不可用时交给路由重建兜底。
            fun backToLocalMic() {
                usingShellMic = false
                val needLocal = activeLocalRecRef.get() == null
                if (!dropShellMic(reopenLocal = needLocal) && needLocal) {
                    routeRecovery.onRecorderLost(SystemClock.elapsedRealtime())
                }
                bluetoothMic.onInputOpened(noiseGated = localNoiseGated)
                if (!shellSessionAlive()) return
                AudioTimelineTelemetry.shared.updateSessionRuntimeFlags(
                    captureSource = "${sourceName(capSrc)}($capSrc)",
                    injectMode = VirtualMicEngine.currentMode.name,
                    injectRunning = VirtualMicEngine.isRunning(),
                )
            }

            // PR-D3B：输入路由丢失后的受控重建。只在本 capture 线程执行（单写者）；
            // 返回 false = 会话已失效，调用方退出循环。新句柄与 begin/abandon 同锁做 owner CAS 后才发布。
            fun rebuildLocalRecord(): Boolean {
                val old = activeLocalRecRef.getAndSet(null)
                synchronized(stateLock) {
                    holders[sid]?.rec = null
                    if (old != null && recorder === old) recorder = null
                }
                old?.close()
                runCatching { rebuiltAec.getAndSet(null)?.release() }
                if (sess.stopping || !PreviewSession.isOwner(sid) || PreviewSession.isStopped(sid)) return false
                var reopened: MicRecord? = null
                val started = runCatching {
                    val r = openRecoveryRecord()
                    reopened = r
                    r.record.startRecording()
                    r.record.recordingState == AudioRecord.RECORDSTATE_RECORDING
                }.onFailure { runCatching { core.logNative("[route-recover] 重建失败：${it.message}") } }.getOrDefault(false)
                val fresh = reopened
                if (!started || fresh == null) {
                    fresh?.close()
                    routeRecovery.onRebuildFailed(SystemClock.elapsedRealtime())
                    return true
                }
                val published = PreviewSession.publishIfOwner(sid) {
                    synchronized(stateLock) {
                        if (!sess.stopping) {
                            activeLocalRecRef.set(fresh)
                            holders[sid]?.rec = fresh
                            recorder = fresh
                        }
                        Unit
                    }
                } && activeLocalRecRef.get() === fresh
                if (!published) {
                    fresh.close()
                    return false
                }
                routeRecovery.onRebuildSucceeded()
                noteCaptureRoute(fresh.record)
                bluetoothMic.onInputOpened(noiseGated = localNoiseGated)
                // 原 AEC 绑定在旧 audioSessionId 上。输出若已落到外放 / 听筒（例如蓝牙耳机断开），
                // 新录音会话必须重新挂上回声消除，否则外放声音会被录回形成自激。
                val outType = runCatching { track.routedDevice?.type ?: -1 }.getOrDefault(-1)
                val speakerLike = outType == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
                    outType == android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                runCatching {
                    if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                        val aec = android.media.audiofx.AcousticEchoCanceler.create(fresh.record.audioSessionId)
                        aec?.enabled = speakerLike
                        rebuiltAec.set(aec)
                    }
                }
                val rd = runCatching { fresh.record.routedDevice }.getOrNull()
                runCatching { core.logNative("[route-recover] 本地采集已重建：rec_dev=${rd?.type}/${rd?.productName} AEC=$speakerLike") }
                onStatus(if (bluetoothMic.suspect) BluetoothMicGuard.RETAKE_TEXT else "输入设备已变化，已自动切换到可用麦克风")
                return true
            }

            /** T-198：整个进程刚被系统放开。冻住的那几秒不算远端没回话，也不接着数全零；录音也确实缺了一截。 */
            fun noticeThaw(nowMs: Long) {
                if (freeze.onBeat(nowMs * 1_000_000L) == 0L) return
                shellReader.thawed()
                shellPendingSinceMs = nowMs
                inputDeadFuse.thawed()
                sess.input.tear()
                captured.broke()
            }

            try {
                while (!sess.stopping && PreviewSession.isOwner(sid) && !PreviewSession.isStopped(sid)) {
                    val nowMs = SystemClock.elapsedRealtime()
                    noticeThaw(nowMs)
                    if (ShellMicHandoffPolicy.shouldAttemptShellMic(
                            injectMode = VirtualMicEngine.currentMode,
                            injectRunning = VirtualMicEngine.isRunning(),
                            shizukuBound = WhaleShizukuLauncher.isBoundNoIpc(),
                            usingShellMic = usingShellMic || shellPending || shellStartRequested || !shellControl.idle(),
                            nowMs = nowMs,
                            lastFailedAttemptMs = lastShellMicFailMs,
                        )
                    ) {
                        // 复审 #3：远端 start 在控制线程上做；本地录音照常读，结果出来再接着处理。
                        if (shellControl.requestStart()) shellStartRequested = true else lastShellMicFailMs = nowMs
                    }
                    if (shellStartRequested) {
                        val seq = shellControl.startSeq
                        if (seq != seenShellStartSeq) {
                            seenShellStartSeq = seq
                            shellStartRequested = false
                            val g = shellControl.startedGen
                            if (g > 0L) {
                                // B06：先交给读取线程拉取，本地录音继续；本代样本真正进环了才释放本地 AudioRecord。
                                shellGen = g
                                shellPending = true
                                shellPendingSinceMs = nowMs
                                shellStartedA11y = shellControl.startedA11y
                                shellStartedSource = shellControl.startedSource
                            } else {
                                lastShellMicFailMs = nowMs
                                core.logNative("[shell-mic] 启动失败，维持本地 AudioRecord：${shellControl.startError}")
                            }
                        }
                    }
                    if (shellPending) {
                        val pendingNowMs = SystemClock.elapsedRealtime()
                        // 复审 #1：本代至少一个包已在环里（不是满环被拒的「首包」）才交接。
                        if (shellReader.firstPacketReady(shellGen) && shellReader.hasPacket(shellGen)) {
                            usingShellMic = true
                            shellPending = false
                            bluetoothMic.onInputOpened(
                                noiseGated = shellStartedSource == android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                            )
                            // 只交换录音快照；stop / release 与登记表清理由控制线程做。
                            val oldLocal = activeLocalRecRef.getAndSet(null)
                            if (oldLocal != null && !shellControl.retireLocal(oldLocal)) activeLocalRecRef.set(oldLocal)
                            val shellTag = if (shellStartedA11y) {
                                "SHELL_A11Y_${sourceName(shellStartedSource)}($shellStartedSource)"
                            } else {
                                "SHELL_${sourceName(shellStartedSource)}($shellStartedSource)"
                            }
                            AudioTimelineTelemetry.shared.updateSessionRuntimeFlags(
                                captureSource = shellTag,
                                injectMode = VirtualMicEngine.currentMode.name,
                                injectRunning = true,
                            )
                            core.logNative("[shell-mic] 已切换至 $shellTag token=${shellControl.ownedToken}，本地 AudioRecord 交控制线程释放")
                        } else if (shellReader.remoteError(shellGen) || shellReader.remoteEmptyFallback(shellGen) ||
                            pendingNowMs - shellPendingSinceMs > ShellMicHandoffPolicy.HANDOFF_TIMEOUT_MS
                        ) {
                            dropShellMic()
                            lastShellMicFailMs = pendingNowMs
                            core.logNative("[shell-mic] 未等到首个有效包，放弃交接，继续使用本地 AudioRecord")
                        }
                    }
                    val n = if (usingShellMic) {
                        // B06：只取读取线程攒好的现成包，不发同步 Binder；队空返回 0（不计入远端空回复）。
                        val pulled = shellReader.poll(pcm16, shellGen)
                        val remoteFailed = shellReader.remoteError(shellGen) ||
                            shellReader.replyOverdue(shellGen, ShellMicHandoffPolicy.REPLY_TIMEOUT_NS)
                        if (ShellMicHandoffPolicy.shouldFallbackToLocalMic(
                                usingShellMic = usingShellMic,
                                injectMode = VirtualMicEngine.currentMode,
                                injectRunning = VirtualMicEngine.isRunning(),
                                shizukuBound = WhaleShizukuLauncher.isBoundNoIpc(),
                                pullResult = if (remoteFailed) -1 else pulled,
                                // 复审 #2：本代曾连续 25 次真实空回复即回退，哪怕之后又来了正常包（信号整代有效、只关一次）。
                                consecutiveEmptyPulls = if (shellReader.remoteEmptyFallback(shellGen)) {
                                    ShellMicHandoffPolicy.MAX_CONSECUTIVE_EMPTY_PULLS
                                } else {
                                    shellReader.remoteEmptyStreak(shellGen)
                                },
                            )
                        ) {
                            backToLocalMic()
                            lastShellMicFailMs = SystemClock.elapsedRealtime()
                            if (sess.stopping || !PreviewSession.isOwner(sid) || PreviewSession.isStopped(sid)) break
                            core.logNative("[shell-mic] shell 采集已断开（rc=$pulled err=${shellReader.lastError}），已回退至 App 本地 AudioRecord")
                            continue
                        }
                        if (pulled > 0) for (i in 0 until pulled) captureBuf[i] = pcm16[i] / 32768.0f
                        pulled
                    } else {
                        if (shellControl.localPending) {
                            // 复审 #3：控制线程正在重开本地录音：短暂让出，不读、不判死、不触发路由重建。
                            java.util.concurrent.locks.LockSupport.parkNanos(5_000_000L)
                            continue
                        }
                        // PR-D3B：输入路由丢失 → 防抖后受控重建；连续失败才走 fatal。
                        when (routeRecovery.poll(SystemClock.elapsedRealtime())) {
                            InputRouteRecoveryPolicy.Decision.FATAL ->
                                throw IllegalStateException("输入设备断开后连续重建采集失败，已停止")
                            InputRouteRecoveryPolicy.Decision.REBUILD -> {
                                if (!rebuildLocalRecord()) break
                                continue
                            }
                            InputRouteRecoveryPolicy.Decision.NONE -> Unit
                        }
                        val localRec = activeLocalRecRef.get()?.record
                        if (localRec == null) {
                            // 重建失败后的退避期：不读、不判死，等退避到期再重建（或连续失败后 FATAL）。
                            routeRecovery.onRecorderLost(SystemClock.elapsedRealtime())
                            java.util.concurrent.locks.LockSupport.parkNanos(20_000_000L)
                            continue
                        }
                        val r = if (capIsFloat) {
                            localRec.read(captureBuf, 0, captureBuf.size, AudioRecord.READ_BLOCKING)
                        } else {
                            val m = localRec.read(pcm16, 0, pcm16.size)
                            if (m > 0) for (i in 0 until m) captureBuf[i] = pcm16[i] / 32768.0f
                            m
                        }
                        // 多半就是在上面等声音时被冻住的：先认出来，再去数这一块是不是全零。
                        noticeThaw(SystemClock.elapsedRealtime())
                        if (r == AudioRecord.ERROR_DEAD_OBJECT && !sess.stopping) {
                            // 采集服务端对象已死（常见于蓝牙 / USB 麦拔出）：立即受控重建，不当作致命读错误。
                            runCatching { core.logNative("[route-recover] AudioRecord.read=ERROR_DEAD_OBJECT，立即重建采集") }
                            routeRecovery.onRecorderLost(SystemClock.elapsedRealtime())
                            continue
                        }
                        r
                    }
                    if (sess.stopping) break
                    // 审查 B02：shell 空拉取由 ShellMicHandoffPolicy 计数回退，不进本地零读的致命计数。
                    if (usingShellMic && n == 0) { readPolicy.onEmptyShellPull(); continue }
                    if (!readPolicy.onRead(n)) continue
                    // T-189：换过录音来源（远端和本机互换、重新打开），中间没录到的那一截要让后面知道。
                    val hearing: Any? = if (usingShellMic) shellReader else activeLocalRecRef.get()
                    if (hearing !== heardFrom) {
                        if (heardFrom != null) { sess.input.tear(); captured.broke() }
                        heardFrom = hearing
                    }
                    var s = 0.0; var pk = 0.0
                    for (i in 0 until n) {
                        val v = captureBuf[i]; s += v.toDouble() * v
                        val av = kotlin.math.abs(v); if (av > pk) pk = av.toDouble()
                    }
                    val rms = kotlin.math.sqrt(s / n)
                    inputLevel = rms.toFloat()
                    val fuseGen = VirtualMicEngine.runningGeneration()
                    inputDeadFuse.held = seat.paused
                    if (inputDeadFuse.onBlock(silent = pk < 1e-4, injectGen = fuseGen)) {
                        releaseInjectAsync(
                            context, core,
                            "[input-dead] 连续 ${inputDeadFuse.consecutiveSilentBlocks} 个块麦克风全零",
                            fuseGen, if (bluetoothMic.suspect) BluetoothMicGuard.FUSE_REASON else InputDeadFuse.INPUT_DEAD_REASON,
                        )
                        onStatus(
                            if (bluetoothMic.suspect) BluetoothMicGuard.FUSE_REASON
                            else "麦克风连续 5 秒读到全零 —— 已自动关闭注入并恢复原始麦克风。",
                        )
                    }
                    // T-130：连着蓝牙、又不在通话，麦克风却全零：多半被蓝牙设备占住了，不等熔断先重新接管。
                    // 这里只数块、换录音；系统状态由聚块线程去查。
                    when (bluetoothMic.onBlock(isSilent = pk < 1e-4, samples = n)) {
                        BluetoothMicGuard.Step.RETAKE -> {
                            core.logNative("[bt-mic] 连着蓝牙、不在通话，麦克风全零 → 重新打开手机麦克风（${if (usingShellMic) "shell" else "本地"}）")
                            if (usingShellMic) {
                                onStatus(BluetoothMicGuard.RETAKE_TEXT)
                                backToLocalMic()
                                // 不是 shell 麦出错，不用等失败后的冷却：控制线程一空下来就重新接管。
                                lastShellMicFailMs = 0L
                            } else if (!rebuildLocalRecord()) {
                                break
                            }
                            continue
                        }
                        BluetoothMicGuard.Step.TELL -> {
                            core.logNative("[bt-mic] 重新打开手机麦克风后仍然全零")
                            onStatus(BluetoothMicGuard.STILL_SILENT_TEXT)
                        }
                        BluetoothMicGuard.Step.NONE -> Unit
                    }
                    // T-117：正在回听，扬声器里的成品不能再被收进来变一次声。放在全零熔断之后（熔断只看真实输入）、
                    // 自激检测之前（回听的声音不算自激）。
                    if (replayHold.active()) {
                        java.util.Arrays.fill(captureBuf, 0, n, 0f)
                        inputLevel = 0f
                    }
                    // 自激回灌：只降本地播放音量，不动写者线程。
                    var cross = 0; var prev = captureBuf[0]
                    for (i in 1 until n) {
                        if ((prev >= 0f) != (captureBuf[i] >= 0f)) cross++
                        prev = captureBuf[i]
                    }
                    val zcr = cross.toDouble() / n
                    if (rms in 0.18..0.45 && zcr > 0.10) echoScore++ else if (echoScore > 0) echoScore--
                    if (!echoWarned && echoScore >= 8) {
                        echoWarned = true
                        // 只公布数值，声卡由播放线程写（[LocalOutputSync]）：这里也写的话，会把它刚写下的静音盖回去。
                        localPlaybackGain = 0.25f
                        core.logNative("[echo] 三线程模式检测到自激，已把本地播放音量降到 25%")
                        onStatus("检测到外放声音被麦克风录回（自激）。已自动降低播放音量。")
                    }
                    // T-220：降噪和机架动手之前，抄一份原声给旁路。没开时不抄；它满了就丢这一块，从不等。
                    val capturedTo = captured.took(n)
                    sess.gate.line?.tap?.offer(captureBuf, 0, n, capturedTo)
                    val dspStartNs = System.nanoTime()
                    var block = captureBuf
                    var nproc = n
                    // 降噪出来的声音比原声晚这么多个样本。
                    var late = 0
                    var gtcrnApplied = false
                    val aiDenoise = AudioMixBus.gtcrnEnabled && n > 0 && !AudioMixBus.aiDenoiserRests(captureBuf, n)
                    if (aiDenoise) {
                        System.arraycopy(captureBuf, 0, rawCopy, 0, n)
                        val aiStartNs = System.nanoTime()
                        if (AudioMixBus.processGtcrn(captureBuf, gtcrnOut, n)) {
                            val aiNs = System.nanoTime() - aiStartNs
                            block = gtcrnOut
                            late = AudioMixBus.aiDenoiserLatency()
                            gtcrnApplied = true
                            rnnStale = true
                            AudioMixBus.captureRawResidual(rawCopy, n, gtcrnOut, n, AudioMixBus.aiDenoiserLatency())
                            if (!AudioMixBus.isDpdfActive() && AudioMixBus.aiDenoiseLoad.onBlock(aiNs, n)) {
                                AudioMixBus.aiDenoiseLoad.reset()
                                AudioMixBus.abandonAiDenoiser()
                                core.logNative("[denoise] AI 降噪长期占用超过采集时长的一半，已换回轻度")
                                onStatus("AI 降噪跟不上，已换回轻度降噪")
                            }
                        } else {
                            AudioMixBus.abandonAiDenoiser()
                            core.logNative("[denoise] AI 降噪处理失败，已换回轻度")
                        }
                    }
                    // T-198：AI 和轻度二选一，走哪条、报告里写哪个，都看这一个结果。
                    val front = FrontDenoiser.of(gtcrnApplied, AudioMixBus.isDpdfActive(), light = rnn != null && AudioMixBus.lightDenoise)
                    AudioMixBus.frontDenoiser = front
                    if (front == FrontDenoiser.RNNOISE && rnn != null) {
                        if (!aiDenoise) System.arraycopy(captureBuf, 0, rawCopy, 0, n)
                        if (rnnStale) { rnn.reset(); rnnHeld.reset(); rnnStale = false }
                        // PR-D3D：只送本次实际读到的 n 个样本；量程换算只在 C 层做一次，captureBuf 不被改写。
                        val m = rnn.process(captureBuf, n, rnnOut)
                        // 审查 B03：m == 0 表示还在攒帧，本次不投递；不能把这段原声先送出去。
                        if (CaptureDenoiseDelivery.useDenoised(m)) {
                            AudioMixBus.captureRawResidual(rawCopy, n, rnnOut, m, RNNoiseDenoiser.LATENCY_SAMPLES)
                            block = rnnOut; nproc = m
                            late = RNNoiseDenoiser.LATENCY_SAMPLES + rnnHeld.after(n, m)
                        }
                    } else if (front == FrontDenoiser.OFF) {
                        // 没有降噪就没有「被去掉的声音」：环境音照样往前走，只是全静音，不会把关掉前的那一小段来回重放。
                        rnnStale = true
                        AudioMixBus.captureRawResidual(captureBuf, n, captureBuf, n, 0)
                    }
                    if (AudioMixBus.vad.enabled && nproc > 0) AudioMixBus.captureVadInPlace(block, nproc)
                    if (nproc > 0) AudioMixBus.tailGate.process(block, nproc)
                    if (rack != null && nproc > 0 && !rackBypassed) {
                        val pendingRackJson = sess.rackConfig.take()
                        if (pendingRackJson != null && !rack.configure(pendingRackJson)) {
                            sess.rackConfig.retryIfNoNewer(pendingRackJson)
                            core.logNative("[rack] 实时参数更新失败，保留上一组参数")
                        }
                        if (rack.process(block, rackOut, nproc, rackPeaks)) {
                            block = rackOut
                            // T-130：处理前 / 后的峰值由机架顺带量出，不再为体检把整块多扫两遍。
                            val prePk = rackPeaks[0].toDouble()
                            val outPk = rackPeaks[1].toDouble()
                            if (prePk > 1e-4 && outPk > prePk * 2.5 && outPk > 1.0) {
                                if (++rackBad >= 3) { rackBypassed = true; core.logNative("[rack] 机架增益异常，三线程模式已旁路") }
                            } else rackBad = 0
                        }
                    }
                    val dspEndNs = System.nanoTime()
                    AudioTimelineTelemetry.shared.recordCaptureBlock(
                        samplesRead = n,
                        expectedSamples = INPUT_BLOCK,
                        silent = pk < 1e-4,
                        echoTriggered = echoWarned,
                        dspUs = ((dspEndNs - dspStartNs) / 1_000L).toInt(),
                    )
                    // RNNoise may return up to INPUT_BLOCK+480 samples. Split into ring-sized
                    // slots; the consumer alone owns readIndex, and a full-ring chunk is dropped.
                    var off = 0
                    while (off < nproc) {
                        val chunk = minOf(INPUT_BLOCK, nproc - off)
                        off += chunk
                        sess.input.offer(block, off - chunk, chunk, com.rvc.app.ownvoice.HeardAt.shift(capturedTo, off - nproc - late))
                    }
                    sess.wakeInput()
                }
            } catch (t: Throwable) {
                if (!sess.stopping) {
                    failed.set(true)
                    Log.e(TAG, "capture failed", t)
                    signalTripleFatal(sess, t, onStatus, "采集失败")
                }
            } finally {
                captureClose.workerFinished()
                synchronized(stateLock) { liveAudioChildren.remove(Thread.currentThread()) }
                sess.wakeInput()
            }
        }, "rvc-capture")

        val playback = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            // Keep playback on eligible performance cores ordered fastest-first.
            AndroidCpuPin.pinCurrentThread(CpuTopology.bigCoreIdsByFrequencyDesc(CpuTopology.readOnlineCores()))
            val adpfSession = AdpfHint.createSessionIfSupported(Build.VERSION.SDK_INT) {
                context.getSystemService(PerformanceHintManager::class.java)?.createHintSession(
                    intArrayOf(Process.myTid()), AdpfHint.PLAYBACK_TARGET_NANOS,
                )
            }
            adpfActive = adpfSession != null
            var oboeOutputActive = oboeBridge?.isRunning() == true
            if (OboeOutputPolicy.shouldStartAudioTrackAtPlaybackStart(
                    oboeSelected = oboeBridge != null,
                    oboeRunning = oboeOutputActive,
                )
            ) {
                runCatching { oboeBridge?.stop() }
                runCatching { oboeBridge?.close() }
                oboeOutputActive = false
            }
            sess.oboePath.started(oboeOutputActive)
            // T-130：耳返音量拖动时当场生效——每块看一眼，变了才写一次。T-163：静音也只由这里写，见 [LocalOutputSync]。
            val localOutput = LocalOutputSync(object : LocalOutputSync.Device {
                override fun volume(gain: Float): Boolean = runCatching { track.setVolume(gain) == AudioTrack.SUCCESS }.getOrDefault(false)
                override fun silence(muted: Boolean): Boolean {
                    if (oboeOutputActive) oboeBridge?.setOutputMuted(muted)
                    return true
                }
            })
            var oboeGain = localOutputGain()
            // B05：写端与闸门在进入循环前各建一次（循环内零分配）；闸门每次写调用前查停止 / 代际 / 静音。
            val localSink = LocalTrackWriter.Sink { buffer, offset, size -> track.write(buffer, offset, size, AudioTrack.WRITE_BLOCKING) }
            val localGate = LocalTrackWriter.Gate {
                !sess.stopping && PreviewSession.isOwner(sid) && !PreviewSession.isStopped(sid) &&
                    !(muteLocalPlayback || sess.localOutputMuted)
            }
            // 复审 #4：Oboe 运行期故障的停止 / 关闭 / 启用 AudioTrack / 日志 / 通知都在后台按序执行，播放线程不等。
            val oboeHandover = OutputFaultHandover(object : OutputFaultHandover.Steps {
                override fun stopOld() { oboeBridge?.stop() }
                override fun closeOld() { oboeBridge?.close() }
                override fun enableLocal() {
                    if (!sess.stopping && PreviewSession.isOwner(sid) && !PreviewSession.isStopped(sid)) track.play()
                }
                override fun report() {
                    core.logNative("[oboe] runtime write/stream failure; switched to AudioTrack")
                    onStatus("Oboe 输出异常，已自动回退到 AudioTrack")
                }
            })
            // T-141：输出实况每半秒抄一次；没用 Oboe 时报告里不出现这一行。
            val oboeStats = if (oboeOutputActive) oboeBridge?.let { OboeOutputStats(OUTPUT_RATE, it::readStats) } else null
            AudioTimelineTelemetry.shared.updateOutputSummary { oboeStats?.describe().orEmpty() }
            AudioTimelineTelemetry.shared.updateOboePath(sess.oboePath::describe)
            // T-215：积压趁停顿裁，有线时声卡少压一点；两样都只在这条线程上动。
            val catchUp = BacklogCatchUp(OUTPUT_RATE, PLAY_BLOCK)
            // T-220：旁人说话时压低人声，全程只在这一处乘一次。
            val ownerGain = com.rvc.app.ownvoice.OwnerGain(sess.gate)
            val voiceGain = AudioMixBus.VoiceGain { buffer, length, voiced ->
                if (voiced) ownerGain.process(buffer, length, sess.outlet.turn, sess.outlet.heard()) else ownerGain.hush()
            }
            val slimmer = TrackSlimmer(sess.trackGauge.openedFrames, sess.trackGauge.burstFrames, OUTPUT_RATE)
            fun resizeTrack(frames: Int) {
                if (frames <= 0) return
                val result = runCatching { track.setBufferSizeInFrames(frames) }.getOrDefault(AudioTrack.ERROR)
                slimmer.answered(frames, result, runCatching { track.bufferSizeInFrames }.getOrDefault(AudioTrack.ERROR))
            }
            AudioTimelineTelemetry.shared.updateTrackSummary { sess.trackGauge.describe() + " | " + slimmer.describe() }
            AudioTimelineTelemetry.shared.updateBacklogSummary(catchUp::describe)
            var prevWorkStartNs = 0L
            var pbTickCount = 0L
            var cachedTrackUnderruns = -1
            try {
                // Startup pre-roll: wait for the first RVC block to fill OutputSpscRing before
                // starting AudioTrack, eliminating ~30 dry-run startup underruns.
                val preRollStartNs = SystemClock.elapsedRealtimeNanos()
                while (
                    !sess.stopping &&
                    PreviewSession.isOwner(sid) &&
                    !PreviewSession.isStopped(sid) &&
                    !PlaybackPacingPolicy.shouldFinishPreRoll(
                        bufferedSamples = sess.output.bufferedSamples(),
                        elapsedWaitNs = SystemClock.elapsedRealtimeNanos() - preRollStartNs,
                        stopping = sess.stopping,
                    )
                ) {
                    java.util.concurrent.locks.LockSupport.parkNanos(PlaybackPacingPolicy.PRE_ROLL_POLL_NS)
                }
                if (!sess.stopping && PreviewSession.isOwner(sid) && !PreviewSession.isStopped(sid) && !oboeOutputActive) {
                    resizeTrack(slimmer.begin(Earback.wired))
                    track.play()
                    runCatching {
                        val td = track.routedDevice
                        if (td != null) {
                            AudioTimelineTelemetry.shared.updateSessionRuntimeFlags(
                                playbackDevice = "${td.type}/${td.productName}/${td.address}",
                            )
                        }
                    }
                }
                var nextTick = SystemClock.elapsedRealtimeNanos()
                while (!sess.stopping && PreviewSession.isOwner(sid) && !PreviewSession.isStopped(sid)) {
                    val workStartNs = SystemClock.elapsedRealtimeNanos()
                    val gapUs = if (prevWorkStartNs > 0L) ((workStartNs - prevWorkStartNs) / 1_000L).toInt() else 0
                    prevWorkStartNs = workStartNs
                    // Oboe 故障交接进行中：本机输出尚未启用，按静音处理（不写 AudioTrack、软件时钟控速）。
                    // T-117：回听期间本机监听让位，注入照常写（收音已静音，对方听到的是安静）。
                    val replaying = replayHold.active()
                    val effectiveMuted = muteLocalPlayback || sess.localOutputMuted || sess.localWrite.suspended ||
                        oboeHandover.pending || replaying
                    sess.heardHere = !effectiveMuted
                    if (effectiveMuted) {
                        val staleSamples = PlaybackPacingPolicy.mutedBacklogTrimSamples(
                            sess.output.bufferedSamples(), playBuf.size, sess.hopSamples,
                        )
                        if (staleSamples > 0) {
                            sess.output.discardOldest(staleSamples)
                            catchUp.forget()
                        }
                    }
                    val move = if (!catchUp.wants) 0 else catchUp.consider(
                        quiet = sess.outlet.quietAhead(catchUp.lookahead, BacklogCatchUp.QUIET_PEAK),
                        alone = !AudioMixBus.accompanied(),
                    )
                    val held = move == BacklogCatchUp.HOLD && sess.outlet.hold(playBuf)
                    val readSamples = if (held) playBuf.size else sess.outlet.read(playBuf, move.coerceAtLeast(0))
                    // T-196：暂停、正在换引擎时这一块是真正的静音，不算断了一次，也不许垫麦克风来的环境音。
                    val voiced = readSamples != VoiceOutlet.SILENT
                    if (!voiced) outputLevel = 0f
                    // T-205：后级只加工变声这一路，伴奏、音效、环境音在它后面才混进来。没有引擎在出声就把尾巴一起收掉。
                    val polish = sess.rack
                    if (polish != null) {
                        if (voiced) polish.process(playBuf, playBuf.size, sess.outlet.turn, sess.outlet.position) else polish.hush()
                    }
                    val ringUnderran = voiced && readSamples < playBuf.size
                    if (held) catchUp.held() else catchUp.played(sess.outlet.skipped, ringUnderran)
                    sess.outlet.tell(catchUp)
                    slimmer.beat(ringUnderran)
                    AudioMixBus.mixInPlace(playBuf, playBuf.size, seat.current?.lagP50Ms ?: 0L, voiced, voiceGain)
                    // T-117：收录最终成品（零分配、不取锁）；回听时不收，免得静音把片段顶掉。
                    if (replaying) replayWriter.skip() else replayWriter.write(playBuf, playBuf.size)
                    val localGain = localOutputGain()
                    localOutput.sync(effectiveMuted, localGain)
                    var oboeShortfall = false
                    var oboeFallback = false
                    var writeElapsedNs = 0L
                    if (!effectiveMuted) {
                        if (oboeOutputActive) {
                            OboeOutputPolicy.copyWithGainRamp(playBuf, localPlaybackBuf, oboeGain, localGain)
                            oboeGain = localGain
                            val writeStartNs = SystemClock.elapsedRealtimeNanos()
                            val accepted = oboeBridge?.writeOutput(localPlaybackBuf, 0, localPlaybackBuf.size) ?: 0
                            writeElapsedNs = SystemClock.elapsedRealtimeNanos() - writeStartNs
                            if (accepted < localPlaybackBuf.size) oboeShortfall = true
                            val stillRunning = oboeBridge?.isRunning() == true
                            if (OboeOutputPolicy.shouldFallbackToAudioTrack(
                                    expectedSamples = playBuf.size,
                                    acceptedSamples = accepted,
                                    oboeRunning = stillRunning,
                                )
                            ) {
                                // 复审 #4：停止向 Oboe 写，收尾交后台（先停 / 关 Oboe 再启用 AudioTrack，
                                // 两路输出绝不同时播放）；交接完成前本机输出按静音处理。
                                oboeOutputActive = false
                                oboeFallback = true
                                sess.oboePath.broke(stillRunning)
                                oboeHandover.request()
                            }
                        } else {
                            // B05：按返回值补写（最多 3 次）；所有写调用的耗时合计一次，ADPF 只扣一次。
                            val writeStartNs = SystemClock.elapsedRealtimeNanos()
                            LocalTrackWriter.writeBlock(localSink, localGate, playBuf, playBuf.size, sess.localWrite)
                            writeElapsedNs = SystemClock.elapsedRealtimeNanos() - writeStartNs
                        }
                    }
                    if (VirtualMicEngine.isRunning()) {
                        val w = VirtualMicEngine.writeRvcOutput(playBuf, OUTPUT_RATE, injectGain)
                        if (w > 0) injectWritten += w
                    }
                    val workEndNs = SystemClock.elapsedRealtimeNanos()
                    val pacingMode = PlaybackPacingPolicy.pacingMode(effectiveMuted, oboeOutputActive)
                    // Exclude blocking HAL wait from CPU work duration reported to ADPF/telemetry.
                    val cpuWorkNs = (
                        workEndNs - workStartNs -
                            if (pacingMode == PlaybackPacingPolicy.PacingMode.HARDWARE_BLOCKING_TRACK) writeElapsedNs else 0L
                        ).coerceAtLeast(1L)
                    AdpfHint.reportActualWorkDuration(
                        Build.VERSION.SDK_INT,
                        workStartNs,
                        workStartNs + cpuWorkNs,
                    ) { duration -> adpfSession?.reportActualWorkDuration(duration) }
                    pbTickCount++
                    if (!oboeOutputActive && (pbTickCount == 1L || pbTickCount % 25L == 0L)) {
                        cachedTrackUnderruns = runCatching { track.underrunCount }.getOrDefault(cachedTrackUnderruns)
                        runCatching {
                            sess.trackGauge.sample(
                                track.bufferSizeInFrames, sess.localWrite.writtenSamples, track.playbackHeadPosition, sess.output.bufferedSamples(),
                            )
                        }
                        resizeTrack(slimmer.check(Earback.wired, !effectiveMuted, cachedTrackUnderruns, sess.outlet.turn))
                    }
                    if (oboeOutputActive && pbTickCount % 25L == 0L) oboeStats?.refresh()
                    AudioTimelineTelemetry.shared.recordPlaybackQuantum(
                        ringUnderran = ringUnderran,
                        workUs = (cpuWorkNs / 1_000L).toInt(),
                        gapUs = gapUs,
                        outRingMs = sess.output.bufferedMs(OUTPUT_RATE),
                        audioTrackUnderruns = cachedTrackUnderruns,
                        oboeShortfall = oboeShortfall,
                        oboeFallback = oboeFallback,
                        oboeActive = oboeOutputActive,
                        adpfActive = adpfActive,
                    )
                    // Single-clock pacing: let blocking AudioTrack drive the hardware/Bluetooth clock;
                    // use the steady software timer only when muted or on non-blocking Oboe.
                    val now = SystemClock.elapsedRealtimeNanos()
                    nextTick = PlaybackPacingPolicy.advanceNextTick(nextTick, now, PLAY_BLOCK_NANOS)
                    val parkNs = PlaybackPacingPolicy.computeParkNanos(
                        mode = pacingMode,
                        nextTickNs = nextTick,
                        nowNs = now,
                        writeElapsedNs = writeElapsedNs,
                        bufferedSamples = sess.output.bufferedSamples(),
                        playBlockSamples = playBuf.size,
                        blockNanos = PLAY_BLOCK_NANOS,
                    )
                    if (parkNs > 0L) {
                        var wait = parkNs
                        val deadline = now + parkNs
                        while (!sess.stopping && wait > 0L) {
                            java.util.concurrent.locks.LockSupport.parkNanos(wait)
                            wait = deadline - SystemClock.elapsedRealtimeNanos()
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!sess.stopping) {
                    failed.set(true)
                    Log.e(TAG, "playback failed", t)
                    signalTripleFatal(sess, t, onStatus, "播放失败")
                }
            } finally {
                sess.oboePath.ended()
                runCatching { adpfSession?.close() }
                adpfActive = false
                playbackClose.workerFinished()
                synchronized(stateLock) { liveAudioChildren.remove(Thread.currentThread()) }
            }
        }, "rvc-playback")

        sess.captureThread = capture
        sess.playbackThread = playback
        sess.inferenceThread = Thread.currentThread()
        synchronized(stateLock) {
            holders[sid]?.captureThread = capture
            holders[sid]?.playbackThread = playback
        }
        synchronized(stateLock) {
            liveAudioChildren[capture] = true
            liveAudioChildren[playback] = true
        }
        capture.start()
        playback.start()
        onStatus("三线程原生音频管线已启动")
        sess.pitchPlan?.noticeFor(activeNativeEngine?.pitchNow())?.let(onStatus)

        var fed = seat.current
        val hops = HopAssembler(sess.hopSamples)
        val starve = StarveFuse()
        val anchor = SilentAnchor(SilentAnchorTrack())
        sess.anchorThread = Thread({
            anchor.keep(
                alive = { !sess.stopping && PreviewSession.isOwner(sid) && !PreviewSession.isStopped(sid) },
                wanted = { VirtualMicEngine.isRunning() && !sess.heardHere },
                nowNs = SystemClock::elapsedRealtimeNanos,
                rest = { java.util.concurrent.locks.LockSupport.parkNanos(SilentAnchor.LOOK_NS) },
            )
        }, "rvc-anchor").apply {
            isDaemon = true
            start()
        }
        AudioTimelineTelemetry.shared.updateKeepAliveSummary { "${anchor.describe()} | ${starve.describeFreezes()}" }
        var rackFellBehind = false
        try {
            while (!sess.stopping && PreviewSession.isOwner(sid) && !PreviewSession.isStopped(sid)) {
                // T-130：采集线程说连着蓝牙却一直全零，请这里看一眼现场（系统查询不能放进采集 / 播放线程）。
                val lookTicket = bluetoothMic.lookTicket()
                if (lookTicket != 0) bluetoothMic.answer(lookTicket, lookAtSilentMic(context, activeLocalRecRef.get()?.live))
                // T-205：后级跟不上时播放线程自己已经退回没加工的变声；写日志、记住下次用旧位置放在这条线程上做。
                val rackLoad = sess.rack?.load
                if (!rackFellBehind && rackLoad?.overloaded == true) {
                    rackFellBehind = true
                    core.prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_RACK_OVERLOADED, true).apply()
                    core.logNative("[rack] 后级跟不上（${rackLoad.describe()}），下次开启变声用旧位置")
                    RvcDiagnostics.record("后级机架跟不上：${rackLoad.describe()}；下次开启变声用旧位置")
                }
                val nowNs = SystemClock.elapsedRealtimeNanos()
                // T-187：正在换引擎、或者已经暂停：没有声音是预料之中的，别把通道关掉让对方听到原声。
                when (starve.onTick(nowNs, engineProduced, seat.quiet(nowNs), seat.switching, VirtualMicEngine.isRunning())) {
                    StarveFuse.Verdict.FINE -> Unit
                    StarveFuse.Verdict.THAWED -> RvcDiagnostics.record(
                        "进程停了 ${starve.lastFreezeMs} ms 才继续（第 ${starve.freezes} 次），没出声的时间从头数；${anchor.describe()}",
                    )
                    StarveFuse.Verdict.ENGINE_SILENT -> {
                        val reason = "[starve] 原生引擎连续 5s 零输出"
                        releaseInjectAsync(
                            context, core, reason,
                            VirtualMicEngine.runningGeneration(), InputDeadFuse.ENGINE_STARVE_REASON,
                        )
                        onStatus("$reason —— 已自动关闭注入并恢复原始麦克风。")
                    }
                    StarveFuse.Verdict.SWITCH_STUCK -> {
                        releaseInjectAsync(
                            context, core, "[starve] 换省电档超时", VirtualMicEngine.runningGeneration(), StarveFuse.SWITCH_STUCK_REASON,
                        )
                        onStatus(StarveFuse.SWITCH_STUCK_REASON)
                    }
                }
                if (sess.input.bufferedSlots() >= 32) sess.input.skipOldest()
                val n = sess.input.poll(inferBuf)
                if (n <= 0) {
                    java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L)
                    continue
                }
                val engine = seat.current
                if (engine !== fed) {
                    // 换上来的那台一段的长度可能不一样，从头攒；中间没有引擎时录到的丢掉，不攒成一堆旧话。
                    fed = engine
                    if (engine != null) {
                        sess.hopSamples = engine.tierBlockMsSnapshot() * INPUT_RATE / 1000
                        hops.restart(sess.hopSamples)
                    }
                }
                // T-189：录音缺了一截，声码器不能接着上一段算；T-196：缺口之前攒的半段也不要了，不和后面的拼成一段。
                if (hops.broke(sess.input.breaks)) engine?.captureBroken()
                if (engine == null) continue
                var off = 0
                while (off < n) {
                    off += hops.take(inferBuf, off, n)
                    engine.heardTo(com.rvc.app.ownvoice.HeardAt.shift(sess.input.polledEnd, off - n))
                    // Use System.nanoTime() so submitHop and NativeRvcEngine share CLOCK_MONOTONIC
                    // (fixes -56 min boot-vs-monotonic clock skew after device sleep).
                    // 审查 B07：直传整段——引擎在 submitHop 内同步拷进历史窗口、异步闭包只用长度，返回后即可复写。
                    hops.whole()?.let { engine.submitHop(it, System.nanoTime()) }
                }
            }
        } finally {
            sess.stopping = true
            sess.interruptAndUnpark()
        }
    }

    /** 连着蓝牙时麦克风全零：是不是在通话、录音有没有被系统静音、走的哪个麦克风、蓝牙通话链路开没开。 */
    private fun lookAtSilentMic(context: Context, local: AudioRecord?): Int {
        val am = context.getSystemService(AudioManager::class.java)
        val callDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { am?.communicationDevice?.type }.getOrNull()
        } else {
            null
        }
        @Suppress("DEPRECATION")
        val scoOn = runCatching { am?.isBluetoothScoOn }.getOrNull() == true
        return BluetoothMicGuard.sceneOf(
            inCall = CallMode.isCall(runCatching { am?.mode }.getOrNull() ?: AudioManager.MODE_NORMAL),
            silencedBySystem = runCatching { local?.activeRecordingConfiguration?.isClientSilenced }.getOrNull() == true,
            routedType = runCatching { local?.routedDevice?.type }.getOrNull(),
            callDeviceType = callDevice,
            scoOn = scoOn,
        )
    }

    private fun signalTripleFatal(
        sess: ThreadingSession,
        error: Throwable,
        onStatus: (String) -> Unit,
        label: String,
    ) {
        if (!sess.fatalReported.compareAndSet(false, true)) return
        sess.stopping = true
        try {
            onStatus("$label：${error.message ?: error.javaClass.simpleName}")
        } finally {
            sess.interruptAndUnpark()
        }
    }

    /**
     * 熔断释放会阻塞 12s（su waitFor），必须离开实时线程异步执行。
     *
     * 只释放熔断那一刻的注入代际 [gen]（迟到的熔断绝不误杀仲裁器 / 用户刚建好的新会话），
     * 并把 [userReason] 交给 VirtualMicEngine.lastError —— ViewModel 看门狗据此如实提示，
     * 不再把主动熔断误报成「注入通道已断开：helper 已退出」。
     */
    private fun releaseInjectAsync(context: Context, core: RvcCore, reason: String, gen: Int, userReason: String) {
        runCatching { core.logNative("$reason → 异步关闭注入（gen=$gen）") }
        Thread({
            runCatching { VirtualMicEngine.releaseGenerationForFuse(context, gen, userReason) }
        }, "rvc-inject-release").apply { isDaemon = true }.start()
    }

    /**
     * 停止试听。
     *
     * 【P0-03 关键改动】旧实现是"置 running=false、打断线程、**立刻返回**"。
     * 于是调用方紧跟着 start() 时，旧 worker 仍可能卡在一次 pyOnnxPush() 里，
     * 而新 worker 已经开始 pyOnnxCreate() —— 两者并发改写同一份 Python 全局。
     *
     * 现在：
     *   ① 用代际让位（旧 worker 从此进不了 Python，也不会再 reset）
     *   ② 停 AudioRecord 解阻塞 read()，打断线程
     *   ③ **有上限地等** worker 真的走完 finally（默认 3s）
     *   ④ 无论等没等到，都不再并发 —— 因为 Python 侧有 pyLock 兜底
     *
     * 不在这里 join 无限等：极端情况下一个 0.64s 块 + HTP 排队可能超过 3s，
     * 无限等会让 UI 卡死（这正是 v15 那个 ANR 的老毛病）。
     */
    fun stop() {
        RvcDiagnostics.record("AppAudioPreview.stop requested")
        val sid: Int
        val rec: MicRecord?
        val w: Thread?
        synchronized(stateLock) {
            sid = session
            session = 0
            running = false
            rec = recorder
            w = worker
        }
        // 【P0-03 关键】停止用**独立的停止信号**，不动所有权。
        // 若这里 abandon(sid)：
        //   · worker finally 的 endIfOwner(sid) 会失败 → Python 全局永不 reset
        //     → ONNX session 泄漏（每次开关漏一份模型内存）
        // 若不发信号、只把本地 session 置 0：
        //   · worker 循环条件是 isOwner(sid)，ownerSession 没变 → **永不退出**
        //     真机实测：stop 后引擎仍在跑，utime 从 2649 涨到 6117，
        //     rvc_status.json 里 engineRunning 与日志互相矛盾。
        // 两者分开才能同时满足：循环能退出 + finally 有权收尾。
        PreviewSession.requestStop(sid)
        // 【P0-03 关键】这里**不让位**。
        // 让位等于夺走 worker 的收尾权：它的 finally 会因 isOwner=false 跳过 reset，
        // Python 全局（_ROLE/_ACC/_OUT…）就永远没人回收 —— 下一轮 create() 之前
        // 会一直占着旧模型和旧缓冲，表现为"停止后再开启，前几秒声音是旧的/卡顿"。
        // 正确做法：只置本地 session=0（本对象不再认为有活跃会话），
        // 让 worker 的 finally 走 PreviewSession.endIfOwner() 原子收尾。
        // 若 worker 卡死永不退出，下一次 start() 会先 abandon(prev) 兜底。

        // 解阻塞 rec.read()。放在锁外 —— stop() 内部会走 binder，别拖住锁；在主线程上还要排到后台去做。
        // 同样要覆盖所有代际（rec 只是"当前字段"，可能已不是卡住的那一只）。
        reapAllHolders(also = rec)
        w?.interrupt()
        // 【P0-03】主线程上**不许 join**。
        // Activity.onDestroy() 和 ViewModel.onCleared() 都在主线程直接调 stop()，
        // 在这里等 3 秒 = 必然 ANR（v15 那个卡死就是这么来的）。
        // 主线程只负责"打断"，真正的隔离交给 pyLock ——
        // 旧线程即使还活着，也进不了 Python，伤不到新会话。
        val onMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        if (!onMain && w != null && w.isAlive) {
            // join 必须在锁外：worker 的 finally 需要 stateLock。
            // 只等属于自己的那一代：期间别人若已 start 新会话，
            // 这里 join 的仍是旧 thread 对象，不会误伤。
            runCatching { w.join(3000) }
        }
        // 线程确实结束后才清共享引用；仍活着就留给它自己的 finally 按代际释放。
        if (w == null || !w.isAlive) {
            synchronized(stateLock) {
                if (session == 0) {     // 没人抢着建新会话时才清
                    recorder = null
                    player = null
                    worker = null
                }
            }
        }
        // 【P0-03 关键】这里**不 abandon**。
        // 让位权必须留给 worker 自己的 finally（endIfOwner 才能原子地「让位+reset」）。
        // 若 stop() 抢先 abandon：
        //   · worker 的 endIfOwner 校验失败 → Python 全局（_ROLE 持有的 ONNX session、
        //     _GAMMA/_DEN/_EQ）永远没人释放 → 每次开关泄漏一份模型内存；
        //   · 而 ownerSession 已经被清，后续 start() 也不会替它还。
        // 不 abandon 是安全的：worker 退出时会自己收尾；即使它卡死，
        // 下一次 start() 会先 abandon(prev) 再 begin()，不会认错 owner。
        // 主线程不 join 时进度也由 pyLock 保证 —— 旧线程进不了 Python。
    }
}
