package com.rvc.app

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.OpenableColumns
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 离线音频/视频音轨变声引擎（借鉴 mobile-rvc，无需 Root）。
 *
 * 完整管线：
 *   任意音频/视频 URI (MP3/M4A/WAV/FLAC/OGG/MP4)
 *     → Android MediaExtractor + MediaCodec 解码为单声道 float
 *     → 跨帧相位连续线性重采样至 48 kHz float32
 *     → PreviewSession 排他租约保护下流式送入 ONNX RVC (create / push / flush / reset)
 *     → 40 kHz PCM16 软限幅流式写盘为标准 WAV（cacheDir/converted/）
 *
 * 全面安全边界：
 *   · 严格走 PreviewSession.acquireDiagLease()，绝不与实时变声并发污染 Python 全局 _ROLE。
 *   · 流式写盘（边算边落盘，结束回填 44B WAV 头），不把整段输出滞留内存。
 *   · 限制单次最长 300s（5 分钟），避免误选长视频导致 OOM 或长时间阻塞。
 *   · 支持随时 cancel，finally 必然释放 MediaCodec / MediaExtractor / 租约。
 */
object OfflineAudioConverter {

    private const val TARGET_IN_SR = 48_000
    private const val TARGET_OUT_SR = 40_000
    private const val PUSH_CHUNK_SAMPLES = 7_680 // 160ms @ 48k，兼顾低内存与进度流畅
    private const val MAX_DURATION_SEC = 300.0
    private const val MAX_KEEP_FILES = 8

    data class Progress(
        val stage: String,
        val fraction: Float, // 0f..1f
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
    ) {
        val rtf: Double
            get() = if (inputDurationSec > 0.05) (elapsedMs / 1000.0) / inputDurationSec else 0.0
    }

