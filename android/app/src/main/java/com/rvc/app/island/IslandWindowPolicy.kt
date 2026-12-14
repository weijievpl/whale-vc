package com.rvc.app.island

/** Pure WindowManager positioning contract: x/y are left/top pixels under TOP|START gravity. */
object IslandWindowPolicy {
    enum class Width { WRAP_CONTENT, MATCH_PARENT, FIXED }
    data class Placement(
        val width: Width,
        val x: Int,
        val y: Int,
        val microDot: Boolean = false,
        val notTouchable: Boolean = false,
        val explicitWidthPx: Int? = null,
    )

    fun expandedWidthPx(displayWidthPx: Int, density: Float): Int =
        minOf(displayWidthPx.coerceAtLeast(1), (420f * density.coerceAtLeast(.1f)).toInt().coerceAtLeast(1))

    fun expandedX(displayWidthPx: Int, expandedWidthPx: Int): Int =
        ((displayWidthPx - expandedWidthPx) / 2).coerceAtLeast(0)

    fun forExpanded(
        expanded: Boolean,
        collapsedAnchor: CutoutAnchorCalculator.AnchorPx,
    ): Placement = if (expanded) {
        Placement(Width.MATCH_PARENT, 0, collapsedAnchor.y)
    } else Placement(Width.WRAP_CONTENT, collapsedAnchor.x, collapsedAnchor.y)

    fun forExpanded(
        expanded: Boolean,
        collapsedAnchor: CutoutAnchorCalculator.AnchorPx,
        displayWidthPx: Int,
        density: Float,
    ): Placement = if (expanded) {
        val widthPx = expandedWidthPx(displayWidthPx, density)
        val fillsDisplay = widthPx >= displayWidthPx.coerceAtLeast(1)
        Placement(if (fillsDisplay) Width.MATCH_PARENT else Width.FIXED,
            if (fillsDisplay) 0 else expandedX(displayWidthPx, widthPx), collapsedAnchor.y,
            explicitWidthPx = widthPx)
    } else Placement(Width.WRAP_CONTENT, collapsedAnchor.x, collapsedAnchor.y)

    fun forMode(
        expanded: Boolean,
        mode: IslandTriggerMode,
        collapsedAnchor: CutoutAnchorCalculator.AnchorPx,
        displayWidthPx: Int = 420,
        density: Float = 1f,
    ): Placement {
        if (expanded) {
            val widthPx = expandedWidthPx(displayWidthPx, density)
            val fillsDisplay = widthPx >= displayWidthPx.coerceAtLeast(1)
            return Placement(
                width = if (fillsDisplay) Width.MATCH_PARENT else Width.FIXED,
                x = if (fillsDisplay) 0 else expandedX(displayWidthPx, widthPx),
                y = collapsedAnchor.y,
                explicitWidthPx = widthPx,
            )
        }
        return Placement(
            Width.WRAP_CONTENT,
            collapsedAnchor.x,
            collapsedAnchor.y,
            microDot = mode == IslandTriggerMode.VOLUME_KEY_ONLY,
            notTouchable = false,
        )
    }

    fun islandFlags(expanded: Boolean, mode: IslandTriggerMode): Int =
        android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            (if (expanded) android.view.WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH else 0) or
            0
}
