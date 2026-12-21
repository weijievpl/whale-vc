/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 【声学 C3】输出侧 48kHz 共振峰偏移（纯 JVM，可单测；只由合成线程调用，稳态零分配）。
 *
 * 大跨度变声时只拉音高，「声道尺寸」不变：童声变老头发闷、低音男变少女像捏着嗓子。这里对合成输出做
 * 倒谱包络弯折：1024 点 STFT（hop 256，√Hann 分析 + 合成），每帧取对数幅度谱的倒谱、只留前 [LIFTER] 个系数
 * 得到平滑包络 E，按 α = 2^(半音/12) 把包络搬到 E(k/α)，乘回原谱（相位与谐波结构不变，所以音高不变），
 * 再按帧能量归一化保持响度。
 *
 * 零附加延迟：每块用「上一块输入的最后 N 个采样 + 本块 + 生成器自带的 50ms 前视（取前 N 个）」补齐所有覆盖
 * 本块输出的完整帧；帧网格按累计采样数对齐到全局 hop，所以分块处理与整段处理逐样本一致。
 * 默认关闭（开发者 A/B 开关）；偏移量自动取移调的 30%、夹在 ±3 半音，移调不到 2 半音时不偏移。
 */
class FormantShifter(maxBlock: Int) {
    companion object {
        const val N = 1024
        const val HOP = 256
        const val HISTORY = N
        /** 倒谱保留系数：60 个（1.25ms），对 400Hz 以下的基频不会把谐波当成包络。 */
        const val LIFTER = 60
        const val MAX_SHIFT_ST = 3f
        const val MIN_PITCH_ST = 2f
        const val RATIO = 0.3f
        private const val HALF = N / 2
        /** T-107 A3：10 ms 帧、5 帧前瞻；升入每帧 0.4（25 ms）、降出每帧 0.5（20 ms，提前 2 帧开始）。 */
        const val FRAME = 480
        const val LOOKAHEAD_FRAMES = 5
        const val RISE_STEP = 0.4f
        const val FALL_STEP = 0.5f
        const val FALL_FRAMES = 2
        const val PLOSIVE = -1f

        /** 自动偏移量：移调 × 0.3，夹在 ±3 半音，按 0.25 半音取整；移调不足 2 半音时为 0。 */
        fun autoShiftSt(pitchShiftSt: Float): Float {
            if (!pitchShiftSt.isFinite() || abs(pitchShiftSt) < MIN_PITCH_ST) return 0f
            val raw = (pitchShiftSt * RATIO).coerceIn(-MAX_SHIFT_ST, MAX_SHIFT_ST)
            return Math.round(raw * 4f) / 4f
        }
    }

    private val capacity = maxBlock.coerceAtLeast(1)
    private val window = FloatArray(N) { sqrt(0.5 - 0.5 * cos(2.0 * PI * it / N)).toFloat() }
    private val cosT = FloatArray(HALF) { cos(2.0 * PI * it / N).toFloat() }
    private val sinT = FloatArray(HALF) { (-sin(2.0 * PI * it / N)).toFloat() }
    private val bitrev = IntArray(N).also { t ->
        var j = 0
        for (i in 1 until N) {
            var bit = N shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            t[i] = j
        }
    }
    private val x = FloatArray(HISTORY + capacity + N)
    private val acc = FloatArray(HISTORY + capacity + N)
    private val history = FloatArray(HISTORY)
    private var processed = 0L
    private val re = FloatArray(N)
    private val im = FloatArray(N)
    private val cre = FloatArray(N)
    private val cim = FloatArray(N)
    private val gain = FloatArray(HALF + 1)

    /** 静音 / 重置：丢掉历史（下一块按零历史处理），湿度从零开始。 */
    fun reset() {
        java.util.Arrays.fill(history, 0f)
        lastWet = 0f
    }

    // ---- T-107 A3（规格 2C · C3）：按清浊渐变的干湿混合，合成线程单写者、零分配 ----

    private val dry = FloatArray(capacity)
    private val wetFrames = FloatArray(capacity / FRAME + LOOKAHEAD_FRAMES + 2)

