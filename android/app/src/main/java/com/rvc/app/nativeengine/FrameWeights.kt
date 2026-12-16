/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/**
 * 【声学 A5】按帧的检索比例与保护权重（纯 JVM，可单测；特征线程单写者，全部写进调用方给的缓冲，零分配）。
 *
 * 检索（index）在气声、换气、尾音这些低能量段会把训练集里最近的「音色碎片」硬贴上来，听起来是金属杂音；
 * 清辅音段则需要保护原特征才咬字清楚。规则：
 * - 低能量帧（比本窗口说话电平 p90 低 [LOW_ENERGY_DB] 以上）：检索比例 × [LOW_ENERGY_INDEX_FACTOR]；
 * - 清音帧：沿用用户的 protect（数值越小保护越强，0.5 = 关闭）；
 * - 清音且低能量（换气、气口、字间底噪）：保护拉满，完全用原特征。
 */
internal object FrameWeights {
    const val LOW_ENERGY_DB = -30f
    const val LOW_ENERGY_INDEX_FACTOR = 0.3f
    /** 绝对静音线（约 −70dBFS 的均方）：整窗都很轻时也按低能量处理。 */
    private const val SILENT_MEAN_SQUARE = 1e-7f

    /** 窗口帧 j 的均方能量（win 从 j·upp 起的 upp 个采样）。 */
    fun frameEnergies(win: FloatArray, frames: Int, upp: Int, out: FloatArray) {
        for (j in 0 until frames) {
            val start = j * upp
            val end = minOf(win.size, start + upp)
            var acc = 0.0
            for (i in start until end) acc += win[i].toDouble() * win[i]
            out[j] = if (end > start) (acc / (end - start)).toFloat() else 0f
        }
    }

    /** 低能量判定：低于本窗 p90 能量 [LOW_ENERGY_DB]，或低于绝对静音线。scratch 会被就地排序。 */
    fun lowEnergyMask(energies: FloatArray, frames: Int, scratch: FloatArray, out: BooleanArray) {
        System.arraycopy(energies, 0, scratch, 0, frames)
        java.util.Arrays.sort(scratch, 0, frames)
        val p90 = scratch[((frames - 1) * 9) / 10]
        val threshold = maxOf(p90 * DB_TO_POWER_LOW, SILENT_MEAN_SQUARE)
        for (j in 0 until frames) out[j] = energies[j] < threshold
    }

    /** 每个窗口帧的检索系数（乘在用户 indexRate 上）。 */
    fun indexFactors(lowEnergy: BooleanArray, frames: Int, out: FloatArray) {
        for (j in 0 until frames) out[j] = if (lowEnergy[j]) LOW_ENERGY_INDEX_FACTOR else 1f
    }

    /**
     * HuBERT 行（20ms）→ 系数：取映射到这一行的窗口帧里的最大值（与 packHubertPhone 的 start / 2 映射一致）。
     */
    fun rowFactor(frameFactors: FloatArray, frames: Int, rows: Int, row: Int): Float {
        val start = maxOf(0, 2 * rows - frames)
        var best = -1f
        for (k in 0..1) {
            val i = 2 * row + k - start
            if (i in 0 until frames && frameFactors[i] > best) best = frameFactors[i]
        }
        return if (best < 0f) 1f else best
    }

    /**
     * 保护权重：phone = raw + (phone − raw)·w。浊音 1；清音 = protect；清音且低能量 = 0（保护拉满）。
     * protect ≥ 0.5 表示用户关闭了保护，此时全部为 1。
     */
    fun protectWeights(f0: FloatArray, lowEnergy: BooleanArray, frames: Int, protect: Float, out: FloatArray) {
        val off = protect >= 0.5f
        val w = protect.coerceIn(0f, 0.5f)
        for (j in 0 until frames) {
            out[j] = when {
                off || f0[j] > 0f -> 1f
                lowEnergy[j] -> 0f
                else -> w
            }
        }
    }

    /** 10^(LOW_ENERGY_DB/10) */
    private const val DB_TO_POWER_LOW = 0.001f
}
