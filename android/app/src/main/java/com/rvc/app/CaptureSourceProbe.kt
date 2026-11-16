package com.rvc.app

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 【v232】采集源 A/B 探测：直接回答"哪个 AudioSource 能录到人声"。
 *
 * 【为什么必须做这个】
 * 真机证据（2026-11-16 21:11，同一台机器、同一分钟、同一支麦克风）：
 *   com.android.soundrecorder  src:MIC               → 真实人声
 *   com.rvc.app                src:VOICE_RECOGNITION → 稳态噪声
 * 两者的谱平坦度 / 峰度 / 基音 / 音节包络全部不同（见 RvcCore.captureAudioSource 注释）。
 *
 * 但"那是录音机"不等于"我们的 App 用 MIC 就一定正常"：
 * 可能有别的差异（缓冲、特效链、采样率转换）。所以这里在同一进程内，
 * 用同一个 App、同一套参数，只切换 AudioSource，逐个实测并给出人声判据。
 *
 * 判据（来自对系统录音机真实人声的实测标定）：
 *   · 谱平坦度 p50 < 0.60      （真语音 0.448；噪声 0.727）
 *   · 峰度 > 5.0               （真语音 23.28；噪声 2.84；高斯=3）
 *   · 自相关基音强度 > 0.35    （真语音 0.509@228Hz；噪声 0.231）
 *   · 有静音帧（rms<0.01 占比 > 3%）——说话一定有词间停顿
 * 四项里 ≥3 项通过 → 判定该源可用。
 */
object CaptureSourceProbe {

    private const val SR = 48_000
    private const val SEC = 3.0
    private const val BLOCK = 960          // 20ms

    data class Result(
        val source: Int,
        val name: String,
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

    /** 逐个 source 录制并分析。会阻塞，调用方放到 IO 线程。 */
    fun runAll(outDir: java.io.File, seconds: Double = SEC): List<Result> {
        outDir.mkdirs()
        val list = listOf(
            MediaRecorder.AudioSource.MIC to "MIC",
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
            MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED",
            MediaRecorder.AudioSource.CAMCORDER to "CAMCORDER",
            MediaRecorder.AudioSource.VOICE_COMMUNICATION to "VOICE_COMMUNICATION",
            MediaRecorder.AudioSource.DEFAULT to "DEFAULT",
        )
        return list.map { (src, nm) -> one(src, nm, outDir, seconds) }
    }

    private fun one(src: Int, nm: String, outDir: java.io.File, seconds: Double): Result {
        val n = (SR * seconds).toInt()
        val buf = ShortArray(BLOCK)
        val acc = ArrayList<Short>(n)
        var rec: AudioRecord? = null
        val err = runCatching {
            val minB = AudioRecord.getMinBufferSize(
                SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(BLOCK * 8)
            rec = AudioRecord.Builder()
                .setAudioSource(src)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SR)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(minB * 2)
                .build()
            val r = rec!!
            check(r.state == AudioRecord.STATE_INITIALIZED) { "未初始化" }
            r.startRecording()
            var got = 0
            var zeroRun = 0
            while (got < n) {
                val m = r.read(buf, 0, buf.size)
                if (m <= 0) break
                for (i in 0 until m) acc.add(buf[i])
                got += m
                // 连续 40 块（0.8s）全零就提前放弃，避免卡死
                var allZero = true
                for (i in 0 until m) if (buf[i].toInt() != 0) { allZero = false; break }
                zeroRun = if (allZero) zeroRun + 1 else 0
                if (zeroRun > 40) break
            }
        }.exceptionOrNull()
        runCatching { rec?.stop() }
        runCatching { rec?.release() }

        if (err != null) {
            return Result(src, nm, false, err.toString(), 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, "创建/读取失败", "")
        }

        // PCM16 → float
        val x = DoubleArray(acc.size) { acc[it] / 32768.0 }
        if (x.isEmpty()) {
            return Result(src, nm, false, "读到 0 样本", 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, "无数据", "")
        }

        val wav = java.io.File(outDir, "probe_${nm}.wav")
        runCatching { writeWav16(wav, acc.toShortArray(), SR) }

        // ---- 统计量 ----
        var s2 = 0.0; var pk = 0.0
        for (v in x) { s2 += v * v; if (abs(v) > pk) pk = abs(v) }
        val rms = sqrt(s2 / x.size)

        val mean = x.average()
        var m2 = 0.0; var m4 = 0.0
        for (v in x) { val d = v - mean; val d2 = d * d; m2 += d2; m4 += d2 * d2 }
        m2 /= x.size; m4 /= x.size
        val kurt = if (m2 > 1e-12) m4 / (m2 * m2) else 0.0

        // 谱平坦度（1024 点 / hop 256）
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

        // 静音帧占比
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

        // 自相关基音（取能量最大的 8000 样本窗）
        var best = -1; var bestE = 0.0
        i = 0
        while (i + 8000 <= x.size) {
            var e = 0.0
            for (k in 0 until 8000) e += x[i + k] * x[i + k]
            if (e > bestE) { bestE = e; best = i }
            i += 4000
        }
        var pitchHz = 0.0; var pitchAc = 0.0
        if (best >= 0) {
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

        // ---- 判据 ----
        var pass = 0
        if (flatP50 in 0.01..0.60) pass++
        if (kurt > 5.0) pass++
        if (pitchAc > 0.35) pass++
        if (silenceFrac > 0.03) pass++
        val ok = pass >= 3
        val verdict = when {
            pass >= 3 -> "可用（$pass/4 通过）"
            pass == 2 -> "可疑（$pass/4）"
            else -> "不可用（$pass/4）"
        }
        return Result(
            src, nm, ok, "", rms, pk, flatP50, kurt, pitchHz, pitchAc, silenceFrac, verdict,
            wav.absolutePath,
        )
    }

    /** 功率谱几何均值/算术均值；DCT 近似 DFT 幅值足够做平坦度。 */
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

    /** 原地基 2 FFT（长度必须是 2 的幂）。 */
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

    /** 结果表（给人看 + 写进诊断 zip）。 */
    fun format(rs: List<Result>): String = buildString {
        append("采集源 A/B 探测（同一进程、同一参数，只换 AudioSource）\n")
        append("判据: 谱平坦度<0.60(语音0.448 噪声0.727) / 峰度>5(语音23 噪声2.8) ")
        append("/ 基音相关性>0.35(语音0.51) / 有静音帧>3%(说话必有词间停顿)\n")
        append("≥3 项通过 = 可用\n\n")
        append(String.format("%-20s %-6s %6s %6s %6s %7s %7s %6s  %s%n",
            "source", "判定", "rms", "pk", "平坦度", "峰度", "基音Hz", "静音率", "结论"))
        for (r in rs) {
            append(String.format("%-20s %-6s %6.4f %6.3f %6.3f %7.2f %7.1f %5.1f%%  %s%n",
                r.name, if (r.ok) "OK" else "NG", r.rms, r.pk, r.flatness, r.kurtosis,
                r.pitchHz, r.silenceFrac * 100, r.verdict))
            if (r.error.isNotEmpty()) append("   ! ${r.error}\n")
        }
        val win = rs.filter { it.ok }
        append("\n结论: ")
        if (win.isEmpty()) {
            append("所有 source 都不可用 —— 问题不在 AudioSource，继续查特效链/固件。")
        } else {
            append("可用 source = ")
            append(win.joinToString { it.name })
            append("。应把引擎采集源设为 ")
            append(win.first().name)
            append("（当前默认 MIC）。")
        }
        append('\n')
    }
}
