/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

/**
 * 展开态面板的视觉层级与读屏文案（纯 JVM，可单测；第三波 6c）。
 *
 * 旧版三个主操作（启停 / 原声保命 / 耳返）是同样大小的胶囊，主次不分；「收起」只有约 28dp 触控区。
 * 现在：大号圆形启停主按钮在左，音色名 + 状态居中，≥48dp 的「收起」在右；
 * 「原声保命」用独立的琥珀警示色开关，与普通开关一眼区分。
 */
object IslandConsoleLayout {
    const val MAIN_BUTTON_DP = 56f
    const val MIN_TOUCH_DP = 48f
    const val TOGGLE_MIN_HEIGHT_DP = 44f

    fun mainButtonLabel(engineRunning: Boolean): String = if (engineRunning) "停止变声" else "启动变声"

    fun bypassLabel(bypass: Boolean): String = if (bypass) "恢复变声" else "原声保命"

    fun bypassStateDescription(bypass: Boolean): String = if (bypass) "原声保命中，对方听到的是原声" else "未开启"

    fun earbackLabel(enabled: Boolean): String = if (enabled) "耳返 开" else "耳返 关"

    fun earbackStateDescription(enabled: Boolean): String = if (enabled) "耳机可听到变声后的自己" else "本机监听已静音"
}
