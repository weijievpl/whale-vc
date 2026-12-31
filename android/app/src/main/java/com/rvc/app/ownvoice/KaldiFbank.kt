/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import com.rvc.app.nativeengine.NativeFft
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow

/**
 * T-220：CAM++ 要的频谱，和 torchaudio 的 Kaldi 写法同一套算式（前端版本 kaldi80-v1）：16 kHz，25 毫秒一帧、每 10 毫秒一帧，
 * 去直流、预加重 0.97、Povey 窗、512 点功率谱、20 Hz 到 8 kHz 分 80 个梅尔频带、取对数，最后每个频带减掉整窗的平均。
 * 录音两头不补，1.5 秒正好 148 帧。缓冲建好就不再分配；只许一条线程用。
 * T-226 起平时由 C++ 算（[KaldiFront]），这一份是对照，也是 C++ 用不了时的后备。
 */
internal class KaldiFbank {
    private val window = DoubleArray(FRAME) { (0.5 - 0.5 * cos(2.0 * PI * it / (FRAME - 1))).pow(0.85) }
    private val turns = NativeFft.twiddles(N)
    private val re = DoubleArray(N)
    private val im = DoubleArray(N)
    /** 第 k 个频点落在哪两个频带上：上坡的那一带是 [band]，下坡的是它前面一带；[rise] 是上坡的份量，下坡的是 1 − rise。 */
    private val band = IntArray(N / 2)
    private val rise = DoubleArray(N / 2)
    private val one = DoubleArray(BINS)
    private val other = DoubleArray(BINS)
    private val mean = DoubleArray(BINS)

    init {
        val low = mel(LOW_HZ)
        val step = (mel(RATE / 2.0) - low) / (BINS + 1)
        for (k in band.indices) {
            val place = (mel(k * RATE.toDouble() / N) - low) / step
            band[k] = if (place <= 0.0) OUTSIDE else place.toInt()
            rise[k] = place - place.toInt()
        }
    }

    /** [pcm] 正好 1.5 秒，从 [from] 开始；结果按「一帧 80 个数」排在 [out] 里。 */
    fun into(pcm: FloatArray, from: Int, out: FloatArray) {
        require(from >= 0 && pcm.size - from >= SAMPLES && out.size >= FRAMES * BINS)
        mean.fill(0.0)
        // 两帧实数拼成一次复数变换，省一半。148 是偶数，正好配对。
        for (frame in 0 until FRAMES step 2) {
            load(pcm, from + frame * HOP, re)
            load(pcm, from + (frame + 1) * HOP, im)
            NativeFft.fft(re, im, turns)
            project()
            store(one, out, frame)
            store(other, out, frame + 1)
        }
        for (b in 0 until BINS) mean[b] /= FRAMES
        for (f in 0 until FRAMES) for (b in 0 until BINS) out[f * BINS + b] = (out[f * BINS + b] - mean[b]).toFloat()
    }

    /** 忘掉上一次听的内容。 */
    fun wipe() {
        re.fill(0.0)
        im.fill(0.0)
        one.fill(0.0)
        other.fill(0.0)
        mean.fill(0.0)
    }

    private fun load(pcm: FloatArray, at: Int, into: DoubleArray) {
        var sum = 0.0
        for (i in 0 until FRAME) sum += pcm[at + i]
        val dc = sum / FRAME
        var before = pcm[at] - dc
        for (i in 0 until FRAME) {
            val now = pcm[at + i] - dc
            into[i] = (now - PRE * before) * window[i]
            before = now
        }
        into.fill(0.0, FRAME, N)
    }

    private fun project() {
        one.fill(0.0)
        other.fill(0.0)
        for (k in band.indices) {
            val b = band[k]
            if (b == OUTSIDE) continue
            val m = (N - k) and (N - 1)
            val ar = (re[k] + re[m]) / 2
            val ai = (im[k] - im[m]) / 2
            val br = (im[k] + im[m]) / 2
            val bi = (re[m] - re[k]) / 2
            val p = ar * ar + ai * ai
            val q = br * br + bi * bi
            if (b < BINS) {
                one[b] += p * rise[k]
                other[b] += q * rise[k]
            }
            if (b in 1..BINS) {
                one[b - 1] += p * (1.0 - rise[k])
                other[b - 1] += q * (1.0 - rise[k])
            }
        }
    }

    private fun store(energy: DoubleArray, out: FloatArray, frame: Int) {
        for (b in 0 until BINS) {
            val v = ln(maxOf(energy[b], EPS))
            out[frame * BINS + b] = v.toFloat()
            mean[b] += v
        }
    }

    companion object {
        const val RATE = 16_000
        const val SAMPLES = 24_000
        const val FRAMES = 148
        const val BINS = 80
        private const val FRAME = 400
        private const val HOP = 160
        private const val N = 512
        private const val PRE = 0.97
        private const val LOW_HZ = 20.0
        private const val EPS = 1.1920928955078125e-07
        private const val OUTSIDE = -1

        private fun mel(hz: Double) = 1127.0 * ln(1.0 + hz / 700.0)
    }
}
