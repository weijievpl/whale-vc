/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import kotlin.math.roundToInt

/**
 * 控制台停在哪里（纯 JVM，可单测；T-120）。坐标一律是物理屏左上角起算的像素。
 *
 * 展开后停在胶囊下方、状态栏之下；按住顶部三个圆点可以拖到安全区里的任何位置；收起时不管在哪都回到挖孔正中。
 */
internal object IslandPlacementPolicy {
    const val PANEL_WIDTH_DP = 320f
    /** 屏幕再窄，两侧合计也至少留这么多，看得出是一块浮着的面板。 */
    const val PANEL_SIDE_ROOM_DP = 24f
    /** 拖到边上时与安全区边缘的距离。 */
    const val EDGE_DP = 8f
    /** 还没量出真实高度时先按这个高度放。 */
    const val PANEL_HEIGHT_GUESS_DP = 280f

    data class PointPx(val x: Int, val y: Int)

    data class AreaPx(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** 读屏用户不能拖动，改用这三个动作。 */
    enum class Spot(val label: String) { TOP("移到顶部"), MIDDLE("移到中间"), BOTTOM("移到底部") }

    fun panelWidthPx(displayWidthPx: Int, density: Float): Int {
        val display = displayWidthPx.coerceAtLeast(1)
        val room = display - (PANEL_SIDE_ROOM_DP * density).roundToInt()
        return minOf(room, (PANEL_WIDTH_DP * density).roundToInt()).coerceIn(1, display)
    }

    /** 可以停放的范围：上边让开状态栏与挖孔，下边让开导航条，横屏时两侧让开挖孔，再各留一点边。 */
    fun safeArea(
        displayWidthPx: Int,
        displayHeightPx: Int,
        safeTopPx: Int,
        insetLeftPx: Int,
        insetRightPx: Int,
        insetBottomPx: Int,
        density: Float,
    ): AreaPx {
        val edge = (EDGE_DP * density).roundToInt()
        return AreaPx(
            left = insetLeftPx.coerceAtLeast(0) + edge,
            top = safeTopPx.coerceAtLeast(0),
            right = displayWidthPx - insetRightPx.coerceAtLeast(0) - edge,
            bottom = displayHeightPx - insetBottomPx.coerceAtLeast(0) - edge,
        )
    }

    /** 夹进安全区；实在放不下时保住左边和上边，拖动手柄在上边，永远够得着。 */
    fun clamp(x: Int, y: Int, widthPx: Int, heightPx: Int, area: AreaPx): PointPx = PointPx(
        x.coerceAtMost(area.right - widthPx).coerceAtLeast(area.left),
        y.coerceAtMost(area.bottom - heightPx).coerceAtLeast(area.top),
    )

    /** 刚展开时停的地方：横向对齐胶囊中心，上边跟着胶囊走，但不高于安全线。 */
    fun home(capsule: CutoutAnchorCalculator.RectPx, widthPx: Int, heightPx: Int, area: AreaPx): PointPx =
        clamp((capsule.centerX - widthPx / 2f).roundToInt(), capsule.top, widthPx, heightPx, area)

    /** 缩成胶囊时窗口的位置：上边与胶囊齐平，横向对准胶囊中心，整扇窗口不出屏幕。 */
    fun dock(capsule: CutoutAnchorCalculator.RectPx, widthPx: Int, displayWidthPx: Int): PointPx = PointPx(
        (capsule.centerX - widthPx / 2f).roundToInt().coerceIn(0, (displayWidthPx - widthPx).coerceAtLeast(0)),
        capsule.top,
    )

    fun spot(spot: Spot, widthPx: Int, heightPx: Int, area: AreaPx): PointPx {
        val x = (area.left + area.right - widthPx) / 2
        val y = when (spot) {
            Spot.TOP -> area.top
            Spot.MIDDLE -> (area.top + area.bottom - heightPx) / 2
            Spot.BOTTOM -> area.bottom - heightPx
        }
        return clamp(x, y, widthPx, heightPx, area)
    }
}

/**
 * 窗口左上角走的那条线段（纯 JVM，可单测；T-120）：进度 0 在 dock（贴着挖孔），进度 1 在 rest（展开后停的地方）。
 * 中途改目的地时目的地那一端定死，另一端按「现在就在这儿」反推，窗口从当前位置接着走，不会跳。
 */
internal data class IslandTrack(val dockX: Float, val dockY: Float, val restX: Float, val restY: Float) {
    constructor(dock: IslandPlacementPolicy.PointPx, rest: IslandPlacementPolicy.PointPx) :
        this(dock.x.toFloat(), dock.y.toFloat(), rest.x.toFloat(), rest.y.toFloat())

    fun x(progress: Float): Float = dockX + (restX - dockX) * progress

    fun y(progress: Float): Float = dockY + (restY - dockY) * progress

    fun headingToDock(progress: Float, dock: IslandPlacementPolicy.PointPx): IslandTrack {
        // 已经几乎贴在挖孔上：另一端离得太远，反推没有意义。
        if (progress < NEAR) return IslandTrack(dock, IslandPlacementPolicy.PointPx(restX.roundToInt(), restY.roundToInt()))
        return IslandTrack(
            dock.x.toFloat(),
            dock.y.toFloat(),
            dock.x + (x(progress) - dock.x) / progress,
            dock.y + (y(progress) - dock.y) / progress,
        )
    }

    fun headingToRest(progress: Float, rest: IslandPlacementPolicy.PointPx): IslandTrack {
        if (progress > 1f - NEAR) return copy(restX = rest.x.toFloat(), restY = rest.y.toFloat())
        return IslandTrack(
            (x(progress) - rest.x * progress) / (1f - progress),
            (y(progress) - rest.y * progress) / (1f - progress),
            rest.x.toFloat(),
            rest.y.toFloat(),
        )
    }

    private companion object {
        const val NEAR = .02f
    }
}
