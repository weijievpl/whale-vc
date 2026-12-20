package com.rvc.app

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import com.rvc.app.nativeengine.NativeEngineConfig
import com.rvc.app.nativeengine.NativeModelStore
import com.rvc.app.nativeengine.NativeRvcEngine
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 离线音频 / 视频音轨整段变声（原生 ORT 引擎，免 Root）。
 *
 * 流程：MediaExtractor + MediaCodec 流式解码 → 下混单声道 → 三次插值重采样到 48k → 独立前级机架 →
 * 攒成档位 hop 送进**独立的** [NativeRvcEngine] 实例（与实时会话同一套模型、音高 / 检索 / 保护 / 包络参数、
 * 声学开关与拼接方式；生成器输出率按 P0 规则判定）→ 引擎合成线程上过独立后级机架 → 按 [OfflineRenderPlan]
 * 去掉固定延迟、与原文件逐点对齐 → 边算边写 48k 单声道 16 位 WAV。
 *
 * 边界：
 *  - 全程流式，内存只占几个块，不随文件时长增长；时长上限 [OfflineRenderPlan.MAX_SECONDS]，超出截断并标注；
 *  - 不碰实时会话的任何共享资源：引擎、机架句柄都是本次转换自有的，合成后端固定 ORT（不占 NPU 上下文）；
 *    实时变声运行中不允许开始，转换中途若实时变声被开启则立即中止；
 *  - 取消 / 失败时先等在途块交出再停引擎，保证合成线程不再使用即将释放的机架句柄；半成品文件删除。
 */
object OfflineAudioConverter {
    private const val TAG = "WhaleOffline"
    private const val OUT_DIR = "converted"
    private const val PRE_RACK_MAX_FRAMES = 4096
    private const val DEQUEUE_TIMEOUT_US = 10_000L

    data class Progress(
        val stage: String,
        val fraction: Float,
        val detail: String = "",
    )

    data class Result(
        val outputFile: File,
        val sourceUri: Uri,
        val sourceName: String,
        val roleName: String,
        val inputDurationSec: Double,
        val outputDurationSec: Double,
        val elapsedMs: Long,
        val truncated: Boolean,
        /** 推理失败、已补静音的块数（正常为 0）。 */
        val failedBlocks: Int = 0,
    ) {
        val rtf: Double
            get() = if (inputDurationSec > 0.05) (elapsedMs / 1000.0) / inputDurationSec else 0.0
    }

    /** 用户取消（不是错误：界面回到待选文件状态，不弹红色报错）。 */
    class Cancelled : RuntimeException("已取消转换，未生成文件")

    fun outputDir(context: Context): File = File(context.cacheDir, OUT_DIR)

    fun convert(
        context: Context,
        core: RvcCore,
        sourceUri: Uri,
        roleDir: File,
        roleName: String,
        pitch: Int,
        indexRate: Float,
        protect: Float,
        rmsMix: Float,
        cancelFlag: AtomicBoolean,
        onProgress: (Progress) -> Unit,
    ): Result {
        val startedAt = SystemClock.elapsedRealtime()
        if (AppAudioPreview.isRunning()) throw IllegalStateException("实时变声正在运行，请先停止实时变声再转换文件")
        val dir = outputDir(context).apply { mkdirs() }
        if (dir.usableSpace < OfflineRenderPlan.MIN_FREE_BYTES) {
            throw IllegalStateException("存储空间不足：至少需要 64 MB 空闲空间才能导出 WAV")
        }
        val prefs = core.prefs
        val tier = NativeEngineConfig.Tier.fromPref(prefs.getString("tier", "standard"))
        val splice = when (prefs.getString("splice_mode", "AUTO")) {
            "SOLA" -> NativeEngineConfig.SpliceMode.SOLA
            "FIXED_FADE" -> NativeEngineConfig.SpliceMode.FIXED_FADE
            else -> NativeEngineConfig.SpliceMode.AUTO
        }
        val config = NativeEngineConfig(
            roleDir = roleDir,
            tier = tier,
            modelStore = NativeModelStore(),
            f0Kind = if (prefs.getString("f0_backend", "rmvpe") == "fcpe") 1 else 0,
            pitchShift = pitch.toFloat(),
            indexRate = indexRate.coerceIn(0f, 1f),
            protect = protect.coerceIn(0f, 0.5f),
            rmsMix = rmsMix.coerceIn(0f, 1f),
            backend = NativeEngineConfig.BackendPreference.ORT,
            splice = splice,
        )
        val sourceName = displayName(context, sourceUri)
        val outFile = File(dir, "whale_${System.currentTimeMillis()}.wav")

        // 机架：与实时会话同一份参数（前后级拆分开关也一致），但用本次转换自有的原生句柄。
        val rackParams = EchidnaRack.fromPreferences(prefs)
        val splitStages = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_POST_RACK, true)
        val preRack = EchidnaRack.createDetached(
            OfflineRenderPlan.OUTPUT_RATE,
            if (splitStages) rackParams.toPreJson() else rackParams.toJson(),
            PRE_RACK_MAX_FRAMES,
        )
        val postRack = if (splitStages) {
            EchidnaRack.createDetached(OfflineRenderPlan.OUTPUT_RATE, rackParams.toPostJson(), EchidnaRack.POST_MAX_FRAMES)
        } else null

