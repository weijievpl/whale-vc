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
                track.play()
                onStatus(if (useOnnxRole)
                    "ONNX 角色试听已启动（每 0.64s 出一段）"
                else
                    "App 内实时试听已启动（首段需等待模型前瞻）")

                while (running) {
                    val n = rec.read(input, 0, input.size, AudioRecord.READ_BLOCKING)
                    if (n <= 0) continue
                    // 【v0.3.1 诊断：定位 pk=128 的放大来源】
                    // 真机已确认 Python 侧收到的 x48 rms 高达 36~51、pk 恰好 128.0，
                    // 而正常 PCM float 应在 [-1,1]。放大只可能发生在 Kotlin 内部这三步：
                    //   rec.read → rnn.process → rack.process
                    // 逐段打点，一次定位，不再靠猜。
                    if (gainProbe < 8 && n > 0) {
                        var s = 0.0; var pk = 0.0
                        for (i in 0 until n) { val v = input[i]; s += v.toDouble() * v; if (kotlin.math.abs(v) > pk) pk = kotlin.math.abs(v).toDouble() }
                        val r = kotlin.math.sqrt(s / n)
                        core.logToPy("[gain-k] ① read n=$n rms=${"%.5f".format(r)} pk=${"%.5f".format(pk)}")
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
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "preview failed", t)
                onStatus("试听失败：${t.message ?: t.javaClass.simpleName}")
            } finally {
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
