/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

/**
 * 展开态面板的视觉层级与读屏文案（纯 JVM，可单测；第三波 6c，T-120 加上拖动手柄）。
 *
 * 大号圆形启停主按钮在左，音色名 + 状态居中，≥48dp 的「收起」在右，顶部正中是三个圆点的拖动手柄；
 * 「原声保命」用独立的琥珀警示色开关，与普通开关一眼区分。
 */
object IslandConsoleLayout {
    const val MAIN_BUTTON_DP = 56f
    const val MIN_TOUCH_DP = 48f
    const val TOGGLE_MIN_HEIGHT_DP = 48f
    const val CLOSE_WIDTH_DP = 56f
    /** 音色胶囊看得见的高度；热区仍是 [MIN_TOUCH_DP]。 */
    const val PILL_HEIGHT_DP = 36f
    const val PADDING_DP = 16f
    /** 标题行上方给三个圆点留的高度。 */
    const val HEADER_TOP_DP = 24f
    const val RADIUS_DP = 28f

    const val HANDLE_DOTS = 3
    const val HANDLE_DOT_DP = 4f
    const val HANDLE_TOP_DP = 10f
    /** 拖动热区：横向只占正中这一段，纵向 [MIN_TOUCH_DP]，压到标题行但只压在音色名上。 */
    const val HANDLE_WIDTH_DP = 120f

    /** 手柄热区离左侧启停按钮、右侧收起按钮各还有多远；小于 0 就是压住了按钮。 */
    fun handleClearanceDp(panelWidthDp: Float): Pair<Float, Float> {
        val left = (panelWidthDp - HANDLE_WIDTH_DP) / 2f
        val right = left + HANDLE_WIDTH_DP
        return Pair(left - PADDING_DP - MAIN_BUTTON_DP, panelWidthDp - PADDING_DP - CLOSE_WIDTH_DP - right)
    }

    fun mainButtonLabel(engineRunning: Boolean): String = if (engineRunning) "停止变声" else "启动变声"

    fun bypassLabel(bypass: Boolean): String = if (bypass) "恢复变声" else "原声保命"

    fun bypassStateDescription(bypass: Boolean): String = if (bypass) "原声保命中，对方听到的是原声" else "未开启"

    fun earbackLabel(enabled: Boolean): String = if (enabled) "耳返 开" else "耳返 关"

    fun earbackStateDescription(enabled: Boolean): String = if (enabled) "耳机可听到变声后的自己" else "本机监听已静音"
}
