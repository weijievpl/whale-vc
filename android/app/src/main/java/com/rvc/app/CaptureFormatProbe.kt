package com.rvc.app

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 【v233】采集源 × 编码格式 矩阵探测：定位"响亮噪声"的真正来源。
 *
 * 【为什么必须做这个】
 * v232 的探针（PCM_16BIT）显示 6 个 source 全都能录到人声，
 * 其中 VOICE_RECOGNITION 是全静音（rms=0.0040、静音帧 100%）：
 *
 *   source                  rms     pk    平坦   峰度   基音Hz  静音%
 *   MIC                   0.0461  0.446  0.370  20.63  114.8  58.4
 *   UNPROCESSED           0.0114  0.160  0.415  29.04   94.1  77.2
 *   VOICE_RECOGNITION     0.0040  0.026  0.231   9.58   94.5 100.0
 *
 * 但引擎实际采集（PCM_FLOAT, VOICE_RECOGNITION）拿到的是：
 *   rms=0.2571  pk=1.0585  平坦0.727  峰度2.84  静音3.9%
 * 即"响亮、近高斯、全天候无静音"的稳态噪声。
 *
 * 同一个 source，只是编码格式不同，输出从"安静"变成"响亮噪声"。
 * 所以真正要验证的是 **编码格式**，不是 source。
 * 这个类就是把 (source × encoding) 全矩阵测一遍，一次定死。
 */
object CaptureFormatProbe {

    private const val SR = 48_000
    private const val SEC = 3.0
    private const val BLOCK = 960

    data class Result(
        val source: Int,
        val sourceName: String,
        val encoding: Int,
        val encodingName: String,
        val ok: Boolean,
        val error: String,
        val rms: Double,
        val pk: Double,
        val flatness: Double,
        val kurtosis: Double,
        val pitchHz: Double,
        val pitchAc: Double,
        val silenceFrac: Double,
        val verdict: String,
        val wav: String,
    )

    fun runAll(outDir: java.io.File, seconds: Double = SEC): List<Result> {
        outDir.mkdirs()
        val sources = listOf(
            MediaRecorder.AudioSource.MIC to "MIC",
            MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED",
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
        )
        val encs = listOf(
            AudioFormat.ENCODING_PCM_16BIT to "PCM16",
            AudioFormat.ENCODING_PCM_FLOAT to "FLOAT",
        )
        val out = ArrayList<Result>()
        for ((src, sn) in sources) {
            for ((enc, en) in encs) {
                out.add(one(src, sn, enc, en, outDir, seconds))
            }
        }
        return out
    }