        val outputs = LinkedBlockingQueue<FloatArray>()
        // 在途上限比引擎名额少 1：onOutput 先于引擎释放名额，留 1 个余量保证 submitHop 永不丢块。
        val permits = Semaphore(NativeRvcEngine.MAX_IN_FLIGHT - 1)
        val failedBlocks = AtomicInteger(0)
        var engine: NativeRvcEngine? = null
        var writer: WavPcm16Writer? = null
        var submitted = 0L
        var received = 0L
        var success = false
        try {
            onProgress(Progress("加载模型与机架…", 0.02f, roleName))
            val e = NativeRvcEngine(
                config = config,
                filesDir = context.filesDir,
                onOutput = { pcm ->
                    // 离线引擎自有的合成线程：复制后交给转换线程写盘（不在合成线程做文件 IO）。
                    outputs.put(pcm.copyOf())
                    permits.release()
                },
                onStatus = { msg -> if (msg.contains("本块已补静音")) failedBlocks.incrementAndGet() },
                appContext = context.applicationContext,
                detachedPostRack = postRack,
            )
            engine = e
            e.start()
            checkAbort(cancelFlag)

            val hop = tier.blockSamples
            val latency = OfflineRenderPlan.latencySamples(
                NativeRvcEngine.WIN48, NativeRvcEngine.T, NativeRvcEngine.XF_FR, tier.block, NativeRvcEngine.UPP,
            )
            val w = WavPcm16Writer(outFile)
            writer = w
            var aligner: OfflineRenderPlan.OutputAligner? = null
            val pendingOut = ArrayList<FloatArray>()
            var expectedInput = -1L
            var lastReport = 0L

            fun report(stage: String) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastReport < 150L) return
                lastReport = now
                val done = received * hop
                val frac = OfflineRenderPlan.progress(done, if (expectedInput > 0) expectedInput + latency else -1L)
                val sec = done / OfflineRenderPlan.OUTPUT_RATE.toDouble()
                onProgress(Progress(stage, frac, "已处理 ${"%.1f".format(sec)}s · $roleName"))
            }

            fun drain() {
                while (true) {
                    val block = outputs.poll() ?: break
                    received++
                    val a = aligner
                    if (a == null) pendingOut.add(block) else writeAligned(a, w, block)
                }
            }

            fun feed(block: FloatArray) {
                val deadline = SystemClock.elapsedRealtime() + OfflineRenderPlan.BLOCK_TIMEOUT_MS
                while (!permits.tryAcquire(100, TimeUnit.MILLISECONDS)) {
                    drain()
                    checkAbort(cancelFlag)
                    if (SystemClock.elapsedRealtime() > deadline) throw IllegalStateException("离线推理超时（单块超过 30 秒），已中止")
                }
                val droppedBefore = e.dropped
                e.submitHop(block.copyOf(), System.nanoTime())
                if (e.dropped != droppedBefore) {
                    permits.release()
                    throw IllegalStateException("离线推理丢块，已中止（请重试）")
                }
                submitted++
                drain()
                report("变声中")
            }

            val assembler = OfflineRenderPlan.HopAssembler(hop) { feed(it) }
            val decoded = decodeTo48k(
                context, sourceUri, cancelFlag,
                onDuration = { us ->
                    if (us > 0) expectedInput = minOf(us * OfflineRenderPlan.OUTPUT_RATE / 1_000_000L, OfflineRenderPlan.MAX_INPUT_SAMPLES.toLong())
                },
                preRack = preRack,
                sink = { buf, n -> assembler.push(buf, n) },
            )
            if (decoded.samples == 0L) throw IllegalArgumentException("未能从该文件解码出音频（格式不支持或文件为空）")
            expectedInput = decoded.samples
            aligner = OfflineRenderPlan.OutputAligner(latency, decoded.samples).also { a ->
                pendingOut.forEach { writeAligned(a, w, it) }
                pendingOut.clear()
            }
            assembler.finish(OfflineRenderPlan.hopsFor(decoded.samples, hop, latency))

            // 等全部在途块交出。
            val deadline = SystemClock.elapsedRealtime() + OfflineRenderPlan.BLOCK_TIMEOUT_MS
            while (received < submitted) {
                checkAbort(cancelFlag)
                val block = outputs.poll(100, TimeUnit.MILLISECONDS)
                if (block != null) {
                    received++
                    aligner?.let { writeAligned(it, w, block) }
                    report("变声中")
                } else if (SystemClock.elapsedRealtime() > deadline) {
                    throw IllegalStateException("离线推理超时，已中止")
                }
            }
            onProgress(Progress("写出 WAV…", 0.99f, roleName))
            // 理论上逐点等长；万一少了（不应发生）补零，保证导出时长与原文件一致。
            val short = decoded.samples - w.samplesWritten
            if (short > 0) {
                val zeros = FloatArray(minOf(short, 48_000L).toInt())
                var left = short
                while (left > 0) {
                    val n = minOf(left, zeros.size.toLong()).toInt()
                    w.write(zeros, 0, n)
                    left -= n
                }
            }
            w.close()
            writer = null
            val outSec = w.samplesWritten / OfflineRenderPlan.OUTPUT_RATE.toDouble()
            success = true
            // 新结果就绪后才清理旧产物（取消 / 失败时旧结果仍可试听与导出）。
            dir.listFiles()?.filter { it.isFile && it.name.endsWith(".wav") && it != outFile }?.forEach { it.delete() }
            Log.i(TAG, "offline done src=$sourceName in=${decoded.samples} out=${w.samplesWritten} tier=$tier failed=${failedBlocks.get()} truncated=${decoded.truncated}")
            return Result(
                outputFile = outFile,
                sourceUri = sourceUri,
                sourceName = sourceName,
                roleName = roleName,
                inputDurationSec = decoded.samples / OfflineRenderPlan.OUTPUT_RATE.toDouble(),
                outputDurationSec = outSec,
                elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                truncated = decoded.truncated,
                failedBlocks = failedBlocks.get(),
            )
        } finally {
            runCatching { writer?.close() }
            val e = engine
            var idle = true
            if (e != null) {
                // 先等在途块交出（合成线程用完机架），再停引擎；超时则宁可不释放机架句柄也不冒险。
                if (submitted > received) {
                    val deadline = SystemClock.elapsedRealtime() + OfflineRenderPlan.BLOCK_TIMEOUT_MS
                    while (received < submitted && SystemClock.elapsedRealtime() < deadline) {
                        if (outputs.poll(100, TimeUnit.MILLISECONDS) != null) received++
                    }
                    idle = received >= submitted
                }
                runCatching { e.stop(silent = true) }
            }
            if (idle) runCatching { postRack?.close() } else Log.w(TAG, "在途块未交出，后级机架句柄不释放以免并发使用")
            runCatching { preRack?.close() }
            if (!success) outFile.delete()
        }
    }

    private fun writeAligned(aligner: OfflineRenderPlan.OutputAligner, writer: WavPcm16Writer, block: FloatArray) {
        val (from, len) = aligner.accept(block.size)
        if (len > 0) writer.write(block, from, len)
    }

    private fun checkAbort(cancelFlag: AtomicBoolean) {
        if (cancelFlag.get()) throw Cancelled()
        if (AppAudioPreview.isRunning()) throw IllegalStateException("实时变声已开启，离线转换已中止（两者不能同时运行）")
    }

    private class Decoded(val samples: Long, val truncated: Boolean)

    /**
     * 流式解码首条音轨 → 单声道 → 48k（三次插值）→ 前级机架（每段 ≤ 4096 点，与实时前级同上限），
     * 逐段交给 [sink]（缓冲复用，sink 须在返回前用完）。
     * 达到时长上限即停止解码并标记截断。
     */
    private fun decodeTo48k(
        context: Context,
        uri: Uri,
        cancelFlag: AtomicBoolean,
        onDuration: (Long) -> Unit,
        preRack: EchidnaRack.Detached?,
        sink: (FloatArray, Int) -> Unit,
    ): Decoded {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException("所选文件里没有音轨")
            extractor.selectTrack(track)
            val inFmt = extractor.getTrackFormat(track)
            val mime = inFmt.getString(MediaFormat.KEY_MIME) ?: throw IllegalArgumentException("无法识别音轨格式")
            if (inFmt.containsKey(MediaFormat.KEY_DURATION)) onDuration(inFmt.getLong(MediaFormat.KEY_DURATION))
            var rate = if (inFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) inFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
            var channels = if (inFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) inFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1
            var floatPcm = false
            val dec = runCatching { MediaCodec.createDecoderByType(mime) }
                .getOrElse { throw IllegalArgumentException("本机不支持解码该音频格式（$mime）") }
            codec = dec
            dec.configure(inFmt, null, null, 0)
            dec.start()

            val resampler = RvcResampler.Core()
            val info = MediaCodec.BufferInfo()
            var pcm16 = ShortArray(0)
            var pcmF = FloatArray(0)
            var mono = FloatArray(0)
            var out48 = FloatArray(0)
            val chunk = FloatArray(PRE_RACK_MAX_FRAMES)
            var total = 0L
            var truncated = false
            var inEos = false
            var outEos = false
            while (!outEos && !truncated) {
                checkAbort(cancelFlag)
                if (!inEos) {
                    val i = dec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (i >= 0) {
                        val buf = dec.getInputBuffer(i) ?: throw IllegalStateException("解码器输入缓冲不可用")
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            dec.queueInputBuffer(i, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inEos = true
                        } else {
                            dec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = dec.outputFormat
                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    floatPcm = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    continue
                }
                if (o < 0) continue
                val buf = dec.getOutputBuffer(o)
                if (buf != null && info.size > 0) {
                    if (rate !in 8_000..192_000 || channels !in 1..8) throw IllegalArgumentException("不支持的音频参数（${rate}Hz × ${channels} 声道）")
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val ordered = buf.order(ByteOrder.nativeOrder())
                    val frames: Int
                    if (floatPcm) {
                        val fb = ordered.asFloatBuffer()
                        val n = fb.remaining()
                        if (pcmF.size < n) pcmF = FloatArray(n)
                        fb.get(pcmF, 0, n)
                        if (mono.size < n / channels) mono = FloatArray(n / channels)
                        frames = OfflineRenderPlan.downmixFloat(pcmF, n, channels, mono)
                    } else {
                        val sb = ordered.asShortBuffer()
                        val n = sb.remaining()
                        if (pcm16.size < n) pcm16 = ShortArray(n)
                        sb.get(pcm16, 0, n)
                        if (mono.size < n / channels) mono = FloatArray(n / channels)
                        frames = OfflineRenderPlan.downmixPcm16(pcm16, n, channels, mono)
                    }
                    val need = resampler.maxOutputFor(frames, rate)
                    if (out48.size < need) out48 = FloatArray(need)
                    var m = resampler.processInto(mono, frames, rate, out48, cubic = true)
                    val room = OfflineRenderPlan.MAX_INPUT_SAMPLES - total
                    if (m > room) {
                        m = room.toInt()
                        truncated = true
                    }
                    var off = 0
                    while (off < m) {
                        val n = minOf(PRE_RACK_MAX_FRAMES, m - off)
                        System.arraycopy(out48, off, chunk, 0, n)
                        preRack?.processInPlace(chunk, n)
                        sink(chunk, n)
                        off += n
                    }
                    total += m
                }
                dec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outEos = true
            }
            return Decoded(total, truncated)
        } finally {
            codec?.let { c ->
                runCatching { c.stop() }
                runCatching { c.release() }
            }
            runCatching { extractor.release() }
        }
    }

    private fun displayName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: (uri.lastPathSegment ?: "音频文件")
}
