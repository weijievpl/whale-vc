package com.rvc.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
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
    private const val INPUT_RATE = 48_000
    private const val OUTPUT_RATE = 40_000
    private const val INPUT_BLOCK = 960 // 20ms @ 48k，避免 AudioRecord 大块堆积

    @Volatile private var running = false
    private var worker: Thread? = null
    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null

    /** 累计已灌入虚拟声卡注入通道的样本数（PCM16 @48k）。 */
    @Volatile var injectWritten: Long = 0L
        private set

    /** 累计 RVC 引擎产出的样本数（float @40k）。为 0 = 引擎根本没出声音。 */
    @Volatile var engineProduced: Long = 0L
        private set

    /** RVC 每块推理耗时（毫秒），用于判断是否跑得动。 */
    @Volatile var lastBlockMs: Long = 0L
        private set

    /** 灌进注入通道的额外增益。1.0 = 与本地扬声器同音量。 */
    @Volatile var injectGain: Float = 1.0f

    fun isRunning(): Boolean = running

    /** 引擎选择：true=ONNX 角色（HTP/CPU，无需角色包），false=旧 QNN 角色包链路。 */
    @Volatile var useOnnxRole: Boolean = true

    /** ONNX 角色变调（半音）。 */
    @Volatile var onnxPitch: Float = 0f

    /** ONNX 角色音色索引强度（0=关）。实测最优 0.2，见 RvcCore.DEFAULT_INDEX_RATE。 */
    @Volatile var onnxIndexRate: Float = RvcCore.DEFAULT_INDEX_RATE

    /** ONNX 角色 rms 包络混合比。实测 0.25 比 P9 默认 0.75 保真度高约 0.017。 */
    @Volatile var onnxRmsMix: Float = 0.25f

    @Synchronized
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
        if (running) return
        running = true
        injectWritten = 0L
        engineProduced = 0L
        lastBlockMs = 0L
        worker = Thread({
            var rec: AudioRecord? = null
            var track: AudioTrack? = null
            var rnnRef: java.lang.ref.WeakReference<RNNoiseDenoiser>? = null
            // 【v0.3.7】系统音频后处理器（AGC/NS/AEC）—— 必须在 try 外声明，
            // 因为 finally 里要释放。不释放会导致下次启动 create() 失败。
            var aec: android.media.audiofx.AcousticEchoCanceler? = null
            var ns: android.media.audiofx.NoiseSuppressor? = null
            var agc: android.media.audiofx.AutomaticGainControl? = null
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                if (useOnnxRole) {
                    onStatus("正在加载 ONNX 角色引擎…")
                    core.pyOnnxCreate(
                        useQnn = true,
                        pitch = onnxPitch,
                        rmsMix = onnxRmsMix,
                        indexRate = onnxIndexRate,
                    )
                    onStatus("ONNX 角色就绪：" + core.pyOnnxInfo())
                } else {
                    onStatus("正在加载本地 RVC/QNN 引擎…")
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
                }

                val inMin = AudioRecord.getMinBufferSize(
                    INPUT_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_FLOAT,
                ).coerceAtLeast(INPUT_BLOCK * 4)
                rec = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(INPUT_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(inMin * 2, INPUT_BLOCK * 8))
                    .build()
                check(rec.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord 初始化失败" }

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

                recorder = rec
                player = track
                val input = FloatArray(INPUT_BLOCK)
                var gainProbe = 0
                // 【v0.3.7】贴顶统计累加器 + 诊断打点计数（见 ①read 处）
                var clipAccum = 0L
                var clipTotal = 0L
                var dbgCount = 0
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
                runCatching {
                    if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                        aec = android.media.audiofx.AcousticEchoCanceler.create(rec.audioSessionId)
                        aec?.enabled = false
                    }
                    if (android.media.audiofx.NoiseSuppressor.isAvailable()) {
                        ns = android.media.audiofx.NoiseSuppressor.create(rec.audioSessionId)
                        ns?.enabled = false
                    }
                    if (android.media.audiofx.AutomaticGainControl.isAvailable()) {
                        agc = android.media.audiofx.AutomaticGainControl.create(rec.audioSessionId)
                        agc?.enabled = false
                    }
                    onStatus("已关闭系统 AGC/降噪/回声消除（保留原始麦克风信号）")
                    core.logToPy(
                        "[fx] AEC=${aec != null} NS=${ns != null} AGC=${agc != null} 全部禁用"
                    )
                }.onFailure {
                    // 部分厂商 ROM 会拒绝创建，不致命 —— 记录后继续
                    core.logToPy("[fx] 关闭系统音效失败: ${it.message}")
                }
                track.play()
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
                // starveBlocks：连续多少块引擎没吐出任何样本。
                // 0.64s/块，8 块 ≈ 5s —— 正常人说话不会 5s 一片空白，
                // 足够区分"用户不说话"（块级静音门本来就会返回空）与"引擎坏了"。
                var starveBlocks = 0
                val STARVE_LIMIT = 8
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

                while (running) {
                    val n = rec.read(input, 0, input.size, AudioRecord.READ_BLOCKING)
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
                        // ---- 输入失效熔断 ----
                        if (pk < 1e-4) {
                            silentBlocks++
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
                                        "（pk<1e-4），判定采集端已被接管/无权限，" +
                                        "自动关闭注入以免对方听静音"
                                )
                            }
                            runCatching { VirtualMicEngine.release(context) }
                            onStatus(
                                "麦克风连续 5 秒读到全零 —— 采集端被占用或没权限，" +
                                    "已自动关闭注入并恢复原始麦克风。" +
                                    "请确认没有别的 App 正在录音，然后重试。"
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
                    val out = if (useOnnxRole) core.pyOnnxPush(bytes) else core.pyStreamPush(bytes)
                    if (out.isNotEmpty()) {
                        // 有产出就清零失速计数 —— 说明引擎是活的
                        starveBlocks = 0
                        engineProduced += (out.size / 4).toLong()
                        val samples = FloatArray(out.size / 4)
                        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(samples)
                        // ① 本地扬声器播放（原有的试听通路）
                        track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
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
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { agc?.release() }
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
                runCatching { track?.pause() }
                runCatching { track?.flush() }
                runCatching { track?.release() }
                recorder = null
                player = null
                runCatching<Unit> { rnnRef?.get()?.destroy() }
                runCatching { EchidnaRack.release() }
                if (useOnnxRole) runCatching { core.pyOnnxReset() }
                else runCatching { core.pyStreamStop() }
                running = false
            }
        }, "rvc-app-preview")
        worker!!.start()
    }

    @Synchronized
    fun stop() {
        running = false
        runCatching { recorder?.stop() } // unblock AudioRecord.read
        worker?.interrupt()
        worker = null
    }
}
