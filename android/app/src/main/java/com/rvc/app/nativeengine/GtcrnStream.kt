/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** 一帧频谱（257 个频点，实部虚部交错）进，同样大小的一帧出；跨帧的状态由实现方自己带着走。 */
internal interface GtcrnFrameModel {
    fun enhance(noisy: FloatArray, enhanced: FloatArray)
    fun reset()
}

/**
 * 16 kHz 降噪网络外面的 48 kHz 流式外壳（纯 JVM；采集线程独占，处理时不分配内存，块长任意）。
 *
 * 输出 = 高频增益 × 推迟后的原声 + 升采样（网络输出 − 高频增益 × 同一时刻的低频原声）
 *
 * - 网络什么都没改时，括号里是 0，输出就是推迟后的原声；
 * - 网络去掉的噪声会从原声里原样减掉，不会从旁路漏回来。旧写法拿没对齐的低通去减原声，剩下的不是高频，
 *   而是梳状滤波后的整段原声：就算网络把噪声全去掉，1.5–5 kHz 的底噪仍会漏回来，还放大 2–5.6 dB；
 * - 8 kHz 以上网络看不见，就跟着它对 4–7.5 kHz 的判断一起收放，嘶嘶声不再原样放行。
 */
internal class GtcrnStream(private val model: GtcrnFrameModel) {
    /** 最近的 48 kHz 原声：降采样滤波要回看，推迟到和网络输出同一时刻也靠它。 */
    private val voice = FloatArray(VOICE_SIZE)
    /** 最近的 16 kHz 低频原声，推迟 [MODEL_DELAY] 之后与网络输出相减。 */
    private val low = FloatArray(LOW_SIZE)
    private val frame = FloatArray(GtcrnFft.SIZE)
    private val real = FloatArray(GtcrnFft.SIZE)
    private val imag = FloatArray(GtcrnFft.SIZE)
    private val noisy = FloatArray(BINS * 2)
    private val enhanced = FloatArray(BINS * 2)
    private val overlap = FloatArray(GtcrnFft.SIZE)
    /** 网络刚算好的一跳；下一帧算出来之前正好用完。 */
    private val ready = FloatArray(GtcrnFft.HOP)
    /** 网络改掉的部分（16 kHz）和当时的高频增益，给升采样滤波回看。 */
    private val change = FloatArray(CHANGE_SIZE)
    private val gains = FloatArray(CHANGE_SIZE)

    // 两个序号只用低位取模，溢出绕回也不影响。
    private var at = 0
    private var lowAt = 0
    private var phase = 0
    private var frameFill = 0
    private var readyAt = 0
    private var gainFrom = 1f
    private var gainTo = 1f

    init { clear() }

    /** 处理 [count] 个 48 kHz 样本，进多少出多少；输出比输入晚 [LATENCY_SAMPLES]。网络出错时抛异常，由上层退回原声。 */
    fun process(input: FloatArray, output: FloatArray, count: Int) {
        require(count in 0..input.size && count <= output.size)
        for (i in 0 until count) {
            voice[at and VOICE_MASK] = input[i]
            if (phase == 2) stepLow()
            // 每来 3 个 48 kHz 样本才有 1 个新的 16 kHz 样本：三个相位各用滤波器三分之一的抽头。
            val branch = if (phase == 2) 0 else phase + 1
            var filtered = 0f
            var tap = branch
            var back = lowAt - 1
            while (tap < KERNEL.size) {
                filtered += KERNEL[tap] * change[back and CHANGE_MASK]
                tap += 3
                back--
            }
            // 增益取滤波器中心那一刻的值，和减掉的低频用的是同一条曲线。
            val older = gains[(lowAt - 1 - KERNEL_HALF / 3) and CHANGE_MASK]
            val newer = gains[(lowAt - KERNEL_HALF / 3) and CHANGE_MASK]
            val gain = older + (newer - older) * branch / 3f
            output[i] = gain * voice[(at - LATENCY_SAMPLES) and VOICE_MASK] + 3f * filtered
            at++
            phase = branch
        }
    }

    /** 忘掉之前的声音，下一块从头开始。 */
    fun reset() {
        clear()
        model.reset()
    }

    private fun stepLow() {
        var filtered = 0f
        for (tap in KERNEL.indices) filtered += KERNEL[tap] * voice[(at - tap) and VOICE_MASK]
        low[lowAt and LOW_MASK] = filtered
        frame[frameFill++] = filtered
        if (frameFill == GtcrnFft.SIZE) {
            inferFrame()
            System.arraycopy(frame, GtcrnFft.HOP, frame, 0, GtcrnFft.SIZE - GtcrnFft.HOP)
            frameFill = GtcrnFft.SIZE - GtcrnFft.HOP
            readyAt = 0
        }
        val gain = gainFrom + (gainTo - gainFrom) * (readyAt + 1) / GtcrnFft.HOP
        change[lowAt and CHANGE_MASK] = ready[readyAt] - gain * low[(lowAt - MODEL_DELAY) and LOW_MASK]
        gains[lowAt and CHANGE_MASK] = gain
        readyAt++
        lowAt++
    }

