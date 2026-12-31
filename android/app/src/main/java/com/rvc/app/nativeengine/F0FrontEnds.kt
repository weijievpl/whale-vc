package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 core/src/main/kotlin/micmask/core/Rmvpe.kt，123 行，
 *  与 core/src/main/kotlin/micmask/core/Fcpe.kt，141 行），
 * 改动清单：Rmvpe 的 nearestUp2 与 unusedAbs 不移植（M3 无调用方；留着即死代码）；
 * 其余 decode / f0ToPitch / padMel / FcpeMel / Fcpe 全文移植，只改包名与 Mel/Fft 引用；
 * T-218 把 FcpeMel 里建滤组的那段原样挪成 SlaneyBank，起始频率由外面给，AstraF0 也用它。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * RMVPE 后处理，逐行对齐 infer/lib/rmvpe.py 的 RMVPE.decode / to_local_average_cents，
 * 以及 infer/modules/vc/pipeline.py 里的 f0 -> (pitch, pitchf) 变换。
 */
internal object Rmvpe {

    private const val N_CLASS = 360
    private const val CENTS_BASE = 1997.3794084376191
    private const val PAD = 4

    private val cents = DoubleArray(N_CLASS) { 20.0 * it + CENTS_BASE }

    /**
     * @param hidden (T, 360) 模型输出的 salience
     * @return f0 (T,) 单位 Hz，未发声帧为 0
     */
    fun decode(hidden: Array<FloatArray>, thred: Double = 0.03): FloatArray =
        FloatArray(hidden.size) { decodeFrame(hidden[it], 0, thred) }

    /** ORT already supplies contiguous salience rows, including trailing padded frames. */
    fun decode(flat: FloatArray, frames: Int, stride: Int, thred: Double = 0.03): FloatArray {
        require(frames >= 0 && stride >= N_CLASS && frames.toLong() * stride <= flat.size)
        return FloatArray(frames) { decodeFrame(flat, it * stride, thred) }
    }

    private fun decodeFrame(row: FloatArray, offset: Int, thred: Double): Float {
        var best = 0
        var peak = row[offset]
        for (i in 1 until N_CLASS) {
            val v = row[offset + i]
            if (v > peak) { peak = v; best = i }
        }
        if (peak <= thred) return 0f
        var weighted = 0.0
        var weight = 0.0
        for (i in maxOf(0, best - PAD)..minOf(N_CLASS - 1, best + PAD)) {
            val v = row[offset + i].toDouble()
            weighted += v * cents[i]
            weight += v
        }
        if (weight == 0.0) return 0f
        val hz = 10.0 * 2.0.pow((weighted / weight) / 1200.0)
        return if (hz == 10.0) 0f else hz.toFloat()
    }

    /**
     * f0(Hz) -> pitch(整数 mel 级) / pitchf(float f0)。
     * 对齐 infer/modules/vc/pipeline.py：
     *   lo, hi = 1127*ln(1+50/700), 1127*ln(1+1100/700)
     *   m = 1127*ln(1+f0/700); m[m>0] = (m[m>0]-lo)*254/(hi-lo)+1
     *   m[m<=1] = 1; m[m>255] = 255; pitch = rint(m)   // rint 是四舍六入五取偶
     *
     * @param pitchShift 半音数（f0_up_key），在转换前作用
     */
    fun f0ToPitch(f0: FloatArray, pitchShift: Float = 0f): Pair<LongArray, FloatArray> {
        val pitch = LongArray(f0.size)
        val pitchf = FloatArray(f0.size)
        f0ToPitch(f0, pitchShift, pitch, pitchf)
        return pitch to pitchf
    }

    /** T-216：同上，写进借来的槽里。 */
    fun f0ToPitch(f0: FloatArray, pitchShift: Float, pitch: LongArray, pitchf: FloatArray) {
        // 逐位对齐 numpy 的 float32 计算（RVC / voice-changer 的 f0 是 float32 数组）：
        // f*2^(k/12)、1+f/700、log、1127*… 都是 float32；减 lo 那步 numpy 升到 float64 再存回 float32。
        // jfk 1000 万帧随机测试与 numpy 2.5 结果不一致 1 帧（原 double 版约 7.5e-6）
        val n = f0.size
        require(pitch.size == n && pitchf.size == n) { "音高槽的长度不对" }
        val lo = 1127.0 * ln(1.0 + 50.0 / 700.0)
        val hi = 1127.0 * ln(1.0 + 1100.0 / 700.0)
        val scale = 2.0.pow(pitchShift / 12.0).toFloat()

        for (i in 0 until n) {
            val f = f0[i] * scale
            pitchf[i] = f
            val a = 1f + f / 700f
            var m = 1127f * ln(a.toDouble()).toFloat()
            if (m > 0f) m = ((m.toDouble() - lo) * 254.0 / (hi - lo) + 1.0).toFloat()
            if (m <= 1f) m = 1f
            if (m > 255f) m = 255f
            pitch[i] = Math.rint(m.toDouble()).toLong()
        }
    }

