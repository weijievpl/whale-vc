package com.rvc.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * App 内试听链路：48k 麦克风 -> RVCStream(Python/QNN) -> 40k AudioTrack。
 *
 * 仅使用 RECORD_AUDIO 与应用私有目录的模型/QNN 资产；不连接 HAL、
 * 不调用 su，也不改写任何 system/vendor/odm 分区。
 *
 * 当前 RVCStream 本身需要前瞻（默认约 670ms）才会产生第一段输出，
 * 因此这是低延迟试听基础设施，不把它标称为 50–80ms 通话级方案。
 */
object AppAudioPreview {
    private const val TAG = "RvcAppPreview"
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
    private const val OUTPUT_RATE = 40_000
    private const val INPUT_BLOCK = 960 // 20ms @ 48k，避免 AudioRecord 大块堆积

    @Volatile private var running = false
    private var worker: Thread? = null
    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null

    /**
     * 【P0-03 死锁防护】worker/recorder/player 这几个字段的**专用**锁。
     *
     * 为什么不能用 `@Synchronized`（= synchronized(AppAudioPreview)）：
     *   start()/stop() 需要 join 旧 worker，而 worker 的 finally 要写这些字段。
     *   若两边都用同一把锁 → 「持锁 join，被 join 的线程在等锁」= 必然死锁，
     *   3 秒超时后会带着半清理的状态继续跑（比不加锁更危险）。
     *
     * 规则：只用它保护**几下赋值**，绝不在持锁期间 join / 调用 Python / 做 IO。
     */
    private val stateLock = Any()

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
        @Volatile var rec: AudioRecord? = null
        @Volatile var track: AudioTrack? = null
    }

    private val holders = HashMap<Int, Holder>()

    /**
     * 【P0-03】所有尚未退出的 worker 线程（按会话号索引）。
     *
     * 只跟踪单个 `worker` 字段是不够的：真机实测残留过 28 个线程，
     * 每次 start() 只 join 最后那一个，前面 27 个永远没人管。
     * 这些线程都还握着麦克风 + 可能还在 Python 里 —— 必须能全部收敛。
     */
    private val liveWorkers = HashMap<Int, Thread>()

    /** 允许同时残留的旧 worker 上限。超出即拒绝启动（NPU 调用无法被 interrupt 打断）。 */
    private const val MAX_STALE_WORKERS = 3

    /** 停掉所有登记在册的 AudioRecord（解阻塞各自的 read）并清表。 */
    private fun reapAllHolders(): Int {
        val all = synchronized(stateLock) {
            val v = holders.values.mapNotNull { it.rec }
            holders.clear()
            v
        }
        var n = 0
        for (r in all) { if (runCatching { r.stop(); true }.getOrDefault(false)) n++ }
        return n
    }

    /**
     * 当前会话代际。0 = 无活跃会话。
     *
     * 【P0-03】只在 [start] 里领号，在 worker 的 finally 里由**同代际**让位。
     * 一切"改 worker 引用 / 清 recorder·player / reset Python"的动作都必须先校验它。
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
            if (h == null) null to null else h.rec to h.track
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

    /** 引擎选择：true=ONNX 角色（HTP/CPU，无需角色包），false=旧 QNN 角色包链路。 */
    @Volatile var useOnnxRole: Boolean = true

    /** ONNX 角色变调（半音）。 */
    @Volatile var onnxPitch: Float = 0f

    /** ONNX 角色音色索引强度（0=关）。实测最优 0.2，见 RvcCore.DEFAULT_INDEX_RATE。 */
    @Volatile var onnxIndexRate: Float = RvcCore.DEFAULT_INDEX_RATE

    /** ONNX 角色 rms 包络混合比。实测 0.25 比 P9 默认 0.75 保真度高约 0.017。 */
    @Volatile var onnxRmsMix: Float = 0.25f

    /** 【v237/R3】F0 默认 CPU：HTP rmvpe 对拍未通过前不得作为正式路径。 */
    @Volatile var onnxF0Backend: String = "cpu"

    /** 【OPT-A】块长秒数：0.64=原版 / 0.32=半块流式（Debug 可切换）。 */
    @Volatile var onnxBlockSec: String = "0.64"

    /** Round13 Debug-only experiments; both are false in release/default sessions. */
    @Volatile var onnxExperimentalRelativeGate: Boolean = false
    @Volatile var onnxExperimentalIndex: Boolean = false

    fun start(
        context: Context,
        core: RvcCore,
        key: Int,
        rms: Float,
        indexRate: Float,
        protect: Float,
        roleDir: String?,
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
            val msg = "诊断自检正在进行（占用 Python 引擎），请等它结束后再开启变声"
            runCatching { core.logToPy("[p1-a] 拒绝启动：$msg") }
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
            running = true          // 先占位，阻止并发的第二次 start 走进来
            prev = session
            old = worker
            session = 0
        }
        if (prev != 0) PreviewSession.abandon(prev)
        // 【P0-03】必须停掉**所有**登记在册的 AudioRecord，而不只是 recorder 字段。
        // 字段可能已被上一轮 start 清空，而旧 worker 仍阻塞在那只句柄的 read() 里
        // —— 只停字段会让旧线程永久卡死（真机已复现 28 个线程堆积）。
        val reaped = reapAllHolders()
        // 【P0-03】收集**所有**存活 worker，不只是字段里那个。
        val doomed: List<Thread> = synchronized(stateLock) {
            val v = liveWorkers.values.toList()
            liveWorkers.clear()
            if (old != null && v.none { it === old }) v + old else v
        }
        for (w in doomed) w.interrupt()
        // 主线程上不许 join（点"开启变声"会卡 → 观感就是卡死）。
        // 让位已完成，pyLock 保证旧线程进不了 Python，隔离性不受影响。
        val onMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        if (!onMain) {
            for (w in doomed) {
                // 每只最多等 3s：极限情况 Python 正在跑 0.64s 块 + HTP 排队。
                runCatching { w.join(3000) }
            }
        }
        val stillAlive = doomed.count { it.isAlive }
        if (stillAlive > 0) {
            runCatching {
                core.logToPy("[p0-03] $stillAlive 个旧 worker 未退出，靠 pyLock 隔离（prev=$prev）")
            }
            // 未退出的也要重新纳入跟踪，否则下一次又忘了它们。
            synchronized(stateLock) { doomed.filter { it.isAlive }.forEachIndexed { i, w ->
                liveWorkers[-1000 - i] = w
            } }
        }

        // ④ 领新代际之前先做硬上限检查（sid 尚未分配，失败也不脏）
        val pending = synchronized(stateLock) { liveWorkers.size }
        if (pending > MAX_STALE_WORKERS) {
            synchronized(stateLock) {
                running = false
                session = 0
            }
            val msg = "上一轮引擎仍在收敛（$pending 个 NPU 调用未返回），请稍等几秒再开启"
            runCatching { core.logToPy("[p0-03] 拒绝启动：$msg") }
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
            val msg = "诊断自检正在进行（占用 Python 引擎），请等它结束后再开启变声"
            runCatching { core.logToPy("[p1-a2] beginIfNoDiag 拒绝：诊断租约已生效，已完整回滚") }
            onStatus(msg)
            return
        }
        synchronized(stateLock) {
            session = sid
            worker = null
            recorder = null
            player = null
            holders.putIfAbsent(sid, Holder())
        }
        running = true
        injectWritten = 0L
        engineProduced = 0L
        lastBlockMs = 0L
        adpfActive = false
        val th = Thread({
            var rec: AudioRecord? = null
            var track: AudioTrack? = null
            var rnnRef: java.lang.ref.WeakReference<RNNoiseDenoiser>? = null
            var adpfSession: PerformanceHintManager.Session? = null
            // 【v0.3.7】系统音频后处理器（AGC/NS/AEC）—— 必须在 try 外声明，
            // 因为 finally 里要释放。不释放会导致下次启动 create() 失败。
            var aec: android.media.audiofx.AcousticEchoCanceler? = null
            var ns: android.media.audiofx.NoiseSuppressor? = null
            var agc: android.media.audiofx.AutomaticGainControl? = null
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                // 【ADPF 大核调度会话（API 31+，借鉴 mobile-rvc）】
                // 向 Android PerformanceHintManager 申报音频推理线程与块预算目标，
                // 防止切后台 / 微信前台时 HyperOS 将推理线程降频到能效小核引起延迟抖动。
                // 注意：只在真正发生模型推理的块上报耗时，避免 0.1ms 缓冲帧把均值拉低误导降频。
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching {
                        val phm = context.getSystemService(PerformanceHintManager::class.java)
                        val targetNs = when {
                            !useOnnxRole -> 300_000_000L
                            onnxBlockSec == "0.32" -> 240_000_000L
                            else -> 480_000_000L
                        }
                        adpfSession = phm?.createHintSession(intArrayOf(Process.myTid()), targetNs)
                        adpfActive = adpfSession != null
                        core.logToPy(
                            "[adpf] active=$adpfActive tid=${Process.myTid()} " +
                                "targetMs=${targetNs / 1_000_000L} preferredRate=${phm?.preferredUpdateRateNanos}"
                        )
                    }.onFailure {
                        adpfActive = false
                        core.logToPy("[adpf] 创建失败（已回退普通调度）: ${it.message}")
                    }
                }
                WhaleVcTileService.requestSync(context)
                // 【P0-03】create/info 也必须进门禁 —— 它们同样读写 Python 全局。
                if (useOnnxRole) {
                    onStatus("正在加载 ONNX 角色引擎…")
                    val created = PreviewSession.withPy(sid) {
                        core.pyOnnxCreate(
                            useQnn = true,
                            pitch = onnxPitch,
                            rmsMix = onnxRmsMix,
                            indexRate = onnxIndexRate,
                            f0Backend = onnxF0Backend,
                            blockSec = onnxBlockSec,
                            experimentalRelativeGate = onnxExperimentalRelativeGate,
                            experimentalIndex = onnxExperimentalIndex,
                        )
                        true
                    }
                    if (created == null) {
                        // 已被更新的会话取代：直接放弃，不创建 AudioRecord
                        onStatus("启动已取消（会话已被取代）")
                        return@Thread
                    }
                    val inf = PreviewSession.withPy(sid) { core.pyOnnxInfo() }.orEmpty()
                    onStatus("ONNX 角色就绪：$inf")
                } else {
                    onStatus("正在加载本地 RVC/QNN 引擎…")
                    val created = PreviewSession.withPy(sid) {
                        core.pyStreamCreate(
                            profile = false,
                            key = key,
                            rms = rms,
                            idx = indexRate,
                            prot = protect,
                            block = 64,
                            nb = 12,
                            roleDir = roleDir,
                        )
                        true
                    }
                    if (created == null) {
                        onStatus("启动已取消（会话已被取代）")
                        return@Thread
                    }
                }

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
                rec = AudioRecord.Builder()
                    .setAudioSource(capSrc)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(INPUT_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(capEnc)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(inMin * 2, INPUT_BLOCK * 8 * 4))
                    .build()
                check(rec.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord 初始化失败" }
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

                // 【P0-03】只在自己仍是 owner 时才发布资源引用。
                // 否则旧 worker 迟到走到这里，会把**新会话**正在用的 recorder/player
                // 覆盖成自己的，导致 stop() 停错对象、新会话被静音。
                synchronized(stateLock) {
                    val h = holders.getOrPut(sid) { Holder() }
                    h.rec = rec
                    h.track = track
                    if (PreviewSession.isOwner(sid)) {
                        recorder = rec
                        player = track
                    }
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
                // 轻量降噪（RNNoise）：可选，麦克风先降噪再进机架/RVC
                val useRNNoise = core.rnNoiseEnabled()
                var rnn: RNNoiseDenoiser? = null
                if (useRNNoise && RNNoiseDenoiser.load()) {
                    val d = RNNoiseDenoiser()
                    if (d.create()) {
                        rnn = d
                        rnnRef = java.lang.ref.WeakReference(d)
                        onStatus("RNNoise 轻降噪已启用")
                    } else {
                        onStatus("RNNoise 引擎创建失败，本次不启用")
                    }
                }
                val rnnOut = FloatArray(INPUT_BLOCK + 480)
                // 效果机架（Echidna DSP）：开启时建引擎，麦克风先过机架再进 RVC
                val rackJson = core.rackJsonSafe()
                var rack: EchidnaRack? = null
                if (rackJson != null && EchidnaRack.load()) {
                    if (EchidnaRack.ensureEngine(INPUT_RATE, 1, rackJson)) {
                        rack = EchidnaRack
                        onStatus("效果机架已启用（门/EQ/压缩）")
                    } else {
                        onStatus("机架引擎创建失败，本次不启用机架")
                    }
                }
                val rackOut = FloatArray(INPUT_BLOCK)
                rec.startRecording()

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
                        aec = android.media.audiofx.AcousticEchoCanceler.create(rec.audioSessionId)
                        // 外放时必须开着，否则自己的声音会被录回来形成自激
                        aec?.enabled = speakerLike
                    }
                    if (android.media.audiofx.NoiseSuppressor.isAvailable()) {
                        ns = android.media.audiofx.NoiseSuppressor.create(rec.audioSessionId)
                        ns?.enabled = false
                    }
                    if (android.media.audiofx.AutomaticGainControl.isAvailable()) {
                        agc = android.media.audiofx.AutomaticGainControl.create(rec.audioSessionId)
                        agc?.enabled = false
                    }
                    onStatus(
                        if (speakerLike)
                            "输出走外放 → 已启用回声消除（防止自己的声音被录回来）"
                        else
                            "输出走耳机 → 已关闭系统 AGC/降噪/回声消除（保留原始麦克风信号）"
                    )
                    core.logToPy(
                        "[fx] AEC=${aec?.enabled} NS=${ns?.enabled} AGC=${agc?.enabled} " +
                            "outDev=$outDevType speakerLike=$speakerLike " +
                            "（可用 AEC=${android.media.audiofx.AcousticEchoCanceler.isAvailable()}）"
                    )
                }.onFailure {
                    // 部分厂商 ROM 会拒绝创建，不致命 —— 记录后继续
                    core.logToPy("[fx] 设置系统音效失败: ${it.message}")
                }
                track.play()
                // 【v232 / E4-1】记录采集与播放实际路由到的设备。
                // 必须在 rec.startRecording() **之后**读 —— 启动前 routedDevice 为 null。
                // 这是判断"到底用了哪个麦克风 / 是否回灌"的唯一可信证据。
                runCatching {
                    val rd = rec.routedDevice
                    val td = track.routedDevice
                    core.logToPy(
                        "[e4-route] rec_dev=${rd?.type}/${rd?.productName}/${rd?.address} " +
                            "track_dev=${td?.type}/${td?.productName}/${td?.address} " +
                            "src=$capSrc name=${sourceName(capSrc)}"
                    )
                }
                onStatus(if (useOnnxRole)
                    "ONNX 角色试听已启动（每 0.64s 出一段）"
                else
                    "App 内实时试听已启动（首段需等待模型前瞻）")

                // ============ 【v0.3.6 关键修复：不再霸占麦克风】 ============
                // 用户实测症状："这个软件直接抢了我的麦克风，他自己当麦克风了，
                //   导致我其他软件根本就发不出语音"
                //
                // 根因（两条，缺一不可）：
                //   ① Activity.onStop() 被刻意留空（原本为了"切走不停引擎"），
                //      所以 App 退到后台后 AudioRecord 仍然 startRecording。
                //      Android 的 AudioRecord 是**独占**资源，别的 App 抢不到焦点，
                //      微信/录音机就录不到声音，或被系统静音。
                //   ② 注入通道是**替换语义**（AudioPolicy LOOP_BACK 替掉原始麦克风），
                //      一旦注册成功，目标 App 能且只能收到我们写入的 AudioTrack。
                //      引擎没产出（模型崩/没启动）→ 目标 App 得到**纯静音**。
                //
                // 修复原则（按优先级）：
                //   A. 只在我们真的能供上声音时才持有麦克风。
                //   B. 引擎持续供不上 → 主动让路（释放麦克风 + 注销注入）。
                //
                // starveBlocks：连续多少个 20ms 读取周期引擎没吐出任何样本。
                // 原先写死 8（按 0.64s/块估算），但主循环每 20ms 读一次，8 次仅 160ms，
                // 连首个 640ms 块都没攒够就会必现误报。250 × 20ms = 5s 才符合真实失速判据。
                var starveBlocks = 0
                val STARVE_LIMIT = 250
                var starvedOut = false

                // ============ 【v0.4.0 新增：输入失效保护】 ============
                // 上一版只防「引擎零输出」，漏了一种更坏的情况：
                //   引擎有输出（因为喂进去的近静音特征它照样能"编"出声音），
                //   但**麦克风读到的是坏数据** —— 于是 starveBlocks 被不断清零，
                //   失速保护永远不触发，而目标 App 听到的是模型凭空编的"咿咿呀呀"。
                // 真机证据（v42，20:13）：
                //   [gain-k] ①read rms=0.00000~0.008  （正常说话 0.05~0.2）
                //   engineRate 43027 样本/秒           （引擎很"健康"）
                //   injectWritten 75s / 96s = 78%      （一直在写）
                //   自检 6 类全 RMS=0                  （目标 App 收到静音）
                // 根因是注入策略把本 App 自己的 AudioRecord 也接管了（自举自锁），
                // 采集端拿到的是自己写进去的内容。策略侧已用 excludeMixRule 修掉，
                // 这里补一层**运行时熔断**：真机上万一又出现，要立刻告诉用户并让路，
                // 而不是让用户对着"变声在跑"的界面跟空气说话。
                //
                // 判据：注入开着、且连续 N 个 20ms 块都近乎全零（|x| < 1e-4）。
                // 正常的静音环境底噪也有 1e-4~1e-2，精确到 1e-4 以下只有"数字静音"。
                var silentBlocks = 0
                val SILENT_LIMIT = 250          // 250 × 20ms = 5s
                var silentWarned = false
                // 【v234】回灌自激检测：外放时引擎输出会被自己的麦克风录回。
                // 判据（真机实测的自激特征）：连续多块满足
                //   · rms 恒定在 0.2~0.4（不随说话起伏）
                //   · 无一帧静音（<1%）
                //   · 平坦度 > 0.6（宽带，不是人声）
                // 一旦命中就自动降低播放音量并提示，避免越滚越响。
                var echoScore = 0
                var echoWarned = false
                // 【v233】PCM16 读取缓冲。采集已改为 HAL 原生 PCM16（见上方注释），
                // 在这里转成 float 再走后续链路 —— 下游（RNNoise/机架/引擎）全部不变。
                val pcm16 = ShortArray(INPUT_BLOCK)

                // 【P0-03】循环条件绑定**自己的代际**，不只是全局 running。
                // 旧写法 while(running)：新一轮 start() 会把 running 置回 true，
                // 于是旧 worker 发现 running=true 又继续跑 —— 两个 worker 同时
                // 持有 AudioRecord（第二次 create 直接失败，现象是"启动后没声音"）。
                while (PreviewSession.isOwner(sid) && !PreviewSession.isStopped(sid)) {
                    // 【v233】按实际编码读取：PCM16 → 显式转 float（1/32768）；
                    // FLOAT → 直接读。两者最终都落到同一个 input 数组，
                    // 下游处理逻辑完全一致。
                    val n: Int = if (capIsFloat) {
                        rec.read(input, 0, input.size, AudioRecord.READ_BLOCKING)
                    } else {
                        val m = rec.read(pcm16, 0, pcm16.size)
                        if (m > 0) {
                            for (i in 0 until m) input[i] = pcm16[i] / 32768.0f
                        }
                        m
                    }
                    if (n <= 0) continue
                    // 【v0.3.1 诊断：定位 pk=128 的放大来源】
                    // 真机已确认 Python 侧收到的 x48 rms 高达 36~51、pk 恰好 128.0，
                    // 而正常 PCM float 应在 [-1,1]。放大只可能发生在 Kotlin 内部这三步：
                    //   rec.read → rnn.process → rack.process
                    // 逐段打点，一次定位，不再靠猜。
                    // 【v0.3.7 诊断重做】旧版只在前 8 个块打点，且要手动加日志才生效
                    // —— 结果用户回传的日志里一条都没有，等于没诊断。
                    // 现在还统计"贴顶比例"（|x| > 0.95 的样本占比），
                    // 这是判断"是否被系统 AGC 压成方波"的直接指标：
                    //   正常语音 < 0.1% ；被压成方波 > 5%
                    if (n > 0) {
                        var s = 0.0; var pk = 0.0; var clipped = 0
                        for (i in 0 until n) {
                            val v = input[i]
                            s += v.toDouble() * v
                            val av = kotlin.math.abs(v)
                            if (av > pk) pk = av.toDouble()
                            if (av > 0.95) clipped++
                        }
                        val r = kotlin.math.sqrt(s / n)
                        clipAccum += clipped; clipTotal += n
                        // 【v0.4.20a / 磨砂 UI】暴露输入电平给波形动画
                        inputLevel = r.toFloat()
                        // ---- 输入失效熔断 ----
                        // 【P1-D】把"前台/后台"这个决定性因素纳入判定。
                        // 真机证据（2026-11-10 07:54）：AppOps 把 RECORD_AUDIO 限制为
                        // foreground，App 一退到后台，系统直接给 AudioRecord 返回静音，
                        // 读到 rms=0.00000。此时如果笼统报"采集端被占用或没权限"，
                        // 用户会去反复检查权限，而真正原因是"切后台了"。
                        val fg = runCatching {
                            val ai = context.applicationInfo
                            (context.getSystemService(android.content.Context.ACTIVITY_SERVICE)
                                as android.app.ActivityManager)
                                .runningAppProcesses?.firstOrNull { it.pid == android.os.Process.myPid() }
                                ?.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
                        }.getOrDefault(false)
                        // ---- 【v231 / 决定性取证：采集到的到底是不是人声】----
                        // 为什么必须在 Kotlin 侧也判一次：连续几轮我只看 Python 侧的
                        // in_rms / f0，而这两个都是**派生量**，无法区分「说话」与
                        // 「稳态噪声」。真机实测（2026-11-16 20:37 的 live_capture.wav）：
                        //   谱平坦度 p50 = 0.695（真人语音 0.46，白噪声 ≈1.0）
                        //   峰度        = 2.68（高斯=3.0，语音 >4）
                        //   20ms 帧 rms 最低 0.09，全程没有一帧静音（说话必有词间静音）
                        //   VAD 判为人声的帧 = 0 / 476
                        // 也就是说：麦克风拿到的是近似高斯的稳态噪声，不是语音。
                        // 这里用同样三个量在设备上直接算，不必等回传 wav。
                        runCatching {
                            var cross = 0
                            var prev = input[0]
                            for (i in 1 until n) {
                                if ((prev >= 0f) != (input[i] >= 0f)) cross++
                                prev = input[i]
                            }
                            // 过零率（8k 语音典型 0.05~0.15，宽带噪声 >0.15）
                            val zcr = cross.toDouble() / n
                            // 峰度：语音 >4（尖峰），高斯 ≈3，本机实测 2.68
                            var m2 = 0.0; var m4 = 0.0
                            for (i in 0 until n) {
                                val d = (input[i] - r).toDouble()
                                val d2 = d * d
                                m2 += d2; m4 += d2 * d2
                            }
                            m2 /= n; m4 /= n
                            val kurt = if (m2 > 1e-12) m4 / (m2 * m2) else 0.0
                            if (vaCount < 8 || vaCount % 200 == 0) {
                                core.logToPy(
                                    "[vad] t=${System.currentTimeMillis()} n=$n " +
                                        "rms=${"%.4f".format(r)} pk=${"%.4f".format(pk)} " +
                                        "zcr=${"%.4f".format(zcr)} kurt=${"%.2f".format(kurt)} " +
                                        "src=${sourceName(capSrc)} enc=${if (capIsFloat) "FLOAT" else "PCM16"} " +
                                        "recDev=${runCatching { rec.routedDevice?.productName }.getOrNull()}"
                                )
                            }
                            vaCount++
                            // 【v234】回灌自激判定：rms 恒定在 0.2~0.4、宽带(zcr 高)、
                            // 且这一块几乎没有静音帧 —— 三条同时成立就累计。
                            // 说话时 rms 会大幅起伏、必有大段静音，所以不会误判。
                            var zeroFrames = 0
                            var totFrames = 0
                            var kk = 0
                            while (kk + 160 <= n) {
                                var ss = 0.0
                                for (j in 0 until 160) ss += input[kk + j] * input[kk + j]
                                if (kk > 0) { /* no-op */ }
                                if (kotlin.math.sqrt(ss / 160) < 0.01) zeroFrames++
                                totFrames++
                                kk += 160
                            }
                            val silFrac = if (totFrames > 0) zeroFrames.toDouble() / totFrames else 1.0
                            val echoLike = r in 0.18..0.45 && zcr > 0.10 && silFrac < 0.02
                            if (echoLike) echoScore++ else if (echoScore > 0) echoScore--
                            if (!echoWarned && echoScore >= 8 && speakerLike) {
                                echoWarned = true
                                // 直接压下播放音量，切断自激的增益环
                                runCatching { track.setVolume(0.25f) }
                                core.logToPy(
                                    "[echo] 检测到自激回灌（echoScore=$echoScore rms=%.3f zcr=%.3f " +
                                        "sil=%.2f%%）→ 已把本地播放音量降到 25%%".format(
                                            r, zcr, silFrac * 100)
                                )
                                onStatus(
                                    "检测到外放声音被麦克风录回（自激）。已自动降低播放音量。" +
                                        "建议改用耳机，变声质量会明显更好。"
                                )
                            }
                        }
                        if (pk < 1e-4) {
                            silentBlocks++
                            // 【v229 / E5-1 / E5-2】全零读数时记录时间戳与系统态。
                            // 关键区分：是"系统把我的录音静音了"（isClientSilenced），
                            // 还是"麦克风有信号但读到了 0"（设备/权限问题）。
                            // 只在前 20 次落盘，避免日志被刷爆。
                            if (silentBlocks <= 20) {
                                val silenced = runCatching {
                                    val am = context.getSystemService(
                                        android.content.Context.AUDIO_SERVICE)
                                        as android.media.AudioManager
                                    am.activeRecordingConfigurations.any {
                                        it.clientAudioSource == MediaRecorder.AudioSource.VOICE_RECOGNITION &&
                                            it.isClientSilenced
                                    }
                                }.getOrDefault(false)
                                core.logToPy(
                                    "[e5-zero] t=${System.currentTimeMillis()} " +
                                        "n=${silentBlocks} recState=${rec.recordingState} " +
                                        "silenced=$silenced fg=$fg"
                                )
                            }
                        } else {
                            silentBlocks = 0
                            silentWarned = false
                        }
                        if (!silentWarned && silentBlocks >= SILENT_LIMIT &&
                            VirtualMicEngine.isRunning()) {
                            silentWarned = true
                            runCatching {
                                core.logToPy(
                                    "[input-dead] 连续 ${silentBlocks} 个块麦克风全零" +
                                        "（pk<1e-4）foreground=$fg，" +
                                        "判定采集端已被接管/无权限/后台静音"
                                )
                            }
                            runCatching { VirtualMicEngine.release(context) }
                            onStatus(
                                if (fg) {
                                    // 前台还全零 → 才是真正的"被别的 App 占用 / 无权限"
                                    "麦克风连续 5 秒读到全零 —— 采集端被其他应用占用或权限被拒，" +
                                        "已自动关闭注入并恢复原始麦克风。请确认没有别的 App 正在录音。"
                                } else {
                                    // 后台全零 → 系统限制，不是故障。说清楚，别让用户去查权限。
                                    "已切到后台：系统把本应用的录音限制为「仅前台」，" +
                                        "读到的是静音，因此自动关闭了注入。" +
                                        "需要在使用微信/游戏时变声，请保持前台服务开启后再试。"
                                }
                            )
                        }
                        if (dbgCount < 4 || (dbgCount % 50 == 0)) {
                            core.logToPy(
                                "[gain-k] ①read n=$n rms=${"%.5f".format(r)} " +
                                    "pk=${"%.5f".format(pk)} clip=${"%.2f".format(100.0 * clipped / n)}% " +
                                    "累计贴顶=${"%.3f".format(100.0 * clipAccum / clipTotal)}%"
                            )
                        }
                        dbgCount++
                    }
                    var block = input
                    var nproc = n
                    if (rnn != null && n > 0) {
                        val m = rnn.process(input, rnnOut)
                        if (m > 0) {
                            block = rnnOut; nproc = m
                            if (gainProbe < 8) {
                                var s = 0.0; var pk = 0.0
                                for (i in 0 until m) { val v = rnnOut[i]; s += v.toDouble() * v; if (kotlin.math.abs(v) > pk) pk = kotlin.math.abs(v).toDouble() }
                                core.logToPy("[gain-k] ② rnnoise n=$m rms=${"%.5f".format(kotlin.math.sqrt(s / m))} pk=${"%.5f".format(pk)}")
                            }
                        }
                    }
                    if (rack != null && nproc > 0) {
                        // 先记下机架输入峰值（机架会原地写 rackOut，之后 block 就被换掉了）
                        var preRackPk = 0.0
                        for (i in 0 until nproc) {
                            val v = kotlin.math.abs(block[i]).toDouble()
                            if (v > preRackPk) preRackPk = v
                        }
                        if (rackBypassed) {
                            // 已判定异常 → 本会话直接跳过机架，不再处理
                        } else if (rack.process(block, rackOut, nproc)) {
                            block = rackOut
                            if (gainProbe < 8) {
                                var s = 0.0; var pk = 0.0
                                for (i in 0 until nproc) { val v = rackOut[i]; s += v.toDouble() * v; if (kotlin.math.abs(v) > pk) pk = kotlin.math.abs(v).toDouble() }
                                core.logToPy("[gain-k] ③ rack n=$nproc rms=${"%.5f".format(kotlin.math.sqrt(s / nproc))} pk=${"%.5f".format(pk)}")
                                gainProbe++
                            }
                            // 【v0.3.3 机架自动体检：把"猜"换成"自愈"】
                            // 机架是 Kotlin 侧最后一个可能放大信号的环节
                            // （makeup gain / EQ / 压缩器姿态都会推高电平）。
                            // 连续 3 块输出峰值 > 输入峰值×2.5 且 >1.0 → 判定异常，
                            // 立即旁路并落盘原因，不让削波噪声继续进模型。
                            var outPk = 0.0
                            for (i in 0 until nproc) {
                                val v = kotlin.math.abs(rackOut[i]).toDouble()
                                if (v > outPk) outPk = v
                            }
                            if (preRackPk > 1e-4 && outPk > preRackPk * 2.5 && outPk > 1.0) {
                                rackBadCount++
                                if (rackBadCount >= 3) {
                                    rackBypassed = true
                                    core.logToPy(
                                        "[rack] 机架增益异常 in_pk=%.3f -> out_pk=%.3f，已自动旁路"
                                            .format(preRackPk, outPk))
                                }
                            } else {
                                rackBadCount = 0
                            }
                        }
                    } else if (gainProbe < 8) {
                        gainProbe++
                    }
                    val bytes = ByteArray(nproc * 4)
                    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                        .put(block, 0, nproc)
                    // 【P0-03 核心】push 一次 0.64s 块的推理，是整条链路里最长的一次
                    // Python 占用。它必须全程持锁，否则新会话的 create() 会与它并发
                    // 改写同一份模块级全局（_ROLE/_ACC/_OUT…）→ 状态错乱 / 静音。
                    // null = 已被新会话取代，本次什么都不做、直接退出循环。
                    val tPush0 = SystemClock.elapsedRealtimeNanos()
                    val out = PreviewSession.withPy(sid) {
                        if (useOnnxRole) core.pyOnnxPush(bytes) else core.pyStreamPush(bytes)
                    }
                    val pushNs = SystemClock.elapsedRealtimeNanos() - tPush0
                    if (out == null) {
                        break       // 旧代际，让位
                    }
                    // 仅在真正触发神经网络推理的块上报 ADPF 与更新耗时（排除 <10ms 的纯积攒/静音短路帧，
                    // 避免把均值拉低到 0.2ms 误导调度器把线程挪到小核）。
                    if (pushNs >= 10_000_000L) {
                        lastBlockMs = (pushNs / 1_000_000L).coerceAtLeast(1L)
                        val session = adpfSession
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && session != null) {
                            runCatching { session.reportActualWorkDuration(pushNs) }
                        }
                    }
                    if (out.isNotEmpty()) {
                        // 有产出就清零失速计数 —— 说明引擎是活的
                        starveBlocks = 0
                        engineProduced += (out.size / 4).toLong()
                        val samples = FloatArray(out.size / 4)
                        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(samples)
                        // 【v0.4.20a / 磨砂 UI】暴露输出电平给波形动画
                        runCatching {
                            var so = 0.0
                            for (v in samples) so += v.toDouble() * v
                            outputLevel = kotlin.math.sqrt(so / samples.size).toFloat()
                        }
                        // ① 本地扬声器播放（原有的试听通路）
                        // 【v229 / E4-3】静音自检时跳过本地播放，但保留注入。
                        // 这样能单独验证"扬声器→麦克风"这条声学回灌路径。
                        if (!muteLocalPlayback) {
                            track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
                        }
                        // ② 同时灌进虚拟声卡注入通道（若已开启）
                        //    RVC 输出是 40k float，注入通道是 48k PCM16，
                        //    writeRvcOutput 内部做重采样 + 软削波。
                        if (VirtualMicEngine.isRunning()) {
                            val w = VirtualMicEngine.writeRvcOutput(
                                samples, OUTPUT_RATE, injectGain,
                            )
                            if (w > 0) injectWritten += w
                        }
                    } else {
                        // 【v0.3.6】引擎这一块没吐出任何东西。
                        // 注意：用户不说话时块级静音门本来就会返回空，这是**正常**行为，
                        // 所以不能一空就报故障 —— 必须连续空够久才判定"引擎失速"。
                        starveBlocks++
                        if (starveBlocks == STARVE_LIMIT && !starvedOut) {
                            starvedOut = true
                            // 连续 8 块（约 5s）零输出 → 判定引擎失速。
                            // 若此时注入通道还开着，目标 App 正在听的就是**纯静音**，
                            // 这正是用户报的"其他软件根本发不出语音"。立即让路。
                            val injectOn = VirtualMicEngine.isRunning()
                            if (injectOn) {
                                runCatching { VirtualMicEngine.release(context) }
                                onStatus(
                                    "引擎约 5 秒无输出，注入会让对方听到静音 —— " +
                                        "已自动关闭注入，恢复原始麦克风"
                                )
                            } else {
                                onStatus("引擎约 5 秒无输出，请检查模型是否加载失败")
                            }
                            runCatching {
                                core.logToPy(
                                    "[starve] 连续 ${STARVE_LIMIT} 块零输出 injectWasOn=$injectOn"
                                )
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "preview failed", t)
                onStatus("试听失败：${t.message ?: t.javaClass.simpleName}")
            } finally {
                // ============ 【P0-03】资源释放顺序 ============
                // 先释放"只属于本线程"的东西（adpf/aec/ns/agc/rnn/rack），
                // 再碰共享字段 recorder/player —— 并且必须校验代际。
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { adpfSession?.close() }
                }
                adpfSession = null
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { agc?.release() }
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
                runCatching { track?.pause() }
                runCatching { track?.flush() }
                runCatching { track?.release() }
                // 【P0-03】注销本代的句柄登记 —— 否则表会随着启停次数一直长。
                synchronized(stateLock) {
                    holders.remove(sid)
                    liveWorkers.remove(sid)
                }
                runCatching<Unit> { rnnRef?.get()?.destroy() }
                runCatching { EchidnaRack.release() }

                // 【P0-03】只有 owner 才能清共享引用 + 动 Python 全局。
                // 旧实现无条件 `recorder = null; player = null` 且无条件 pyOnnxReset()
                // —— 旧 worker 迟到走到这里，会把新会话的 recorder/player 清成 null
                // （stop() 再也停不掉真资源 → 麦克风被永久占用），
                // 并把新会话刚 create 好的 Python 全局清空（→ 突然静音）。
                if (PreviewSession.endIfOwner(sid) {
                        if (useOnnxRole) core.pyOnnxReset() else core.pyStreamStop()
                    }
                ) {
                    synchronized(stateLock) {
                        // 再确认一次：resetIfOwner 已让位，这里仅当自己确实是"最后一任"
                        recorder = null
                        player = null
                    }
                } else {
                    runCatching {
                        core.logToPy("[p0-03] 旧会话 finally 跳过 reset（session=$sid 已被取代）")
                    }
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
            runCatching { core.logToPy("[p0-03] worker 启动失败，已回滚: ${t.message}") }
            onStatus("试听启动失败：${t.message ?: t.javaClass.simpleName}")
        }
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
        val rec: AudioRecord?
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

        // 解阻塞 rec.read()。放在锁外 —— stop() 内部会走 binder，别拖住锁。
        // 同样要覆盖所有代际（rec 只是"当前字段"，可能已不是卡住的那一只）。
        reapAllHolders()
        runCatching { rec?.stop() }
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