    fun convert(
        context: Context,
        core: RvcCore,
        sourceUri: Uri,
        roleName: String,
        pitch: Float,
        rmsMix: Float,
        indexRate: Float,
        f0Backend: String,
        blockSec: String,
        cancelFlag: AtomicBoolean,
        onProgress: (Progress) -> Unit,
    ): Result {
        if (AppAudioPreview.isRunning()) {
            error("实时变声正在运行，请先停止实时变声后再转换音频文件")
        }
        core.storageAccessProblem()?.let { error(it) }
        if (core.onnxModelDir() == null) {
            error("未找到可用 ONNX 模型，请先在「模型」页选择或导入完整模型")
        }

        val lease = PreviewSession.acquireDiagLease()
            ?: error("引擎正忙（实时变声或诊断自检占用中），请稍后再试")

        val t0 = SystemClock.elapsedRealtime()
        val displayName = queryDisplayName(context, sourceUri) ?: "audio"
        val outDir = File(context.cacheDir, "converted").apply { mkdirs() }
        pruneOldFiles(outDir)
        val safeRole = roleName.replace(Regex("[^\\p{L}\\p{N}_-]"), "_").ifBlank { "voice" }.take(24)
        val outFile = File(outDir, "whalevc_${safeRole}_${System.currentTimeMillis()}.wav")

        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var wavOut: BufferedOutputStream? = null
        var createdPy = false
        var outSamplesTotal = 0L
        var inSamples48kTotal = 0L
        var truncated = false
        var success = false

        try {
            onProgress(Progress("解析音频轨…", 0.02f, displayName))
            extractor = MediaExtractor().apply {
                setDataSource(context, sourceUri, null)
            }
            var audioTrack = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    trackFormat = fmt
                    break
                }
            }
            if (audioTrack < 0 || trackFormat == null) {
                error("所选文件不含可解码的音频轨道")
            }
            extractor.selectTrack(audioTrack)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)
                ?: error("无法识别音频编码格式")
            var srcRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var srcChannels = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            var pcmEncoding = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                trackFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)
            ) {
                trackFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }
            val durationUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                trackFormat.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }
            val estTotalSec = (durationUs / 1_000_000.0).coerceIn(0.0, MAX_DURATION_SEC)
            val maxIn48k = (MAX_DURATION_SEC * TARGET_IN_SR).toLong()

            if (cancelFlag.get()) error("已取消转换")

            onProgress(Progress("加载变声模型…", 0.06f, roleName))
            val created = lease.py {
                core.pyOnnxCreate(
                    useQnn = true,
                    pitch = pitch,
                    rmsMix = rmsMix,
                    indexRate = indexRate,
                    f0Backend = f0Backend,
                    blockSec = blockSec,
                    experimentalRelativeGate = false,
                    experimentalIndex = false,
                )
                true
            } ?: error("引擎租约被中断，请重试")
            createdPy = created

            if (cancelFlag.get()) error("已取消转换")

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(trackFormat, null, null, 0)
                start()
            }

            wavOut = BufferedOutputStream(FileOutputStream(outFile), 65_536)
            // 先写 44 字节 WAV 占位头，结束时用 RandomAccessFile 回填精确字节数
            wavOut.write(ByteArray(44))

            val resampler = Linear48kResampler(srcRate)
            val accum48k = FloatArray(PUSH_CHUNK_SAMPLES)
            var accumLen = 0
            val pushByteBuf = ByteArray(PUSH_CHUNK_SAMPLES * 4)

            fun emitOutBytes(outBytes: ByteArray) {
                if (outBytes.isEmpty()) return
                val count = outBytes.size / 4
                if (count <= 0) return
                val floats = FloatArray(count)
                ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats)
                val pcm16 = ByteArray(count * 2)
                for (i in 0 until count) {
                    var v = floats[i]
                    if (v > 1.0f) v = 1.0f else if (v < -1.0f) v = -1.0f
                    val s = (v * 32767.0f).roundToInt().coerceIn(-32768, 32767)
                    pcm16[i * 2] = (s and 0xFF).toByte()
                    pcm16[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                }
                wavOut?.write(pcm16)
                outSamplesTotal += count
            }

            fun flushAccumChunk() {
                if (accumLen <= 0) return
                val bytes = if (accumLen == PUSH_CHUNK_SAMPLES) pushByteBuf else ByteArray(accumLen * 4)
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                    .put(accum48k, 0, accumLen)
                val out = lease.py { core.pyOnnxPush(bytes) } ?: error("引擎租约已中断")
                emitOutBytes(out)
                inSamples48kTotal += accumLen
                accumLen = 0

                val doneSec = inSamples48kTotal.toDouble() / TARGET_IN_SR
                val frac = if (estTotalSec > 0.1) {
                    (0.08f + (doneSec / estTotalSec).toFloat().coerceIn(0f, 1f) * 0.84f)
                } else {
                    0.5f
                }
                onProgress(
                    Progress(
                        stage = "正在变声推理…",
                        fraction = frac,
                        detail = "${"%.1f".format(doneSec)}s" +
                            if (estTotalSec > 0.1) " / ${"%.1f".format(estTotalSec)}s" else "",
                    ),
                )
            }

            fun feedMonoSamples(mono: FloatArray, count: Int) {
                val resampled = resampler.process(mono, count)
                var off = 0
                while (off < resampled.size) {
                    if (inSamples48kTotal + accumLen >= maxIn48k) {
                        truncated = true
                        break
                    }
                    val space = PUSH_CHUNK_SAMPLES - accumLen
                    val remainingCap = (maxIn48k - (inSamples48kTotal + accumLen)).toInt()
                    val take = minOf(space, resampled.size - off, remainingCap)
                    if (take <= 0) {
                        truncated = true
                        break
                    }
                    System.arraycopy(resampled, off, accum48k, accumLen, take)
                    accumLen += take
                    off += take
                    if (accumLen == PUSH_CHUNK_SAMPLES) {
                        flushAccumChunk()
                        if (cancelFlag.get()) error("已取消转换")
                    }
                }
            }

            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false
            while (!outputEos && !truncated) {
                if (cancelFlag.get()) error("已取消转换")

                if (!inputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, 0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputEos = true
                            } else {
                                codec.queueInputBuffer(
                                    inIdx, 0, sampleSize,
                                    extractor.sampleTime.coerceAtLeast(0L), 0,
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val mono = decodeToMonoFloat(outBuf, srcChannels, pcmEncoding)
                            if (mono.isNotEmpty()) {
                                feedMonoSamples(mono, mono.size)
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputEos = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = codec.outputFormat
                        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            resampler.updateRate(srcRate)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                            fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                        ) {
                            pcmEncoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                }
            }

            if (cancelFlag.get()) error("已取消转换")

            // 送完尾部残余块 + 调用 flush 吐出全部前瞻/EQ 尾帧
            flushAccumChunk()
            onProgress(Progress("收尾封装 WAV…", 0.94f, "补全尾音"))
            val tail = lease.py { core.pyOnnxFlush() } ?: ByteArray(0)
            emitOutBytes(tail)

            wavOut.flush()
            wavOut.close()
            wavOut = null

            if (outSamplesTotal <= 0L) {
                error("转换未产出有效音频（输入文件可能过短或全程静音）")
            }

            patchWavHeader(outFile, TARGET_OUT_SR, 1, 16, outSamplesTotal * 2L)
            success = true

            val elapsedMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
            val inSec = inSamples48kTotal.toDouble() / TARGET_IN_SR
            val outSec = outSamplesTotal.toDouble() / TARGET_OUT_SR
            onProgress(Progress("转换完成", 1f, "${"%.1f".format(outSec)}s WAV"))

            return Result(
                outputFile = outFile,
                sourceUri = sourceUri,
                sourceName = displayName,
                roleName = roleName,
                inputDurationSec = inSec,
                outputDurationSec = outSec,
                elapsedMs = elapsedMs,
                truncated = truncated,
            )
        } finally {
            runCatching { wavOut?.close() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor?.release() }
            if (createdPy) {
                runCatching { lease.py { core.pyOnnxReset() } }
            }
            lease.close()
            if (!success) {
                runCatching { outFile.delete() }
            }
        }
    }

    private fun decodeToMonoFloat(buf: ByteBuffer, channels: Int, pcmEncoding: Int): FloatArray {
        val dup = buf.slice().order(ByteOrder.LITTLE_ENDIAN)
        val ch = channels.coerceAtLeast(1)
        return when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val fb = dup.asFloatBuffer()
                val totalFloats = fb.remaining()
                val frames = totalFloats / ch
                val out = FloatArray(frames)
                for (f in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until ch) sum += fb.get()
                    out[f] = (sum / ch).coerceIn(-1f, 1f)
                }
                out
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                val totalBytes = dup.remaining()
                val frames = totalBytes / ch
                val out = FloatArray(frames)
                for (f in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until ch) {
                        val u = dup.get().toInt() and 0xFF
                        sum += (u - 128) / 128.0f
                    }
                    out[f] = (sum / ch).coerceIn(-1f, 1f)
                }
                out
            }
            else -> {
                val sb = dup.asShortBuffer()
                val totalShorts = sb.remaining()
                val frames = totalShorts / ch
                val out = FloatArray(frames)
                for (f in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until ch) sum += sb.get() / 32768.0f
                    out[f] = (sum / ch).coerceIn(-1f, 1f)
                }
                out
            }
        }
    }

    /** 跨块相位连续线性重采样到 48 kHz。 */
    private class Linear48kResampler(initialSrcRate: Int) {
        private var srcRate = initialSrcRate.coerceAtLeast(8_000)
        private var phase = 0.0
        private var hasPrev = false
        private var prevSample = 0f

        fun updateRate(rate: Int) {
            if (rate >= 8_000 && rate != srcRate) {
                srcRate = rate
            }
        }

        fun process(input: FloatArray, count: Int): FloatArray {
            if (count <= 0) return FloatArray(0)
            if (srcRate == TARGET_IN_SR) {
                prevSample = input[count - 1]
                hasPrev = true
                return if (count == input.size) input else input.copyOf(count)
            }
            val step = srcRate.toDouble() / TARGET_IN_SR.toDouble()
            val estOut = ((count / step) + 4).toInt().coerceAtLeast(1)
            val out = FloatArray(estOut)
            var outLen = 0
            var pos = phase
            val lastIdx = count - 1
            while (pos < count) {
                val i0 = kotlin.math.floor(pos).toInt()
                val frac = (pos - i0).toFloat()
                val s0 = when {
                    i0 < 0 -> if (hasPrev) prevSample else input[0]
                    i0 <= lastIdx -> input[i0]
                    else -> input[lastIdx]
                }
                val s1 = if (i0 + 1 <= lastIdx) input[i0 + 1] else input[lastIdx]
                if (outLen >= out.size) break
                out[outLen++] = s0 + (s1 - s0) * frac
                pos += step
            }
            phase = pos - count
            prevSample = input[lastIdx]
            hasPrev = true
            return if (outLen == out.size) out else out.copyOf(outLen)
        }
    }

    private fun patchWavHeader(
        file: File,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        dataBytes: Long,
    ) {
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val chunkSize = (36L + dataBytes).coerceAtMost(0xFFFFFFFFL)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put('R'.code.toByte()); put('I'.code.toByte()); put('F'.code.toByte()); put('F'.code.toByte())
            putInt(chunkSize.toInt())
            put('W'.code.toByte()); put('A'.code.toByte()); put('V'.code.toByte()); put('E'.code.toByte())
            put('f'.code.toByte()); put('m'.code.toByte()); put('t'.code.toByte()); put(' '.code.toByte())
            putInt(16) // PCM fmt chunk size
            putShort(1) // PCM format = 1
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put('d'.code.toByte()); put('a'.code.toByte()); put('t'.code.toByte()); put('a'.code.toByte())
            putInt(dataBytes.coerceAtMost(0xFFFFFFFFL).toInt())
        }.array()
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0L)
            raf.write(header)
        }
    }

    private fun queryDisplayName(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/')
    }.getOrNull()

    private fun pruneOldFiles(dir: File) {
        runCatching {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }
                ?.sortedByDescending { it.lastModified() }
                ?: return
            if (files.size > MAX_KEEP_FILES) {
                files.drop(MAX_KEEP_FILES).forEach { runCatching { it.delete() } }
            }
        }
    }
}
