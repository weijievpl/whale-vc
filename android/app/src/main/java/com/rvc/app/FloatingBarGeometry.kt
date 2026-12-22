/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 镂空悬浮底栏的统一几何（纯 JVM，可单测）。
 *
 * 页面不再在底栏上方被裁切，而是贯通到屏幕底部：滚动内容从悬浮胶囊的两侧与下方穿过去。
 * 为保证滚到底时最后一项完整露在胶囊上方，各页的滚动末尾统一留出 [contentBottomDp]；
 * 页内贴底的浮条（音色库「当前音色」迷你条、下载 / 导入任务条）统一放在 [floatingBottomDp]。
 *
 * 所有距离都从屏幕底边向上量，单位 dp。
 */
object FloatingBarGeometry {
    /** 悬浮胶囊高度。T-119：五席后略加高，图标与标签不挤。 */
    const val BAR_HEIGHT_DP = 68f

    /** 胶囊底边到系统手势条（导航栏）顶边的间距。 */
    const val BAR_BOTTOM_GAP_DP = 12f

    /** 滚动末尾最后一项到胶囊顶边的安全余量。 */
    const val CONTENT_GAP_DP = 24f

    /** 页内浮条底边到胶囊顶边的间距。 */
    const val FLOATING_GAP_DP = 10f

    /**
     * 胶囊底色的不透明度：内容会从胶囊背后穿过，图标与文字必须始终压得住。
     * 【T-111】0.94 → 0.98：真机截图里 0.94 仍看得见背后卡片的字影（字影对比 1.13–1.17）。
     * 【T-119】0.98 → 1：五席后字更密，深色下 0.98 还剩一点明暗，直接用实底。
     */
    const val CAPSULE_SURFACE_ALPHA = 1f

    /**
     * 【T-119】柔和收边：胶囊上沿往上这一小段，页面内容渐渐淡进页面底色，不会贴着胶囊露出半截字。
     * 不超过 [FLOATING_GAP_DP]，否则会盖到音色库的迷你条。这不是铺满底部的遮罩：胶囊下方的手势条区域仍然通透。
     */
    const val EDGE_FADE_DP = FLOATING_GAP_DP

    /** 收边最实处的不透明度。 */
    const val EDGE_FADE_ALPHA = 0.92f

    /** 胶囊顶边到屏幕底边的距离（= 被胶囊挡住的高度）。 */
    fun barTopDp(navBottomDp: Float): Float = safe(navBottomDp) + BAR_BOTTOM_GAP_DP + BAR_HEIGHT_DP

    /** 各页滚动末尾统一的底部留白：胶囊占高 + 手势条 + 安全余量。 */
    fun contentBottomDp(navBottomDp: Float): Float = barTopDp(navBottomDp) + CONTENT_GAP_DP

    /** 由页面拿到的底部留白反推页内浮条的底边位置（浮条落在胶囊上方，不钻到底栏下面）。 */
    fun floatingBottomDp(contentBottomDp: Float): Float =
        (safe(contentBottomDp) - CONTENT_GAP_DP).coerceAtLeast(0f) + FLOATING_GAP_DP

    /**
     * 软键盘弹出时页面容器只抬高「键盘高出手势条的部分」：与旧版 safeDrawing（取导航栏与键盘的较大者）
     * 的总高度一致，输入框照常被顶到键盘上方。
     */
    fun imeLiftDp(imeBottomDp: Float, navBottomDp: Float): Float = (safe(imeBottomDp) - safe(navBottomDp)).coerceAtLeast(0f)

    private fun safe(v: Float): Float = if (v.isNaN() || v < 0f) 0f else v
}
