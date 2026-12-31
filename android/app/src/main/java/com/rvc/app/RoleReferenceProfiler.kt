package com.rvc.app

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.rvc.app.nativeengine.GtcrnFft
import java.io.File
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.pow

/** Analyze up to ten seconds of a reference clip and store a bounded role-local profile. */
object RoleReferenceProfiler {
    const val MAX_SECONDS = 10
    const val MAX_META_BYTES = 16 * 1024
    const val MIN_REFERENCE_SECONDS = 2
    internal fun hasMinimumReferenceDuration(sampleCount16k: Int): Boolean = sampleCount16k >= MIN_REFERENCE_SECONDS * 16_000
    internal fun referenceSampleLimit(sampleRate: Int): Int = (sampleRate.coerceAtLeast(1).toLong() * MAX_SECONDS).coerceAtMost(192_000L * MAX_SECONDS).toInt()
    internal fun sampleRateOrDefault(hasKey: Boolean, value: Int): Int = if (hasKey) value.coerceAtLeast(1) else 48_000
    internal fun channelCountOrDefault(hasKey: Boolean, value: Int): Int = if (hasKey) value.coerceIn(1, 8) else 1

    data class Profile(
        val refF0Hz: Float,
        val spectralBands5: List<Float>,
        val sourceLabel: String,
        val updatedAt: Long,
    )

    fun analyzeAndSave(context: Context, uri: Uri, filesDir: File, roleDir: File, sourceLabel: String): Profile {
        require(roleDir.isDirectory) { "当前角色目录不可用" }
        val pcm = decodeTo16k(context, uri)
        require(hasMinimumReferenceDuration(pcm.size)) { "参考音频不足 $MIN_REFERENCE_SECONDS 秒" }
        val pitch = com.rvc.app.nativeengine.F0Choice.plan(AppPrefs.main(context), filesDir)
        val f0Frames = VoiceCalibrationF0.estimate(filesDir, pcm, pitch.candidates).frames
        val profile = analyzePcm16k(pcm, f0Frames, sourceLabel, System.currentTimeMillis())
        write(roleDir, profile)
        return profile
    }

    fun analyzePcm16k(pcm16k: FloatArray, f0Frames: FloatArray = VoiceAutoCalibrator.estimateF0Frames(pcm16k), sourceLabel: String = "参考素材", updatedAt: Long = System.currentTimeMillis()): Profile {
        val f0 = f0Frames.filter { it.isFinite() && it in 50f..1000f }
        val median = if (f0.isEmpty()) 0f else VoiceAutoCalibrator.robustMedian(f0)
        return Profile(median, spectralBands5(pcm16k).toList(), sourceLabel.take(512), updatedAt)
    }

    internal fun decodePcmSlice(buffer: java.nio.ByteBuffer, offset: Int, size: Int, channels: Int, isFloat: Boolean): FloatArray {
        require(offset >= 0 && size >= 0 && channels in 1..8 && offset + size <= buffer.limit())
        val bytesPerSample = if (isFloat) 4 else 2
        val frameBytes = channels * bytesPerSample
        val frames = size / frameBytes
        val b = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        b.position(offset); b.limit(offset + frames * frameBytes)
        return FloatArray(frames) {
            var sum=0f
            repeat(channels) { sum += if (isFloat) b.getFloat() else b.getShort() / 32768f }
            sum / channels
        }
    }

