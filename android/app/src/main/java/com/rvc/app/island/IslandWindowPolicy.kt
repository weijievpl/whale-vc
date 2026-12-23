/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

/**
 * Pure WindowManager contract: x/y are left/top pixels under TOP|START gravity. Where the panel sits
 * is decided by [IslandPlacementPolicy]; this object only owns the safe top line and the window flags.
 */
object IslandWindowPolicy {
    /**
     * Expanded overlay top offset. On a Service context Android 14–17 may return 0 for
     * WindowMetrics statusBar insets and null for displayCutout, so always fall back to
     * dimen/status_bar_height and a 36dp floor plus 8dp clearance below the status bar.
     */
    fun expandedSafeTopPx(
        cutoutTopPx: Int,
        insetStatusBarPx: Int,
        dimenStatusBarPx: Int,
        density: Float,
    ): Int = statusBarPx(cutoutTopPx, insetStatusBarPx, dimenStatusBarPx, density) + (CLEARANCE_DP * density.coerceAtLeast(0.5f)).toInt()

    /** 状态栏下沿：系统报的边衬、挖孔和资源尺寸取最大的一个，全都报 0 时按 36dp 算。 */
    fun statusBarPx(cutoutTopPx: Int, insetStatusBarPx: Int, dimenStatusBarPx: Int, density: Float): Int = maxOf(
        cutoutTopPx.coerceAtLeast(0),
        insetStatusBarPx.coerceAtLeast(0),
        dimenStatusBarPx.coerceAtLeast(0),
        (36f * density.coerceAtLeast(0.5f)).toInt(),
    )

    /**
     * 控制台展开后停在哪条线下面。横屏时顶部正中没有状态栏图标，游戏里整条状态栏更是收着的：
     * 贴着上沿展开，不再往下让出半个身位去挡画面。
     */
    fun panelTopPx(landscape: Boolean, expandedSafeTopPx: Int, density: Float): Int =
        if (landscape) (CLEARANCE_DP * density.coerceAtLeast(0.5f)).toInt() else expandedSafeTopPx

    /**
     * 两种形态都允许越过屏幕边（T-129）：不然系统会把控制台按回屏幕里，拖不到真正的边角。
     * 拖丢由 [IslandPlacementPolicy.roam] 拦着。只有控制台要知道窗口外面被点了一下。
     */
    fun islandFlags(expanded: Boolean, mode: IslandTriggerMode): Int =
        android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            (if (expanded) android.view.WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH else 0)

    private const val CLEARANCE_DP = 8f
}
