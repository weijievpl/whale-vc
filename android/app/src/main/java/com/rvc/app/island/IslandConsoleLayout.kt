/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

/**
 * 展开态面板的视觉层级与读屏文案（纯 JVM，可单测；第三波 6c，T-120 加上拖动手柄，T-129 收成两行）。
 *
 * 第一行：大号圆形启停主按钮、音色名 + 状态、「收起」，顶部正中是三个圆点的拖动手柄。
 * 第二行：「原声」「耳返」两个状态块，右边横着滑的是音色。装了音效才有第三行。
 * 「原声保命」用独立的琥珀警示色，与普通开关一眼区分。
 */
object IslandConsoleLayout {
    const val MAIN_BUTTON_DP = 56f
    const val MIN_TOUCH_DP = 48f
    const val CLOSE_WIDTH_DP = 56f
    /** 「原声」「耳返」状态块的宽度（高度即一行的 [MIN_TOUCH_DP]），以及里面那枚圆盘的直径。 */
    const val TILE_WIDTH_DP = 52f
    const val TILE_DISC_DP = 26f
    /** 圆盘亮起时光晕走到多远，以及圆盘下沿到字的距离。 */
    const val TILE_GLOW_DP = 24f
    const val TILE_LABEL_GAP_DP = 2f
    /** 启停圆盘的直径；外面一圈到 [MAIN_BUTTON_DP] 留给光晕，整块都能点。 */
    const val MAIN_DISC_DP = 44f
    /** 音色与音效胶囊看得见的高度；热区仍是 [MIN_TOUCH_DP]。 */
    const val PILL_HEIGHT_DP = 34f
    const val PADDING_DP = 12f
    /** 标题行上方给三个圆点留的高度。 */
    const val HEADER_TOP_DP = 16f
    /** 从上边到标题行结束：三个圆点、启停和「收起」都在这一段里。 */
    const val HEADER_DP = HEADER_TOP_DP + MAIN_BUTTON_DP
    const val ROW_GAP_DP = 4f
    const val BOTTOM_DP = 8f
    const val RADIUS_DP = 26f

    /** 拖到屏幕外最多探出去这么多：最外侧的「启停」「收起」和最下面一排按钮都还露着一半，照样点得到。 */
    const val OVERHANG_SIDE_DP = PADDING_DP + CLOSE_WIDTH_DP / 2f
    const val OVERHANG_BOTTOM_DP = BOTTOM_DP + MIN_TOUCH_DP / 2f

    const val HANDLE_DOTS = 3
    const val HANDLE_DOT_DP = 4f
    const val HANDLE_TOP_DP = 6f
    /** 拖动热区：横向只占正中这一段，纵向 [MIN_TOUCH_DP]，压到标题行但只压在音色名上。 */
    const val HANDLE_WIDTH_DP = 120f

    /** 整张控制台有多高：标题行 + 一行按钮；装了音效再多一行。横屏游戏里能少挡就少挡。 */
    fun heightDp(pads: Boolean): Float = HEADER_DP + (ROW_GAP_DP + MIN_TOUCH_DP) * (if (pads) 2 else 1) + BOTTOM_DP

    /** 光晕贴着圆盘边最浓，向外匀着变淡：走到字的上沿时还剩几成。 */
    fun glowAtLabel(): Float = (1f - TILE_LABEL_GAP_DP / (TILE_GLOW_DP - TILE_DISC_DP / 2f)).coerceIn(0f, 1f)

    /** 手柄热区离左侧启停按钮、右侧收起按钮各还有多远；小于 0 就是压住了按钮。 */
    fun handleClearanceDp(panelWidthDp: Float): Pair<Float, Float> {
        val left = (panelWidthDp - HANDLE_WIDTH_DP) / 2f
        val right = left + HANDLE_WIDTH_DP
        return Pair(left - PADDING_DP - MAIN_BUTTON_DP, panelWidthDp - PADDING_DP - CLOSE_WIDTH_DP - right)
    }

    fun mainButtonLabel(engineRunning: Boolean): String = if (engineRunning) "停止变声" else "启动变声"

    /** 状态块上看得见的两个字；读屏念完整的 [bypassLabel] / [earbackLabel]。 */
    const val BYPASS_SHORT = "原声"
    const val EARBACK_SHORT = "耳返"

    fun bypassLabel(bypass: Boolean): String = if (bypass) "恢复变声" else "原声保命"

    fun bypassStateDescription(bypass: Boolean): String = if (bypass) "原声保命中，对方听到的是原声" else "未开启"

    fun earbackLabel(enabled: Boolean): String = if (enabled) "耳返 开" else "耳返 关"

    fun earbackStateDescription(enabled: Boolean): String = if (enabled) "耳机可听到变声后的自己" else "本机监听已静音"
}