    /** Five relative-energy bands: <120, 120–350, 350–1k, 1k–3.2k, 3.2k–8k. */
    fun spectralBands5(pcm16k: FloatArray): FloatArray {
        val energy = DoubleArray(5)
        val frame = FloatArray(GtcrnFft.SIZE)
        val re = FloatArray(GtcrnFft.SIZE)
        val im = FloatArray(GtcrnFft.SIZE)
        val cutoffs = floatArrayOf(0f, 120f, 350f, 1000f, 3200f, 8000f)
        val binHz = 16_000f / GtcrnFft.SIZE
        val bandEdges = IntArray(cutoffs.size) { (cutoffs[it] / binHz).toInt().coerceIn(0, GtcrnFft.SIZE / 2) }
        var frames = 0
        var start = 0
        while (start < pcm16k.size) {
            for (i in frame.indices) frame[i] = if (start + i < pcm16k.size) pcm16k[start + i] else 0f
            for (i in frame.indices) { re[i] = frame[i] * GtcrnFft.sqrtHann[i]; im[i] = 0f }
            GtcrnFft.transform(re, im)
            for (band in 0 until 5) {
                val lo = bandEdges[band].coerceAtLeast(1)
                val hi = bandEdges[band + 1].coerceAtMost(GtcrnFft.SIZE / 2)
                for (k in lo until hi) energy[band] += re[k].toDouble() * re[k] + im[k].toDouble() * im[k]
            }
            frames++
            start += GtcrnFft.HOP
        }
        if (frames > 0) for (i in energy.indices) energy[i] /= frames
        val total = energy.sum().coerceAtLeast(1e-20)
        return FloatArray(5) { i ->
            val relative = (energy[i] / total).coerceAtLeast(10.0.pow(-12.0))
            (10.0 * log10(relative)).toFloat()
        }
    }

    /** Directional EQ compensation: a brighter role spectrum yields positive high-band dB. */
    fun recommendEq(roleRelDb: FloatArray, userRelDb: FloatArray): FloatArray {
        require(roleRelDb.size == 5 && userRelDb.size == 5)
        return FloatArray(5) { b -> ((roleRelDb[b] - userRelDb[b]) * 0.5f).coerceIn(-6f, 6f) }
    }

    /** Add a directory-supplied F0 hint without discarding a user's existing profile. */
    /** 用户在声纹标定卡点的目标音域，当作「模型参考音」的估算值写入时用的来源标签。 */
    const val TARGET_ESTIMATE_LABEL = "目标音域估算"

    fun writeCatalogReference(roleDir: File, refF0Hz: Float, sourceLabel: String = "catalog preset") {
        require(roleDir.isDirectory && refF0Hz.isFinite() && refF0Hz in 70f..500f)
        val metaFile = File(roleDir, "role_meta.json")
        val previous = if (metaFile.isFile && metaFile.length() <= MAX_META_BYTES) {
            runCatching { org.json.JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrNull()
        } else null
        val bands = previous?.optJSONArray("spectralBands5") ?: org.json.JSONArray().apply { repeat(5) { put(0.0) } }
        require(bands.length() == 5)
        val json = (previous ?: org.json.JSONObject())
            .put("refF0Hz", refF0Hz.toDouble())
            .put("spectralBands5", bands)
            .put("sourceLabel", sourceLabel.take(512))
            .put("updatedAt", System.currentTimeMillis())
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_META_BYTES) { "role_meta.json 超过 16 KiB" }
        val dest = File(roleDir, "role_meta.json")
        val temp = File(roleDir, ".role_meta-${System.nanoTime()}.tmp")
        try {
            temp.writeBytes(bytes)
            require(temp.renameTo(dest) || (dest.delete() && temp.renameTo(dest))) { "无法保存角色档案" }
        } finally { temp.delete() }
    }