    /** 上一块末尾的湿度（跨块连续）。 */
    var lastWet = 0f
        private set

    /**
     * 先在独立路径算湿声，再 `dry + w·(wet − dry)`：浊音约 25 ms 升入，借前瞻在清辅音前约 20 ms 降到零，
     * 爆破提前一帧归零，稳定清音逐点等于干声；整块全干时只 [remember]（历史照常推进）。
     *
     * @param targets 每帧目标（1 浊音 / 0 清音 / −1 爆破）：前 [frames] 帧对应本块，之后是前瞻帧（不改变状态）
     * @param solaShift SOLA 对齐位移（采样）：输出样本 s 对应生成器的 s + shift，掩码按它取；负位移读上一块末湿度
     * @return 是否真的做了偏移
     */
    fun processBlend(
        buffer: FloatArray,
        n: Int,
        lookahead: FloatArray?,
        shiftSt: Float,
        targets: FloatArray,
        frames: Int,
        solaShift: Int,
    ): Boolean {
        val total = minOf(targets.size, wetFrames.size)
        val own = frames.coerceIn(0, total)
        val start = lastWet
        var w = start
        var endW = start
        var any = start > 0f
        for (f in 0 until total) {
            val t = targets[f]
            val plosiveNext = f + 1 < total && targets[f + 1] == PLOSIVE
            var unvoicedSoon = false
            for (k in 1..FALL_FRAMES) if (f + k < total && targets[f + k] <= 0f) unvoicedSoon = true
            w = when {
                t == PLOSIVE || plosiveNext -> 0f
                t <= 0f || unvoicedSoon -> (w - FALL_STEP).coerceAtLeast(0f)
                else -> (w + RISE_STEP).coerceAtMost(1f)
            }
            wetFrames[f] = w
            if (w > 0f) any = true
            if (f == own - 1) endW = w
        }
        if (own == 0) endW = start
        if (!any || n <= 0 || n > capacity || n > buffer.size) {
            remember(buffer, n)
            lastWet = endW
            return false
        }
        System.arraycopy(buffer, 0, dry, 0, n)
        val shifted = process(buffer, n, lookahead, shiftSt)
        lastWet = endW
        if (!shifted) return false
        for (s in 0 until n) {
            val pos = (s + solaShift).toFloat() / FRAME
            val wt = when {
                pos < 0f || total == 0 -> start
                else -> {
                    val k = pos.toInt()
                    if (k >= total) wetFrames[total - 1]
                    else {
                        val from = if (k == 0) start else wetFrames[k - 1]
                        from + (wetFrames[k] - from) * (pos - k)
                    }
                }
            }
            buffer[s] = when {
                wt <= 0f -> dry[s]
                wt >= 1f -> buffer[s]
                else -> dry[s] + wt * (buffer[s] - dry[s])
            }
        }
        return true
    }

    /** 不偏移的块也要记住输入尾巴，偏移量再变成非零时历史是对的。 */
    fun remember(buffer: FloatArray, n: Int) {
        val count = n.coerceIn(0, buffer.size)
        if (count >= HISTORY) {
            System.arraycopy(buffer, count - HISTORY, history, 0, HISTORY)
        } else if (count > 0) {
            System.arraycopy(history, count, history, 0, HISTORY - count)
            System.arraycopy(buffer, 0, history, HISTORY - count, count)
        }
        processed += count
    }

