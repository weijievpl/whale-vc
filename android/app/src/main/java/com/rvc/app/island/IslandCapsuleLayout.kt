/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import com.rvc.app.LiveLevelHistory

/**
 * 收起态胶囊的挖孔分栏几何（纯 JVM，可单测；第三波 6b）。
 *
 * 胶囊以挖孔中心为锚点居中，旧版内容整体居中，摄像头会压在文字中间。现在固定为
 * 「左栏（状态点 + 音色名）| 挖孔留空 | 右栏（实时电平）」：左右两栏等宽，所以留空处的中心恰好是胶囊中心，
 * 也就是挖孔中心。胶囊宽度由这里唯一决定，宿主用同一个宽度做居中与磁吸，不再估算 128dp。
 */
object IslandCapsuleLayout {
    const val SIDE_DP = 64f
    const val PADDING_DP = 14f
    /** 胶囊 Row 的子项间距（留空两侧各一份）。 */
    const val SPACING_DP = 7f
    /** 摄像头两侧额外留白。 */
    const val HOLE_MARGIN_DP = 6f
    /** 没有顶部挖孔（或宽度未知）时中间只留一道细缝。 */
    const val MIN_GAP_DP = 4f

    /** 中间留空 Spacer 的宽度：挖孔宽 + 两侧留白，扣掉 Row 已经在留空两侧各加的一份间距。 */
    fun gapDp(cutoutWidthPx: Int?, density: Float): Float {
        if (cutoutWidthPx == null || cutoutWidthPx <= 0 || density <= 0f) return MIN_GAP_DP
        val hole = cutoutWidthPx / density
        return (hole + HOLE_MARGIN_DP * 2f - SPACING_DP * 2f).coerceAtLeast(MIN_GAP_DP)
    }

    /** 胶囊总宽：左右内边距 + 两栏 + 两份间距 + 中间留空。 */
    fun widthDp(gapDp: Float): Float = PADDING_DP * 2f + SIDE_DP * 2f + SPACING_DP * 2f + gapDp

    /** 留空区中心距胶囊左缘的距离；左右等宽时恒等于半宽，即挖孔中心。 */
    fun gapCenterDp(gapDp: Float): Float = PADDING_DP + SIDE_DP + SPACING_DP + gapDp / 2f
}

/**
 * 收起态右栏 3 柱实时电平（纯 JVM，可单测；第三波 6b）。
 *
 * 只在「变声运行中、亮屏、胶囊未淡出、不是音量键隐身微点」时以 ≤20Hz 读取 AppAudioPreview 的
 * @Volatile 输入电平（只读，不碰音频线程）；柱高只在绘制阶段读取。映射与首页电平条一致。
 */
object IslandMeterPolicy {
    const val INTERVAL_MS = 50L
    const val BARS = 3
    /** 三柱的相对高度，让同一电平看起来有起伏而不是三根一样高。 */
    private val WEIGHTS = floatArrayOf(0.72f, 1f, 0.86f)
    /** 静音时保留的最低柱高比例（不是 0，避免柱子消失像坏了）。 */
    const val MIN_BAR_FRACTION = 0.18f

    fun shouldAnimate(engineRunning: Boolean, faded: Boolean, microDot: Boolean, screenOn: Boolean): Boolean =
        engineRunning && !faded && !microDot && screenOn

    /** 用一个 RMS 采样推进三柱：起音即时、回落平滑（与首页电平条同一口径）。 */
    fun step(bars: FloatArray, rms: Float) {
        val v = LiveLevelHistory.meterLevel(if (rms.isNaN()) 0f else rms.coerceIn(0f, 1f))
        for (i in 0 until minOf(bars.size, BARS)) {
            bars[i] = LiveLevelHistory.follow(bars[i], v * WEIGHTS[i])
        }
    }

    fun barFraction(value: Float): Float = MIN_BAR_FRACTION + (1f - MIN_BAR_FRACTION) * value.coerceIn(0f, 1f)
}
