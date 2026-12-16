/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.AdaptiveVocalTracker
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 【声学 D1】按帧驱动 AdaptiveVocalTracker（纯 JVM，可单测；特征线程单写者）。
 *
 * 追踪器要求「每帧恰好处理一次、按时间顺序」。窗口每块右移 block 帧，所以每块只把本块播出的帧
 * （窗口帧 T − XF_FR − block 起的 block 帧）送进追踪器；上一块已播出帧的结果随窗口左移承接到上下文位置，
 * 前视帧沿用最后一帧的结果。块序号断开（静音跳块）时上下文回到中性值。
 *
 * 输出三组逐帧向量：
 * - pitchCorr：防破音软拐点修正（半音，≤ 0）；
 * - indexScale：动态检索比例 / 用户检索比例（0..1，清音帧约 0.35）；
 * - protect：动态 protect（清音帧压到用户值的 15%，保护更强）；
 * 以及本块的动态 rmsMix（用户 rmsMix 为 1 直通时追踪器也保持 1）。
 *
 * 追踪器每帧返回一个结果对象（约 30 个 / 块）、中位数表有装箱 Double：默认关闭的开发者功能，开启时才有这点分配。
 */
internal class AdaptiveFrameDriver(private val frames: Int, private val tracker: AdaptiveVocalTracker) {
    val pitchCorr = FloatArray(frames)
    val indexScale = FloatArray(frames) { 1f }
    val protect = FloatArray(frames)
    var blockRmsMix = 1f
        private set
    private var prevSeq = NO_SEQ

    @Volatile var kneeFrames = 0L
        private set
    @Volatile var softenedIndexFrames = 0L
        private set

    fun step(
        seq: Long,
        shiftFrames: Int,
        emittedStart: Int,
        emittedCount: Int,
        f0: FloatArray,
        confidence: FloatArray,
        energy: FloatArray,
        basePitch: Float,
        baseIndex: Float,
        baseProtect: Float,
        baseRmsMix: Float,
    ) {
        val n = frames
        if (prevSeq != NO_SEQ && seq == prevSeq + 1 && shiftFrames in 1 until n) {
            System.arraycopy(pitchCorr, shiftFrames, pitchCorr, 0, n - shiftFrames)
            System.arraycopy(indexScale, shiftFrames, indexScale, 0, n - shiftFrames)
            System.arraycopy(protect, shiftFrames, protect, 0, n - shiftFrames)
        } else {
            java.util.Arrays.fill(pitchCorr, 0f)
            java.util.Arrays.fill(indexScale, 1f)
            java.util.Arrays.fill(protect, baseProtect.coerceIn(0f, 0.5f))
        }
        val start = emittedStart.coerceIn(0, n)
        val end = (emittedStart + emittedCount).coerceIn(start, n)
        var rms = 0.0
        for (i in start until end) {
            val out = tracker.process(
                f0[i], confidence[i], Float.NaN, sqrt(energy[i].coerceAtLeast(0f)),
                basePitch, baseIndex, baseProtect, baseRmsMix,
            )
            pitchCorr[i] = out.pitchCorrectionSemitones
            indexScale[i] = if (baseIndex > 0.01f) (out.indexRate / baseIndex).coerceIn(0f, 1f) else 1f
            protect[i] = out.protect
            rms += out.rmsMixRate
            if (out.pitchCorrectionSemitones < -0.01f) kneeFrames++
            if (indexScale[i] < 0.99f) softenedIndexFrames++
        }
        if (end > start) {
            blockRmsMix = (rms / (end - start)).toFloat()
            for (i in end until n) {
                pitchCorr[i] = pitchCorr[end - 1]
                indexScale[i] = indexScale[end - 1]
                protect[i] = protect[end - 1]
            }
        }
        prevSeq = seq
    }

    /** 软拐点修正写回 F0（移调前的域，乘 2^(修正/12)）；清音帧不动。 */
    fun applyPitch(f0: FloatArray) {
        for (i in 0 until minOf(frames, f0.size)) {
            val c = pitchCorr[i]
            if (f0[i] > 0f && c < 0f) f0[i] *= 2f.pow(c / 12f)
        }
    }

    /**
     * 逐帧权重 w：phone = raw + (phone − raw)·w。
     * 浊音 1；清音 = 动态 protect；清音且低能量 = 0；用户关闭保护（protect ≥ 0.5）时不做保护。
     * 最后乘以动态检索比例（等价于该帧用 indexRate × indexScale 做检索混合）。
     */
    fun weights(f0: FloatArray, lowEnergy: BooleanArray?, userProtectOff: Boolean, out: FloatArray) {
        for (i in 0 until minOf(frames, out.size)) {
            val base = when {
                userProtectOff || f0[i] > 0f -> 1f
                lowEnergy != null && lowEnergy[i] -> 0f
                else -> protect[i].coerceIn(0f, 0.5f)
            }
            out[i] = base * indexScale[i]
        }
    }

    companion object {
        private const val NO_SEQ = Long.MIN_VALUE
    }
}

/** 【声学 D1】RMVPE / FCPE 的逐帧峰值置信度（salience 行最大值，夹在 0..1）。 */
internal object F0Confidence {
    fun peaks(flat: FloatArray, frames: Int, stride: Int, out: FloatArray): Int {
        val n = minOf(frames, out.size, if (stride > 0) flat.size / stride else 0)
        for (f in 0 until n) {
            val o = f * stride
            var peak = flat[o]
            for (i in 1 until minOf(stride, 360)) if (flat[o + i] > peak) peak = flat[o + i]
            out[f] = peak.coerceIn(0f, 1f)
        }
        return n
    }
}