    private fun one(
        src: Int, sn: String, enc: Int, en: String,
        outDir: java.io.File, seconds: Double,
    ): Result {
        val n = (SR * seconds).toInt()
        var rec: AudioRecord? = null
        val fbuf = FloatArray(BLOCK)
        val sbuf = ShortArray(BLOCK)
        val fl = ArrayList<Float>(n)
        val sh = ArrayList<Short>(n)
        val err = runCatching {
            val minB = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, enc)
            check(minB > 0) { "getMinBufferSize=$minB（该编码不支持）" }
            rec = AudioRecord.Builder()
                .setAudioSource(src)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SR)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(enc)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minB * 2, BLOCK * 8 * 4))
                .build()
            val r = rec!!
            check(r.state == AudioRecord.STATE_INITIALIZED) { "未初始化" }
            r.startRecording()
            var got = 0
            var zeroRun = 0
            while (got < n) {
                if (enc == AudioFormat.ENCODING_PCM_FLOAT) {
                    val m = r.read(fbuf, 0, fbuf.size, AudioRecord.READ_BLOCKING)
                    if (m <= 0) break
                    for (i in 0 until m) fl.add(fbuf[i])
                    got += m
                    var z = true
                    for (i in 0 until m) if (abs(fbuf[i]) > 1e-9f) { z = false; break }
                    zeroRun = if (z) zeroRun + 1 else 0
                } else {
                    val m = r.read(sbuf, 0, sbuf.size)
                    if (m <= 0) break
                    for (i in 0 until m) sh.add(sbuf[i])
                    got += m
                    var z = true
                    for (i in 0 until m) if (sbuf[i].toInt() != 0) { z = false; break }
                    zeroRun = if (z) zeroRun + 1 else 0
                }
                if (zeroRun > 40) break
            }
        }.exceptionOrNull()
        runCatching { rec?.stop() }
        runCatching { rec?.release() }

        val tag = "${sn}_$en"
        if (err != null) {
            return Result(src, sn, enc, en, false, err.toString(), 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
                "创建/读取失败", "")
        }

        val x: DoubleArray = if (enc == AudioFormat.ENCODING_PCM_FLOAT) {
            DoubleArray(fl.size) { fl[it].toDouble() }
        } else {
            DoubleArray(sh.size) { sh[it] / 32768.0 }
        }
        if (x.isEmpty()) {
            return Result(src, sn, enc, en, false, "0 样本", 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
                "无数据", "")
        }

        // 统一写成 PCM16 wav 便于耳朵/AI 复核（float 超范围先 clip）
        val pcm = ShortArray(x.size) {
            val v = x[it].coerceIn(-1.0, 1.0)
            (v * 32767.0).toInt().toShort()
        }
        val wav = java.io.File(outDir, "fmt_${tag}.wav")
        runCatching { writeWav16(wav, pcm, SR) }

        var s2 = 0.0; var pk = 0.0
        for (v in x) { s2 += v * v; if (abs(v) > pk) pk = abs(v) }
        val rms = sqrt(s2 / x.size)

        val mean = x.average()
        var m2 = 0.0; var m4 = 0.0
        for (v in x) { val d = v - mean; val d2 = d * d; m2 += d2; m4 += d2 * d2 }
        m2 /= x.size; m4 /= x.size
        val kurt = if (m2 > 1e-12) m4 / (m2 * m2) else 0.0

        val flats = ArrayList<Double>()
        var i = 0
        while (i + 1024 <= x.size) {
            val seg = DoubleArray(1024) { x[i + it] * (0.5 - 0.5 * Math.cos(2 * Math.PI * it / 1023)) }
            flatness(seg)?.let { flats.add(it) }
            i += 256
        }
        val flatP50 = if (flats.isEmpty()) 0.0 else {
            val s = flats.sorted(); s[(s.size * 0.5).toInt()]
        }

        var sil = 0; var frames = 0
        i = 0
        while (i + BLOCK <= x.size) {
            var ss = 0.0
            for (k in 0 until BLOCK) ss += x[i + k] * x[i + k]
            if (sqrt(ss / BLOCK) < 0.01) sil++
            frames++
            i += BLOCK
        }
        val silenceFrac = if (frames > 0) sil.toDouble() / frames else 0.0

        // 基音：取能量最大窗
        var best = -1; var bestE = 0.0
        i = 0
        while (i + 8000 <= x.size) {
            var e = 0.0
            for (k in 0 until 8000) e += x[i + k] * x[i + k]
            if (e > bestE) { bestE = e; best = i }
            i += 4000
        }
        var pitchHz = 0.0; var pitchAc = 0.0
        if (best >= 0 && bestE > 1e-9) {
            val c = DoubleArray(8000) { x[best + it] - mean }
            var r0 = 0.0
            for (v in c) r0 += v * v
            if (r0 > 1e-9) {
                val lo = SR / 1000; val hi = SR / 60
                var bi = lo; var bv = -2.0
                for (lag in lo..hi) {
                    var s = 0.0
                    val lim = 8000 - lag
                    var k = 0
                    while (k < lim) { s += c[k] * c[k + lag]; k++ }
                    val r = s / r0
                    if (r > bv) { bv = r; bi = lag }
                }
                pitchAc = bv; pitchHz = SR.toDouble() / bi
            }
        }

        var pass = 0
        if (flatP50 in 0.01..0.60) pass++
        if (kurt > 5.0) pass++
        if (pitchAc > 0.35) pass++
        if (silenceFrac > 0.03) pass++
        val ok = pass >= 3
        val verdict = when {
            pass >= 3 -> "可用（$pass/4）"
            pass == 2 -> "可疑（$pass/4）"
            else -> "不可用（$pass/4）"
        }
        return Result(
            src, sn, enc, en, ok, "", rms, pk, flatP50, kurt, pitchHz, pitchAc, silenceFrac,
            verdict, wav.absolutePath,
        )
    }

    private fun flatness(seg: DoubleArray): Double? {
        val n = seg.size
        val re = DoubleArray(n); val im = DoubleArray(n)
        seg.copyInto(re)
        fft(re, im)
        var logSum = 0.0; var linSum = 0.0; var cnt = 0
        for (k in 1 until n / 2) {
            val p = re[k] * re[k] + im[k] * im[k] + 1e-20
            logSum += Math.log(p); linSum += p; cnt++
        }
        if (cnt == 0 || linSum <= 0) return null
        return Math.exp(logSum / cnt) / (linSum / cnt)
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * Math.PI / len
            val wr = Math.cos(ang); val wi = Math.sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val ur = re[i + k]; val ui = im[i + k]
                    val vr = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val vi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k] = ur + vr; im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr; im[i + k + len / 2] = ui - vi
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun writeWav16(f: java.io.File, pcm: ShortArray, sr: Int) {
        java.io.DataOutputStream(java.io.BufferedOutputStream(f.outputStream())).use { o ->
            val dataLen = pcm.size * 2
            o.writeBytes("RIFF"); o.writeIntLe(36 + dataLen); o.writeBytes("WAVE")
            o.writeBytes("fmt "); o.writeIntLe(16); o.writeShortLe(1); o.writeShortLe(1)
            o.writeIntLe(sr); o.writeIntLe(sr * 2); o.writeShortLe(2); o.writeShortLe(16)
            o.writeBytes("data"); o.writeIntLe(dataLen)
            for (v in pcm) o.writeShortLe(v.toInt())
        }
    }

    private fun java.io.DataOutputStream.writeIntLe(v: Int) {
        write(v and 0xFF); write((v ushr 8) and 0xFF)
        write((v ushr 16) and 0xFF); write((v ushr 24) and 0xFF)
    }

    private fun java.io.DataOutputStream.writeShortLe(v: Int) {
        write(v and 0xFF); write((v ushr 8) and 0xFF)
    }

    fun format(rs: List<Result>): String = buildString {
        append("采集源 × 编码格式 矩阵探测（同进程、同参数，只换 source 与 encoding）\n")
        append("判据: 平坦度<0.60 / 峰度>5 / 基音相关性>0.35 / 有静音帧>3%  → ≥3 项通过=可用\n")
        append("背景: v232 用 PCM16 测 6 个 source 都正常；引擎用 PCM_FLOAT 却拿到响亮噪声。\n")
        append("本表就是要分离「source」与「encoding」两个变量。\n\n")
        append(String.format("%-22s %-8s %6s %6s %6s %7s %7s %6s  %s%n",
            "source", "编码", "rms", "pk", "平坦度", "峰度", "基音Hz", "静音率", "结论"))
        for (r in rs) {
            append(String.format("%-22s %-8s %6.4f %6.3f %6.3f %7.2f %7.1f %5.1f%%  %s%n",
                r.sourceName, r.encodingName, r.rms, r.pk, r.flatness, r.kurtosis,
                r.pitchHz, r.silenceFrac * 100, r.verdict))
            if (r.error.isNotEmpty()) append("   ! ${r.error}\n")
        }
        val byEnc = rs.groupBy { it.encodingName }
        append("\n按编码格式汇总（关键结论）：\n")
        for ((en, list) in byEnc) {
            val good = list.filter { it.ok }
            append("  %-8s 可用 %d/%d".format(en, good.size, list.size))
            if (list.isNotEmpty()) {
                val avgRms = list.map { it.rms }.average()
                val avgSil = list.map { it.silenceFrac }.average() * 100
                append("  平均rms=%.4f 平均静音率=%.1f%%".format(avgRms, avgSil))
                if (avgRms > 0.15 || avgSil < 10) {
                    append("  ← 疑似\"响亮稳态噪声\"（正常说话 rms≈0.05、静音帧>40%）")
                }
            }
            append('\n')
        }
        val p16 = byEnc["PCM16"].orEmpty().filter { it.ok }
        val flt = byEnc["FLOAT"].orEmpty().filter { it.ok }
        append("\n判定: ")
        append(
            when {
                p16.isNotEmpty() && flt.isEmpty() ->
                    "PCM16 正常、FLOAT 全废 → 根因是 ENCODING_PCM_FLOAT 读取路径" +
                        "（HAL 未按 float 输出/量程错误），应改用 PCM16 采集。"
                p16.isNotEmpty() && flt.isNotEmpty() ->
                    "两种编码都能用 → 该机型两路都正常，FLOAT 的噪声另有原因（需看具体数值）。"
                p16.isEmpty() && flt.isNotEmpty() ->
                    "只有 FLOAT 能用 → 改用 FLOAT。"
                else -> "两种编码都不可用 → 问题在更下层（HAL/固件）。"
            }
        )
        append('\n')
    }
}
