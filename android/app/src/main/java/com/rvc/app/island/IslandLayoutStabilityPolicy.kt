/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import kotlin.math.abs

/**
 * 灵动岛防抖（小米小窗 / 分屏 / 悬浮窗缩放）的纯 JVM 策略。
 *
 * 根因：IslandOverlayService 与主界面同进程。主界面进入小窗后，进程配置跟随小窗，
 * `currentWindowMetrics` / `displayMetrics` 变成小窗尺寸 —— onConfigurationChanged 按小窗宽度
 * 重算居中锚点，布局回调又无条件 updateViewLayout，于是灵动岛来回跳位、闪烁。
 *
 * 规则：
 *  · 锚点永远按物理屏（`maximumWindowMetrics` / `Display.getRealSize`）计算；
 *  · 只有物理屏尺寸真的变了（旋转 / 折叠 / 分辨率）才重算锚点；
 *  · 布局回调只在「锚点未持久化、用户没拖过、收起态、偏移 > 2px」时才 updateViewLayout。
 */
internal object IslandLayoutStabilityPolicy {
    /** 小于等于这个像素差的「重新居中」不值得一次 updateViewLayout（防布局回调自激抖动）。 */
    const val RELAYOUT_TOLERANCE_PX = 2

    data class DisplaySizePx(val width: Int, val height: Int)

    /** 物理屏是否变了；从未排过版（[laidOut] 为 null）也算变化。小窗只改进程配置，不改物理屏。 */
    fun displayChanged(laidOut: DisplaySizePx?, current: DisplaySizePx): Boolean = laidOut != current

    /** 自动居中只服务「首次放置」：用户的持久化锚点、拖动过的位置与展开面板一律不动。 */
    fun canAutoRecenter(anchorPersisted: Boolean, userDragged: Boolean, collapsed: Boolean): Boolean =
        !anchorPersisted && !userDragged && collapsed

    /** 新旧位置差超过 [tolerancePx] 才值得一次 updateViewLayout。 */
    fun movedBeyondTolerance(
        currentX: Int,
        currentY: Int,
        targetX: Int,
        targetY: Int,
        tolerancePx: Int = RELAYOUT_TOLERANCE_PX,
    ): Boolean = abs(targetX - currentX) > tolerancePx || abs(targetY - currentY) > tolerancePx
}
