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
    /** 悬浮胶囊的宽和高。T-156：只剩三席，收窄居中，两边留给页面；太窄的屏幕上左右至少各留 16dp。 */
    const val BAR_WIDTH_DP = 264f
    const val BAR_HEIGHT_DP = 58f

    /** 选中的那枚水滴停住时，离胶囊边缘和格子边缘各这么多。 */
    const val DROPLET_INSET_DP = 3f

    /** 胶囊底边到系统手势条（导航栏）顶边的间距。 */
    const val BAR_BOTTOM_GAP_DP = 12f

    /** 滚动末尾最后一项到胶囊顶边的安全余量。 */
    const val CONTENT_GAP_DP = 24f

    /** 页内浮条底边到胶囊顶边的间距。 */
    const val FLOATING_GAP_DP = 10f

    /**
     * 胶囊底色的不透明度。【T-120】老板真机反馈：要微透的琉璃，外围不要任何乳白收边带（T-119 的实底与渐隐带一并撤掉）。
     * 卡片和背景色从背后隐约透过来；就算背后正好是纯黑（浅色）或纯白（深色）的内容，标签仍 ≥ 4.5:1、图标 ≥ 3:1，
     * 由 ThemeInkContrastTest 按标签与图标的真实位置在六套外观上核算。深色底上白字的残影更显眼，所以深色略实一点。
     */
    const val CAPSULE_ALPHA_LIGHT = 0.88f
    const val CAPSULE_ALPHA_DARK = 0.92f

    fun capsuleAlpha(light: Boolean): Float = if (light) CAPSULE_ALPHA_LIGHT else CAPSULE_ALPHA_DARK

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

    /** 键盘弹着时底部浮条先收起来：页面被抬高，浮条会跟着升到屏幕中间，正好挡住搜索结果。 */
    fun dockVisible(imeBottomPx: Int, navBottomPx: Int): Boolean = imeBottomPx <= navBottomPx.coerceAtLeast(0)

    private fun safe(v: Float): Float = if (v.isNaN() || v < 0f) 0f else v
}
