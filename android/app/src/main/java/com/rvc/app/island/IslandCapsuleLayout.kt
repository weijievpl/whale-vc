/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import com.rvc.app.LiveLevelHistory

/**
 * 收起态胶囊的挖孔分栏几何（纯 JVM，可单测；第三波 6b，去 AI 味 I1 改为非对称分栏）。
 *
 * 固定为「左栏（状态点 + 音色名）| 挖孔留空 | 右栏（实时电平）」。6b 版左右各 64dp 等宽：右栏的 3 柱电平
 * 只有 18dp 却占了 64dp，左栏扣掉状态点只剩约 51dp，「科比man」只露出「科…」。
 * 现在右栏收窄到 [RIGHT_DP]，左栏按「左侧系统状态栏（时间 + 首个图标）占用约 [STATUS_SAFE_LEFT_FRACTION]
 * 屏宽」反推，夹在 [LEFT_MIN_DP]..[LEFT_MAX_DP]；胶囊不再以自身中心对准挖孔，而是以留空区中心
 * [gapCenterDp] 对准挖孔中心（锚点计算见 CutoutAnchorCalculator 的 anchorOffsetPx）。
 */
object IslandCapsuleLayout {
    const val LEFT_MIN_DP = 64f
    const val LEFT_MAX_DP = 84f
    /** 右栏：3 柱电平 18dp + 余量。 */
    const val RIGHT_DP = 36f
    const val PADDING_DP = 12f
    /** 胶囊 Row 的子项间距（留空两侧各一份）。 */
    const val SPACING_DP = 6f
    /** 摄像头两侧额外留白。 */
    const val HOLE_MARGIN_DP = 6f
    /** 没有顶部挖孔（或宽度未知）时中间只留一道细缝。 */
    const val MIN_GAP_DP = 4f
    /** 左侧系统状态栏（时间 + 首个图标）大约占用的屏宽比例：胶囊左缘不越过这条线。 */
    const val STATUS_SAFE_LEFT_FRACTION = 0.22f
    /** 左栏里状态点 + 与名字的间距。 */
    const val DOT_WITH_GAP_DP = 12f

    /** 中间留空 Spacer 的宽度：挖孔宽 + 两侧留白，扣掉 Row 已经在留空两侧各加的一份间距。 */
    fun gapDp(cutoutWidthPx: Int?, density: Float): Float {
        if (cutoutWidthPx == null || cutoutWidthPx <= 0 || density <= 0f) return MIN_GAP_DP
        val hole = cutoutWidthPx / density
        return (hole + HOLE_MARGIN_DP * 2f - SPACING_DP * 2f).coerceAtLeast(MIN_GAP_DP)
    }

    /** 左栏宽度：挖孔中心向左能用的空间（扣掉状态栏安全线、内边距、间距与半个留空），夹在 64..84dp。 */
    fun leftDp(screenWidthDp: Float, cutoutCenterDp: Float?, gapDp: Float): Float {
        if (screenWidthDp.isNaN() || screenWidthDp <= 0f) return LEFT_MIN_DP
        val center = cutoutCenterDp?.takeIf { !it.isNaN() && it > 0f } ?: (screenWidthDp / 2f)
        val room = center - screenWidthDp * STATUS_SAFE_LEFT_FRACTION - PADDING_DP - SPACING_DP - gapDp.coerceAtLeast(0f) / 2f
        return room.coerceIn(LEFT_MIN_DP, LEFT_MAX_DP)
    }

    /** 名字实际可用宽度（扣掉状态点与间距）。 */
    fun nameRoomDp(leftDp: Float): Float = (leftDp - DOT_WITH_GAP_DP).coerceAtLeast(0f)

    /** 胶囊总宽：左右内边距 + 两栏 + 两份间距 + 中间留空。 */
    fun widthDp(gapDp: Float, leftDp: Float): Float = PADDING_DP * 2f + leftDp + RIGHT_DP + SPACING_DP * 2f + gapDp

    /** 留空区中心距胶囊左缘的距离：宿主把这一点对准物理挖孔中心。 */
    fun gapCenterDp(gapDp: Float, leftDp: Float): Float = PADDING_DP + leftDp + SPACING_DP + gapDp / 2f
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
