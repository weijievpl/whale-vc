package com.rvc.app.island

import kotlin.math.abs

/** Pure screen-pixel geometry for positioning the collapsed overlay against a display cutout. */
object CutoutAnchorCalculator {
    data class RectPx(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val centerX: Float get() = (left + right) / 2f
        fun isValid() = right > left && bottom > top
    }
    data class AnchorPx(val x: Int, val y: Int)
    enum class SavedAnchorSource { V2, RESET_LEGACY }

    /** New v2 coordinates are the only valid persisted anchor; every legacy key forces a clean recenter. */
    fun shouldResetLegacyAnchor(hasV2X: Boolean, hasV2Y: Boolean, hasLegacyX: Boolean, hasLegacyY: Boolean): Boolean =
        !(hasV2X && hasV2Y)

    fun initialCollapsedAnchor(
        displayWidthPx: Int,
        pillWidthPx: Int,
        safeInsetTopPx: Int,
        cutoutRects: List<RectPx>,
        fallbackTopPx: Int = 0,
        /** 胶囊里需要对准挖孔中心的那一点距胶囊左缘的距离；null = 胶囊自身中心（旧行为）。 */
        anchorOffsetPx: Int? = null,
    ): AnchorPx {
        val displayWidth = displayWidthPx.coerceAtLeast(0)
        val pillWidth = pillWidthPx.coerceIn(0, displayWidth)
        val screenCenter = displayWidth / 2f
        val topRects = cutoutRects.filter { it.isValid() && it.top <= safeInsetTopPx.coerceAtLeast(0) }
        val targetRect = topRects.minByOrNull { abs(it.centerX - screenCenter) }
        val targetCenter = targetRect?.centerX ?: screenCenter
        val offset = anchorOffsetPx?.coerceIn(0, pillWidth)?.toFloat() ?: (pillWidth / 2f)
        val x = (targetCenter - offset).toInt().coerceIn(0, (displayWidth - pillWidth).coerceAtLeast(0))
        val safeY = maxOf(targetRect?.top ?: 0, fallbackTopPx, 0)
        return AnchorPx(x, safeY)
    }

    /** Drag coordinates are left/top offsets under TOP|START gravity. */
    fun clampCollapsedAnchor(x: Int, y: Int, displayWidthPx: Int, displayHeightPx: Int, pillWidthPx: Int, pillHeightPx: Int): AnchorPx =
        AnchorPx(
            x.coerceIn(0, (displayWidthPx - pillWidthPx).coerceAtLeast(0)),
            y.coerceIn(0, (displayHeightPx - pillHeightPx).coerceAtLeast(0)),
        )

    /** Cutout-related areas are in display coordinates; anchor on the cutout top edge. */
    fun magnetToTopCutout(
        candidate: AnchorPx,
        displayWidthPx: Int,
        pillWidthPx: Int,
        safeInsetTopPx: Int,
        cutoutRects: List<RectPx>,
        magnetBandPx: Int,
        minimumTopPx: Int = 0,
        anchorOffsetPx: Int? = null,
    ): AnchorPx {
        if (candidate.y > magnetBandPx.coerceAtLeast(0)) return candidate
        val anchor = initialCollapsedAnchor(displayWidthPx, pillWidthPx, safeInsetTopPx, cutoutRects, fallbackTopPx = minimumTopPx, anchorOffsetPx = anchorOffsetPx)
        return anchor.copy(y = maxOf(anchor.y, minimumTopPx, 0))
    }

    /** Ensures collapsed overlay y stays below status-bar/cutout touch interception zones. */
    fun enforceSafeTouchTop(
        anchor: AnchorPx,
        safeInsetTopPx: Int,
        statusBarHeightPx: Int,
        clearancePx: Int,
        displayHeightPx: Int = Int.MAX_VALUE,
        pillHeightPx: Int = 0,
    ): AnchorPx {
        val minY = maxOf(safeInsetTopPx.coerceAtLeast(0), statusBarHeightPx.coerceAtLeast(0)) + clearancePx.coerceAtLeast(0)
        val maxY = (displayHeightPx - pillHeightPx.coerceAtLeast(0)).coerceAtLeast(minY)
        return anchor.copy(y = anchor.y.coerceIn(minY, maxY))
    }
}
