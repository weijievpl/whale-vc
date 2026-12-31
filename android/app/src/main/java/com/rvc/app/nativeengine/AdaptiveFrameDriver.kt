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
 * （窗口帧 Tier.emittedStart 起的 block 帧）送进追踪器；上一块已播出帧的结果随窗口左移承接到上下文位置，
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
internal class AdaptiveFrameDriver(
    private val frames: Int,
    private val tracker: AdaptiveVocalTracker,
    /** T-107 A1：本驱动冻结的角色中心与快照键（角色 / 参考 / 声纹变了就整只换新驱动，历史天然清空）。 */
    val roleCenterHz: Float = Float.NaN,
    val snapshotKey: String = "",
    /** 跨驱动累计的诊断计数（换角色不清零）。 */
    private val counters: Counters = Counters(),
) {
    /** 诊断计数（单写者：特征线程；报告读）。 */
    class Counters {
        @Volatile var kneeFrames = 0L
        @Volatile var softenedIndexFrames = 0L
    }

    val pitchCorr = FloatArray(frames)
    val indexScale = FloatArray(frames) { 1f }
    val protect = FloatArray(frames)
    /** T-107 A2：逐帧动态 rmsMix（与 [pitchCorr] 同窗口坐标）；平滑增益实验按帧取用，不再整块平均。 */
    private val rmsMixFrames = FloatArray(frames) { 1f }
    var blockRmsMix = 1f
        private set

    fun rmsMixAt(windowFrame: Int): Float = rmsMixFrames[windowFrame.coerceIn(0, frames - 1)]
    private var prevSeq = NO_SEQ
    private var pitchEpoch = 0L

    val kneeFrames: Long get() = counters.kneeFrames
    val softenedIndexFrames: Long get() = counters.softenedIndexFrames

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
        /** T-218：换过一次音高核就加一。两种核的置信度不是同一把尺子，前后不能接着算。 */
        epoch: Long = 0L,
    ) {
        val n = frames
        if (epoch != pitchEpoch) {
            if (prevSeq != NO_SEQ) tracker.reset()
            prevSeq = NO_SEQ
            pitchEpoch = epoch
        }
        // T-107 A1：长时间连续静音后恢复（跳过的块累计 ≥ LONG_GAP_MS）才清追踪器的中位与平滑历史；
        // 普通的句间停顿只清滑动数组，25 秒中位窗口照常承接。
        if (prevSeq != NO_SEQ && seq > prevSeq + 1 && (seq - prevSeq - 1) * shiftFrames.coerceAtLeast(1) * FRAME_MS >= LONG_GAP_MS) {
            tracker.reset()
        }
        if (prevSeq != NO_SEQ && seq == prevSeq + 1 && shiftFrames in 1 until n) {
            System.arraycopy(pitchCorr, shiftFrames, pitchCorr, 0, n - shiftFrames)
            System.arraycopy(indexScale, shiftFrames, indexScale, 0, n - shiftFrames)
            System.arraycopy(protect, shiftFrames, protect, 0, n - shiftFrames)
            System.arraycopy(rmsMixFrames, shiftFrames, rmsMixFrames, 0, n - shiftFrames)
        } else {
            java.util.Arrays.fill(pitchCorr, 0f)
            java.util.Arrays.fill(indexScale, 1f)
            java.util.Arrays.fill(protect, baseProtect.coerceIn(0f, 0.5f))
            java.util.Arrays.fill(rmsMixFrames, baseRmsMix)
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
            rmsMixFrames[i] = out.rmsMixRate
            rms += out.rmsMixRate
            if (out.pitchCorrectionSemitones < -0.01f) counters.kneeFrames++
            if (indexScale[i] < 0.99f) counters.softenedIndexFrames++
        }
        if (end > start) {
            blockRmsMix = (rms / (end - start)).toFloat()
            for (i in end until n) {
                pitchCorr[i] = pitchCorr[end - 1]
                indexScale[i] = indexScale[end - 1]
                protect[i] = protect[end - 1]
                rmsMixFrames[i] = rmsMixFrames[end - 1]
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
        private const val FRAME_MS = 10L
        /** 连续静音超过它才清追踪器历史（首轮工程阈值）。 */
        const val LONG_GAP_MS = 10_000L

        /** 按角色冻结中心建一只新驱动（非实时侧调用：会分配）。 */
        fun forRole(frames: Int, centerHz: Float, snapshotKey: String, counters: Counters): AdaptiveFrameDriver =
            AdaptiveFrameDriver(
                frames,
                AdaptiveVocalTracker(AdaptiveVocalTracker.Config(targetCenterHz = centerHz)),
                roleCenterHz = centerHz,
                snapshotKey = snapshotKey,
                counters = counters,
            )
    }
}

/**
 * T-107 A1（Astra v0.9.6 规格 2C · D1）：角色中心的唯一口径（纯 JVM）。
 * 优先用该角色的有效参考音高，缺失再取同角色有效的 C2 中心，最后 180 Hz；越界 / 非有限值视为缺失。
 */
internal object RoleCenterPolicy {
    const val DEFAULT_CENTER_HZ = 180f

    fun center(roleRefHz: Float?, c2CenterHz: Float?): Float =
        valid(roleRefHz) ?: valid(c2CenterHz) ?: DEFAULT_CENTER_HZ

    private fun valid(v: Float?): Float? = v?.takeIf { it.isFinite() && it in 70f..500f }

    /** 快照键：中心或声纹变了即视为新快照（同角色新参考 / 重建声纹都换新驱动、清历史）。 */
    fun snapshotKey(roleId: String, centerHz: Float, profileRev: String?): String = "$roleId|$centerHz|${profileRev ?: "-"}"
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