    private fun inferFrame() {
        val window = GtcrnFft.sqrtHann
        for (i in 0 until GtcrnFft.SIZE) {
            real[i] = frame[i] * window[i]
            imag[i] = 0f
        }
        GtcrnFft.transform(real, imag)
        for (bin in 0 until BINS) {
            noisy[2 * bin] = real[bin]
            noisy[2 * bin + 1] = imag[bin]
        }
        model.enhance(noisy, enhanced)
        var total = 0f
        var before = 0f
        var after = 0f
        for (bin in 0 until BINS) {
            val re = enhanced[2 * bin]
            val im = enhanced[2 * bin + 1]
            val power = re * re + im * im
            total += power
            if (bin in JUDGE_FROM..JUDGE_TO) {
                before += noisy[2 * bin] * noisy[2 * bin] + noisy[2 * bin + 1] * noisy[2 * bin + 1]
                after += power
            }
            real[bin] = re
            imag[bin] = im
        }
        check(total.isFinite()) { "降噪网络输出了无效的数" }
        for (bin in BINS until GtcrnFft.SIZE) {
            real[bin] = real[GtcrnFft.SIZE - bin]
            imag[bin] = -imag[GtcrnFft.SIZE - bin]
        }
        GtcrnFft.transform(real, imag, inverse = true)
        for (i in 0 until GtcrnFft.SIZE) overlap[i] += real[i] * window[i]
        System.arraycopy(overlap, 0, ready, 0, GtcrnFft.HOP)
        System.arraycopy(overlap, GtcrnFft.HOP, overlap, 0, GtcrnFft.SIZE - GtcrnFft.HOP)
        overlap.fill(0f, GtcrnFft.SIZE - GtcrnFft.HOP, GtcrnFft.SIZE)
        // 起音立刻放开，收的时候每 16 ms 最多减半，齿音的尾巴不会被剪断。这一帧全是静音就保持原样。
        gainFrom = gainTo
        val judged = if (before > SILENT_POWER) min(1f, sqrt(after / before)) else gainFrom
        gainTo = max(judged, gainFrom * 0.5f)
    }

    private fun clear() {
        voice.fill(0f)
        low.fill(0f)
        frame.fill(0f)
        overlap.fill(0f)
        ready.fill(0f)
        change.fill(0f)
        gains.fill(1f)
        at = 0
        lowAt = 0
        phase = 0
        // 第一帧的前半帧当作静音；第一次推理之前读到的都是 0。
        frameFill = GtcrnFft.SIZE - GtcrnFft.HOP
        readyAt = 1
        gainFrom = 1f
        gainTo = 1f
    }

    companion object {
        private const val BINS = GtcrnFft.SIZE / 2 + 1
        private const val VOICE_SIZE = 2048
        private const val VOICE_MASK = VOICE_SIZE - 1
        private const val LOW_SIZE = GtcrnFft.SIZE
        private const val LOW_MASK = LOW_SIZE - 1
        private const val CHANGE_SIZE = 32
        private const val CHANGE_MASK = CHANGE_SIZE - 1
        private const val KERNEL_HALF = 24
        private const val CUTOFF_HZ = 7_400.0
        private const val KAISER_BETA = 5.0
        /** 一个低频样本从进来到等到自己那一跳算好，要再等 511 个样本（一整帧）。 */
        private const val MODEL_DELAY = GtcrnFft.SIZE - 1
        /** 4 kHz 与 7.5 kHz 对应的频点。 */
        private const val JUDGE_FROM = 128
        private const val JUDGE_TO = 240
        private const val SILENT_POWER = 1e-7f

        /** 输出比输入晚多少个 48 kHz 样本：网络一整帧，加降、升采样两次滤波，共 32.9 ms。 */
        const val LATENCY_SAMPLES = 3 * MODEL_DELAY + 2 * KERNEL_HALF

        /** 降采样与升采样共用的低通（凯泽窗）。三个相位的抽头各自归一，直流不会带出 16 kHz 的镜像。 */
        private val KERNEL: FloatArray = run {
            val taps = DoubleArray(2 * KERNEL_HALF + 1) { i ->
                val n = i - KERNEL_HALF
                val x = PI * n * 2 * CUTOFF_HZ / 48_000
                val edge = n.toDouble() / KERNEL_HALF
                (if (n == 0) 1.0 else sin(x) / x) * besselI0(KAISER_BETA * sqrt(1 - edge * edge))
            }
            for (branch in 0..2) {
                var sum = 0.0
                for (i in branch until taps.size step 3) sum += taps[i]
                for (i in branch until taps.size step 3) taps[i] /= 3 * sum
            }
            FloatArray(taps.size) { taps[it].toFloat() }
        }

        private fun besselI0(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            for (k in 1..30) {
                term *= (x / (2 * k)) * (x / (2 * k))
                sum += term
            }
            return sum
        }
    }
}
