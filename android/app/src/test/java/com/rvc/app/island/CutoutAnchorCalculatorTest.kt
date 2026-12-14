package com.rvc.app.island

import org.junit.Assert.*
import org.junit.Test

class CutoutAnchorCalculatorTest {
    private val rects = listOf(
        CutoutAnchorCalculator.RectPx(440, 0, 640, 72),
        CutoutAnchorCalculator.RectPx(0, 0, 80, 60),
        CutoutAnchorCalculator.RectPx(300, 160, 500, 220),
    )

    @Test fun initialAnchorCentersCapsuleOnTopCutoutBoundingRect() {
        assertEquals(CutoutAnchorCalculator.AnchorPx(470, 6),
            CutoutAnchorCalculator.initialCollapsedAnchor(1080, 140, 72, rects, fallbackTopPx = 6))
    }
    @Test fun noUsableTopCutoutFallsBackToScreenCenter() {
        val lower = listOf(CutoutAnchorCalculator.RectPx(400, 200, 600, 260))
        assertEquals(CutoutAnchorCalculator.AnchorPx(470, 6),
            CutoutAnchorCalculator.initialCollapsedAnchor(1080, 140, 80, lower, fallbackTopPx = 6))
    }
    @Test fun invalidAndZeroWidthCutoutsAreIgnored() {
        val invalid = listOf(CutoutAnchorCalculator.RectPx(500, 0, 500, 80), CutoutAnchorCalculator.RectPx(4, 10, 8, 2))
        assertEquals(CutoutAnchorCalculator.AnchorPx(470, 6),
            CutoutAnchorCalculator.initialCollapsedAnchor(1080, 140, 80, invalid, fallbackTopPx = 6))
    }
    @Test fun veryWideCapsuleIsClampedToDisplay() {
        assertEquals(CutoutAnchorCalculator.AnchorPx(0, 0),
            CutoutAnchorCalculator.initialCollapsedAnchor(100, 240, 70, rects, fallbackTopPx = 0))
    }
    @Test fun cutoutAnchorUsesTopEdgeAndHonorsMinimumTopInset() {
        assertEquals(CutoutAnchorCalculator.AnchorPx(470, 6),
            CutoutAnchorCalculator.initialCollapsedAnchor(1080, 140, 72, rects, fallbackTopPx = 6))
    }
    @Test fun noCutoutAnchorStillAvoidsTopEdgeWhenMinimumSupplied() {
        assertEquals(CutoutAnchorCalculator.AnchorPx(470, 6),
            CutoutAnchorCalculator.initialCollapsedAnchor(1080, 140, 0, emptyList(), fallbackTopPx = 6))
    }
    @Test fun v2CoordinatesAreKeptAndLegacyCoordinatesIgnoredOnceMigrated() {
        assertFalse(CutoutAnchorCalculator.shouldResetLegacyAnchor(true, true, true, true))
    }
    @Test fun missingEitherV2AxisForcesCleanRecenterEvenIfLegacyValuesExist() {
        assertTrue(CutoutAnchorCalculator.shouldResetLegacyAnchor(false, true, true, true))
        assertTrue(CutoutAnchorCalculator.shouldResetLegacyAnchor(true, false, false, false))
    }
    @Test fun landscapeRotationRecomputesAnchorAgainstNewDisplayCutoutCenter() {
        val landscapeCutout = listOf(CutoutAnchorCalculator.RectPx(850, 0, 950, 36))
        assertEquals(CutoutAnchorCalculator.AnchorPx(840, 6),
            CutoutAnchorCalculator.initialCollapsedAnchor(1800, 120, 36, landscapeCutout, fallbackTopPx = 6))
    }
    @Test fun clampKeepsDragInsideDisplayBounds() {
        assertEquals(CutoutAnchorCalculator.AnchorPx(940, 740),
            CutoutAnchorCalculator.clampCollapsedAnchor(2000, 2000, 1080, 800, 140, 60))
    }
    @Test fun clampHandlesDisplaySmallerThanPill() {
        assertEquals(CutoutAnchorCalculator.AnchorPx(0, 0),
            CutoutAnchorCalculator.clampCollapsedAnchor(50, 50, 80, 40, 160, 60))
    }
    @Test fun topFortyEightDpBandMagnetsToCutoutCenter() {
        val snapped = CutoutAnchorCalculator.magnetToTopCutout(
            CutoutAnchorCalculator.AnchorPx(60, 48), 1080, 140, 72, rects, 48, 6,
        )
        assertEquals(CutoutAnchorCalculator.AnchorPx(470, 6), snapped)
    }
    @Test fun belowTopMagnetBandKeepsUserAnchor() {
        val moved = CutoutAnchorCalculator.AnchorPx(190, 49)
        assertEquals(moved, CutoutAnchorCalculator.magnetToTopCutout(moved, 1080, 140, 72, rects, 48))
    }
    @Test fun topMagnetBandIncludesExactBoundary() {
        assertEquals(CutoutAnchorCalculator.AnchorPx(470, 6),
            CutoutAnchorCalculator.magnetToTopCutout(CutoutAnchorCalculator.AnchorPx(50, 48),1080,140,72,rects,48,6))
    }
    @Test fun magnetCentersWithoutCutout() {
        assertEquals(CutoutAnchorCalculator.AnchorPx(470,6),
            CutoutAnchorCalculator.magnetToTopCutout(CutoutAnchorCalculator.AnchorPx(0,1),1080,140,0,emptyList(),48,6))
    }
    @Test fun enforceSafeTouchTopLiftsZeroYBelowStatusBarAndCutout() {
        val lifted = CutoutAnchorCalculator.enforceSafeTouchTop(
            anchor = CutoutAnchorCalculator.AnchorPx(470, 0),
            safeInsetTopPx = 128,
            statusBarHeightPx = 136,
            clearancePx = 32,
            displayHeightPx = 3200,
            pillHeightPx = 120,
        )
        assertEquals(CutoutAnchorCalculator.AnchorPx(470, 168), lifted)
    }
    @Test fun enforceSafeTouchTopPreservesUserAnchorAlreadyBelowStatusBar() {
        val kept = CutoutAnchorCalculator.enforceSafeTouchTop(
            anchor = CutoutAnchorCalculator.AnchorPx(300, 520),
            safeInsetTopPx = 128,
            statusBarHeightPx = 136,
            clearancePx = 32,
            displayHeightPx = 3200,
            pillHeightPx = 120,
        )
        assertEquals(CutoutAnchorCalculator.AnchorPx(300, 520), kept)
    }
}