    /** 原地处理 buffer 的前 n 个采样；lookahead 为生成器前视（可为 null）。返回是否真的做了偏移。 */
    fun process(buffer: FloatArray, n: Int, lookahead: FloatArray?, shiftSt: Float): Boolean {
        if (n <= 0 || n > capacity || n > buffer.size || !shiftSt.isFinite() || shiftSt == 0f) {
            remember(buffer, n)
            return false
        }
        System.arraycopy(history, 0, x, 0, HISTORY)
        System.arraycopy(buffer, 0, x, HISTORY, n)
        val la = if (lookahead == null) 0 else minOf(lookahead.size, N)
        if (lookahead != null && la > 0) System.arraycopy(lookahead, 0, x, HISTORY + n, la)
        java.util.Arrays.fill(x, HISTORY + n + la, HISTORY + n + N, 0f)
        java.util.Arrays.fill(acc, 0, HISTORY + n + N, 0f)
        val alpha = 2f.pow(shiftSt.coerceIn(-MAX_SHIFT_ST * 2f, MAX_SHIFT_ST * 2f) / 12f)
        // 全局 hop 网格：x[0] 对应的绝对时间是 processed − HISTORY（HISTORY 是 HOP 的整数倍）。
        var p = ((HOP - (processed % HOP).toInt()) % HOP)
        while (p <= HISTORY + n - 1) {
            frame(p, alpha)
            p += HOP
        }
        // 先记住本块输入（x 里还是原始输入），再写出结果。
        System.arraycopy(x, n, history, 0, HISTORY)
        processed += n
        for (i in 0 until n) buffer[i] = acc[HISTORY + i] * 0.5f
        return true
    }

    private fun frame(p: Int, alpha: Float) {
        for (i in 0 until N) {
            re[i] = x[p + i] * window[i]
            im[i] = 0f
        }
        fft(re, im)
        var energyIn = 0.0
        for (k in 0..HALF) {
            val m2 = re[k] * re[k] + im[k] * im[k]
            energyIn += if (k == 0 || k == HALF) m2.toDouble() else 2.0 * m2
            cre[k] = ln(sqrt(m2) + 1e-9f)
        }
        for (k in 1 until HALF) cre[N - k] = cre[k]
        java.util.Arrays.fill(cim, 0f)
        fft(cre, cim)
        for (q in 0 until N) {
            cre[q] = if (q < LIFTER || q > N - LIFTER) cre[q] / N else 0f
            cim[q] = 0f
        }
        fft(cre, cim)
        var energyOut = 0.0
        for (k in 0..HALF) {
            val src = k / alpha
            val i0 = src.toInt()
            val warped = if (i0 >= HALF) cre[HALF] else {
                val t = src - i0
                cre[i0] * (1f - t) + cre[i0 + 1] * t
            }
            val g = exp(warped - cre[k]).coerceIn(0.05f, 20f)
            gain[k] = g
            val m2 = (re[k] * re[k] + im[k] * im[k]) * g * g
            energyOut += if (k == 0 || k == HALF) m2.toDouble() else 2.0 * m2
        }
        val norm = if (energyOut > 1e-20) sqrt(energyIn / energyOut).toFloat() else 1f
        for (k in 0..HALF) {
            val g = gain[k] * norm
            re[k] *= g
            im[k] *= g
        }
        for (k in 1 until HALF) {
            re[N - k] = re[k]
            im[N - k] = -im[k]
        }
        // 逆变换：conj → 正变换 → 实部 / N。
        for (i in 0 until N) im[i] = -im[i]
        fft(re, im)
        val scale = 1f / N
        for (i in 0 until N) acc[p + i] += re[i] * scale * window[i]
    }

    /** 原地 radix-2 FFT（正变换，旋转因子 e^{−2πik/N}）。 */
    private fun fft(r: FloatArray, i: FloatArray) {
        for (a in 0 until N) {
            val b = bitrev[a]
            if (a < b) {
                val tr = r[a]; r[a] = r[b]; r[b] = tr
                val ti = i[a]; i[a] = i[b]; i[b] = ti
            }
        }
        var len = 2
        while (len <= N) {
            val half = len shr 1
            val step = N / len
            var s = 0
            while (s < N) {
                for (j in 0 until half) {
                    val wr = cosT[j * step]
                    val wi = sinT[j * step]
                    val a = s + j
                    val b = a + half
                    val vr = r[b] * wr - i[b] * wi
                    val vi = r[b] * wi + i[b] * wr
                    r[b] = r[a] - vr; i[b] = i[a] - vi
                    r[a] += vr; i[a] += vi
                }
                s += len
            }
            len = len shl 1
        }
    }
}