    fun write(roleDir: File, profile: Profile) {
        require(roleDir.isDirectory)
        require(profile.spectralBands5.size == 5 && profile.spectralBands5.all { it.isFinite() })
        val json = org.json.JSONObject()
            .put("refF0Hz", profile.refF0Hz.toDouble())
            .put("spectralBands5", org.json.JSONArray().apply { profile.spectralBands5.forEach { put(it.toDouble()) } })
            .put("sourceLabel", profile.sourceLabel.take(512))
            .put("updatedAt", profile.updatedAt)
            .toString()
        val bytes = json.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_META_BYTES) { "role_meta.json 超过 16 KiB" }
        val dest = File(roleDir, "role_meta.json")
        val temp = File(roleDir, ".role_meta-${System.nanoTime()}.tmp")
        try {
            temp.writeBytes(bytes)
            if (dest.exists() && !dest.delete()) error("无法替换角色档案")
            require(temp.renameTo(dest)) { "无法保存角色档案" }
        } finally { temp.delete() }
    }

    fun read(roleDir: File): Profile? = runCatching {
        val file = File(roleDir, "role_meta.json")
        if (!file.isFile || file.length() > MAX_META_BYTES) return null
        val json = org.json.JSONObject(file.readText(Charsets.UTF_8))
        val arr = json.getJSONArray("spectralBands5")
        if (arr.length() != 5) return null
        val bands = List(5) { arr.getDouble(it).toFloat().also { v -> require(v.isFinite()) } }
        val f0 = json.optDouble("refF0Hz", 0.0).toFloat()
        if (!f0.isFinite() || f0 < 0f || f0 > 1000f) return null
        Profile(f0, bands, json.optString("sourceLabel").take(512), json.optLong("updatedAt"))
    }.getOrNull()

    const val MAX_EMPTY_LOOPS = 500

    private fun decodeTo16k(context: Context, uri: Uri): FloatArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException("参考视频/音频没有音轨")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: error("音频 MIME 缺失")
            codec = MediaCodec.createDecoderByType(mime).also { it.configure(format, null, null, 0); it.start() }
            val info = MediaCodec.BufferInfo()
            var inputEos = false; var outputEos = false
            var rate = sampleRateOrDefault(format.containsKey(MediaFormat.KEY_SAMPLE_RATE), if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48_000)
            var channels = channelCountOrDefault(format.containsKey(MediaFormat.KEY_CHANNEL_COUNT), if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1)
            var pcmFloat = false
            var totalSamples = 0
            var emptyLoops = 0
            var maxSamples = referenceSampleLimit(rate)
            val decodedChunks = ArrayList<FloatArray>()
            while (!outputEos && totalSamples < maxSamples) {
                if (!inputEos) {
                    val inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val input = codec.getInputBuffer(inputIndex) ?: continue
                        input.clear()
                        val size = extractor.readSampleData(input, 0)
                        if (size < 0) { codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputEos = true }
                        else { codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0); extractor.advance() }
                    }
                }
                when (val outIndex = codec.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        rate = sampleRateOrDefault(f.containsKey(MediaFormat.KEY_SAMPLE_RATE), if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48_000)
                        channels = channelCountOrDefault(f.containsKey(MediaFormat.KEY_CHANNEL_COUNT), if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1)
                        maxSamples = referenceSampleLimit(rate)
                        if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmFloat = f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (++emptyLoops >= MAX_EMPTY_LOOPS) throw IllegalArgumentException("参考媒体解码无进展，已停止读取")
                    }
                    else -> if (outIndex >= 0) {
                        emptyLoops = 0
                        val output = codec.getOutputBuffer(outIndex)
                        if (output != null && info.size > 0) {
                            val samples = decodePcmSlice(output, info.offset, info.size, channels, pcmFloat)
                            val remaining = (maxSamples - totalSamples).coerceAtLeast(0)
                            val take = minOf(samples.size, remaining)
                            if (take > 0) decodedChunks += samples.copyOf(take)
                            totalSamples += take
                        }
                        outputEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                }
            }
            val retained = minOf(totalSamples, maxSamples)
            val mono = FloatArray(retained)
            var copied = 0
            for (chunk in decodedChunks) {
                val take = minOf(chunk.size, retained - copied)
                if (take <= 0) break
                chunk.copyInto(mono, copied, 0, take)
                copied += take
            }
            return resampleLinear(mono, rate, 16_000)
        } finally {
            runCatching { codec?.stop() }; runCatching { codec?.release() }; runCatching { extractor.release() }
        }
    }

    private fun resampleLinear(source: FloatArray, sourceRate: Int, targetRate: Int): FloatArray {
        if (source.isEmpty()) return FloatArray(0)
        if (sourceRate == targetRate) return source
        val count = (source.size.toDouble() * targetRate / sourceRate).toInt().coerceAtLeast(1)
        return FloatArray(count) { i ->
            val pos = i.toDouble() * sourceRate / targetRate
            val lo = pos.toInt().coerceIn(0, source.lastIndex); val hi = (lo + 1).coerceAtMost(source.lastIndex)
            val f = (pos - lo).toFloat(); source[lo] + (source[hi] - source[lo]) * f
        }
    }
}