    /**
     * RMVPE 输入：帧数补到 32 的倍数，镜像填充（对齐 voice-changer / Applio 的 F.pad(mode="reflect")）。
     * 原来补 0：log-mel 里 0 相当于很响的平坦谱，实时窗口尾部（正好是要用的帧）有声/无声误判约 20%，镜像后约 10%（jfk 实测）。
     * 返回按 [mel][帧] 展平的数组和补齐后的帧数。
     */
    fun padMel(mel: Array<FloatArray>): Pair<FloatArray, Int> {
        val nMels = mel.size
        val frames = mel[0].size
        val total = 32 * ((frames - 1) / 32 + 1)
        val flat = FloatArray(nMels * total)
        for (m in 0 until nMels) {
            val row = mel[m]; val o = m * total
            System.arraycopy(row, 0, flat, o, frames)
            for (j in frames until total) {
                var k = 2 * (frames - 1) - j
                if (k < 0) k = 0                           // 帧数太少（< 补的数）时退化为边缘复制
                flat[o + j] = row[k]
            }
        }
        return flat to total
    }
}

/**
 * FCPE（torchfcpe 0.0.4 自带 fcpe_c_v001，MIT，© 2023 CN_ChiTu）的 log-mel 前端。
 * 与现有 [NativeMel]（RMVPE 用）不同的地方（逐项对齐 torchfcpe.mel_extractor.MelModule，keyshift=0）：
 *  - Slaney 梅尔刻度（librosa 默认 htk=False）+ slaney 面积归一化，fmin=0、fmax=8000
 *  - 不居中：左右各反射填充 432 = (1024-160)/2；只有右填充 ≥ 信号长度时改补零
 *  - 幅度 sqrt(re²+im²+1e-9)，log(clamp(1e-5))
 *  - 帧数 1+(N+864-1024)/160，再按 N/160+1 截断或补最后一帧（与 RMVPE 同为 100 帧/秒，1.02 s 窗口 103 帧）
 *  - 输出按 [T][128] 时间在前展平，不补到 32 的倍数
 */
internal object FcpeMel {
    const val SR = 16000
    const val N_FFT = 1024
    const val HOP = 160
    const val N_MELS = 128
    private const val BINS = N_FFT / 2 + 1
    private const val CLAMP = 1e-5

    fun frames(n: Int) = n / HOP + 1

    private val hann: DoubleArray by lazy { DoubleArray(N_FFT) { 0.5 - 0.5 * cos(2.0 * PI * it / N_FFT) } }

    private val fb: SlaneyBank by lazy { SlaneyBank(0.0) }

    /** torch F.pad(mode="reflect")：边界样本不重复 */
    private fun reflect(i: Int, n: Int): Int {
        var k = i
        while (k < 0 || k >= n) { if (k < 0) k = -k; if (k >= n) k = 2 * (n - 1) - k }
        return k
    }

    /** 16 kHz 单声道 → log-mel，按 [T][128] 展平（T = [frames]） */
    fun logMel(x: FloatArray): FloatArray {
        val n = x.size
        require(n > 1) { "音频太短" }
        val pl = (N_FFT - HOP) / 2
        val pr = max((N_FFT - HOP + 1) / 2, N_FFT - n - pl)
        val refl = pr < n
        val len = n + pl + pr
        val nf = 1 + (len - N_FFT) / HOP
        val t = frames(n)
        val out = FloatArray(t * N_MELS)
        val re = DoubleArray(N_FFT); val im = DoubleArray(N_FFT)
        val f = fb
        for (fr in 0 until min(nf, t)) {
            val base = fr * HOP - pl
            for (i in 0 until N_FFT) {
                val j = base + i
                val s = if (j in 0 until n) x[j].toDouble() else if (refl) x[reflect(j, n)].toDouble() else 0.0
                re[i] = s * hann[i]; im[i] = 0.0
            }
            NativeFft.fft(re, im)
            val o = fr * N_MELS
            for (m in 0 until N_MELS) {
                val row = f.weights[m]
                if (row.isEmpty()) { out[o + m] = ln(CLAMP).toFloat(); continue }
                val s0 = f.start[m]
                var acc = 0.0
                for (k in row.indices) { val b = s0 + k; acc += row[k] * sqrt(re[b] * re[b] + im[b] * im[b] + 1e-9) }
                out[o + m] = ln(max(acc, CLAMP)).toFloat()
            }
        }
        // 帧数不足：补最后一帧
        for (fr in nf until t) System.arraycopy(out, (nf - 1) * N_MELS, out, fr * N_MELS, N_MELS)
        return out
    }
}

