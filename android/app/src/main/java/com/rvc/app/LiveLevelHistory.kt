/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 首页示波器与电平条的实时电平历史（纯 JVM，可单测；第一波 3）。
 *
 * 旧版的电平来自 ViewModel 每秒一次的统计循环，示波器每 100ms 取样却只拿到每秒一跳的值，
 * 波形是一秒一阶的台阶，电平条每秒跳一次。现在由首页叶子组件在运行且本页处于 RESUMED 时
 * 以 20Hz 直接读取 AppAudioPreview 的 @Volatile 电平（只读，不改音频线程），写进这里。
 *
 * 预分配定长环形数组：[push] 只做几次浮点运算与数组写入，零分配；写入（采样协程）与读取
 * （绘制阶段）都在主线程，不需要锁。显示映射与旧示波器 / 旧电平条保持一致。
 */
class LiveLevelHistory(val points: Int = DEFAULT_POINTS) {
    init {
        require(points >= 2) { "points must be >= 2, got $points" }
    }

    private val input = FloatArray(points)
    private val output = FloatArray(points)
    /** 下一次写入的位置，同时也是当前最旧的点。 */
    private var head = 0
    private var inputEnvelope = 0f
    private var inputPeakHold = 0
    private var outputPeakHold = 0

    /** 最近一次采样的原始 RMS（给 dB 文案用）。 */
    var latestInput = 0f
        private set
    var latestOutput = 0f
        private set

    /** 电平条显示值（0..1 对数刻度）：起音立即跟上，回落平滑。 */
    var inputMeter = 0f
        private set
    var outputMeter = 0f
        private set

    /** 峰值保持（0..1 对数刻度）：保持 [PEAK_HOLD_SAMPLES] 个采样后缓慢回落，静音立即归零。 */
    var inputPeak = 0f
        private set
    var outputPeak = 0f
        private set

    fun push(inputRms: Float, outputRms: Float) {
        val i = sanitize(inputRms)
        val o = sanitize(outputRms)
        latestInput = i
        latestOutput = o
        inputEnvelope += (i - inputEnvelope) * ENVELOPE_ALPHA
        input[head] = inputEnvelope
        output[head] = o
        head = (head + 1) % points

        val inVisual = meterLevel(i)
        val outVisual = meterLevel(o)
        inputMeter = follow(inputMeter, inVisual)
        outputMeter = follow(outputMeter, outVisual)

        if (inVisual <= 0f) {
            inputPeak = 0f
            inputPeakHold = 0
        } else if (inVisual >= inputPeak) {
            inputPeak = inVisual
            inputPeakHold = PEAK_HOLD_SAMPLES
        } else if (inputPeakHold > 0) {
            inputPeakHold--
        } else {
            inputPeak = (inputPeak - PEAK_DECAY).coerceAtLeast(inVisual)
        }

        if (outVisual <= 0f) {
            outputPeak = 0f
            outputPeakHold = 0
        } else if (outVisual >= outputPeak) {
            outputPeak = outVisual
            outputPeakHold = PEAK_HOLD_SAMPLES
        } else if (outputPeakHold > 0) {
            outputPeakHold--
        } else {
            outputPeak = (outputPeak - PEAK_DECAY).coerceAtLeast(outVisual)
        }
    }

    /** 第 [k] 个点（0 = 最旧，points-1 = 最新）的输入包络。 */
    fun inputAt(k: Int): Float = input[(head + k) % points]

    /** 第 [k] 个点（0 = 最旧，points-1 = 最新）的输出电平。 */
    fun outputAt(k: Int): Float = output[(head + k) % points]

    fun reset() {
        input.fill(0f)
        output.fill(0f)
        head = 0
        inputEnvelope = 0f
        latestInput = 0f
        latestOutput = 0f
        inputMeter = 0f
        outputMeter = 0f
        inputPeak = 0f
        outputPeak = 0f
        inputPeakHold = 0
        outputPeakHold = 0
    }

    companion object {
        const val DEFAULT_POINTS = 64
        /** 20Hz：示波器约 3.2 秒历史；减弱动效时降到 10Hz。 */
        const val SAMPLE_INTERVAL_MS = 50L
        const val REDUCED_MOTION_INTERVAL_MS = 100L
        /** dB 数字每 5 个采样（20Hz 下即 4Hz）刷新一次，便于阅读。 */
        const val DB_TEXT_EVERY_SAMPLES = 5
        const val ENVELOPE_ALPHA = 0.55f
        /** 回落：每个采样向目标靠近 35%，约 300ms 落到底。 */
        const val METER_RELEASE = 0.35f
        const val PEAK_HOLD_SAMPLES = 12
        const val PEAK_DECAY = 0.04f
        /** 两端各约 8% 的点做振幅羽化：替代旧版 Offscreen + DstIn 的边缘遮罩，零离屏。 */
        const val EDGE_FRACTION = 0.08f

        private fun sanitize(v: Float): Float = if (v.isNaN()) 0f else v.coerceIn(0f, 1f)

        /** 与旧电平条一致的对数显示刻度：约 -58 dBFS → 0，-10 dBFS → 1；静音为 0。 */
        fun meterLevel(rms: Float): Float {
            if (rms <= 0.001f) return 0f
            val db = 20.0 * log10(rms.coerceAtLeast(1e-6f).toDouble())
            return ((db + 58.0) / 48.0).coerceIn(0.0, 1.0).toFloat()
        }

        /** 与旧示波器一致的振幅显示增益：-60..-20 dBFS 线性映射到 0..1 后开方。 */
        fun displayGain(rms: Float): Float {
            val db = 20.0 * log10(rms.coerceAtLeast(1e-6f).toDouble())
            val norm = ((db + 60.0) / 40.0).coerceIn(0.0, 1.0)
            return sqrt(norm).toFloat()
        }

        /** 起音立即跟上，回落按 [METER_RELEASE] 平滑。 */
        fun follow(current: Float, target: Float): Float =
            if (target >= current) target else current + (target - current) * METER_RELEASE

        /** 两端振幅羽化窗：端点为 0，进入中段后为 1，中间用 smoothstep 过渡。 */
        fun edgeWindow(k: Int, points: Int, fraction: Float = EDGE_FRACTION): Float {
            val edge = (points * fraction).coerceAtLeast(1f)
            val distance = minOf(k, points - 1 - k).coerceAtLeast(0).toFloat()
            val t = (distance / edge).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
    }
}
