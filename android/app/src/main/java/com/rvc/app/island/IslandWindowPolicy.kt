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
    ): Int {
        val safeDensity = density.coerceAtLeast(0.5f)
        val floorPx = (36f * safeDensity).toInt()
        val clearancePx = (8f * safeDensity).toInt()
        val barTop = maxOf(cutoutTopPx.coerceAtLeast(0), insetStatusBarPx.coerceAtLeast(0), dimenStatusBarPx.coerceAtLeast(0), floorPx)
        return barTop + clearancePx
    }

    fun islandFlags(expanded: Boolean, mode: IslandTriggerMode): Int =
        android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            (if (expanded) android.view.WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            else android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
}