/** Slaney 刻度、按面积归一化的 128 条三角滤波器（librosa 默认的那种），从 [lowHz] 到 8000 Hz；每条只存不为零的一段。 */
internal class SlaneyBank(lowHz: Double) {
    val start = IntArray(BANDS)
    val weights = Array(BANDS) { DoubleArray(0) }

    init {
        val fftFreqs = DoubleArray(BINS) { it * HIGH_HZ / (BINS - 1) }
        val nb = BANDS + 2
        val lo = hzToMel(lowHz); val hi = hzToMel(HIGH_HZ)
        val melF = DoubleArray(nb) { melToHz(lo + (hi - lo) * it / (nb - 1)) }
        val fdiff = DoubleArray(nb - 1) { melF[it + 1] - melF[it] }
        for (m in 0 until BANDS) {
            var first = -1; var last = -1
            val v = DoubleArray(BINS) { k ->
                val l = -(melF[m] - fftFreqs[k]) / fdiff[m]
                val u = (melF[m + 2] - fftFreqs[k]) / fdiff[m + 1]
                max(0.0, min(l, u))
            }
            for (k in 0 until BINS) if (v[k] > 0.0) { if (first < 0) first = k; last = k }
            if (first < 0) continue
            val en = 2.0 / (melF[m + 2] - melF[m])
            start[m] = first
            weights[m] = DoubleArray(last - first + 1) { v[first + it] * en }
        }
    }

    // librosa.hz_to_mel / mel_to_hz（htk=False，Slaney）
    private fun hzToMel(f: Double) = if (f >= MIN_LOG_HZ) MIN_LOG_MEL + ln(f / MIN_LOG_HZ) / LOGSTEP else f / F_SP
    private fun melToHz(m: Double) = if (m >= MIN_LOG_MEL) MIN_LOG_HZ * kotlin.math.exp(LOGSTEP * (m - MIN_LOG_MEL)) else F_SP * m

    private companion object {
        const val BANDS = 128
        const val BINS = 513
        const val HIGH_HZ = 8000.0
        const val F_SP = 200.0 / 3
        const val MIN_LOG_HZ = 1000.0
        const val MIN_LOG_MEL = MIN_LOG_HZ / F_SP
        val LOGSTEP = ln(6.4) / 27.0
    }
}

/** FCPE salience [T][360] → f0（Hz，0 = 清音）；local_argmax 解码，与 RVC 实时 / torchfcpe infer(decoder_mode="local_argmax", threshold=0.006) 一致 */
internal object Fcpe {
    const val N_CLASS = 360
    /** RVC WebUI / Applio 实时的取值。阈值很宽松，气声也可能判浊；真机试听后再决定要不要调高 */
    const val THRESH = 0.006f

    /** cent 表：linspace(1200·log2(32.70/10), 1200·log2(1975.5/10), 360)；AstraF0 的格子也是这么排的。 */
    val cents: DoubleArray by lazy {
        val a = 1200.0 * ln(32.70 / 10) / ln(2.0); val b = 1200.0 * ln(1975.5 / 10) / ln(2.0)
        DoubleArray(N_CLASS) { a + (b - a) * it / (N_CLASS - 1) }
    }

    /** [sal] 按 [T][360] 展平；argmax ±4 格（越界钳到 0 / 359，不补零）加权平均音分；max ≤ [thr] 判清音 */
    fun decode(sal: FloatArray, t: Int, thr: Float = THRESH): FloatArray {
        val c = cents
        val f0 = FloatArray(t)
        for (f in 0 until t) {
            val o = f * N_CLASS
            var best = 0; var bv = sal[o]
            for (i in 1 until N_CLASS) if (sal[o + i] > bv) { bv = sal[o + i]; best = i }
            if (bv <= thr) { f0[f] = 0f; continue }
            var ps = 0.0; var ws = 0.0
            for (d in -4..4) {
                val i = (best + d).coerceIn(0, N_CLASS - 1)
                val s = sal[o + i].toDouble()
                ps += s * c[i]; ws += s
            }
            if (ws == 0.0 || ps.isNaN()) { f0[f] = 0f; continue }
            f0[f] = (10.0 * 2.0.pow(ps / ws / 1200.0)).toFloat()
        }
        return f0
    }
}
