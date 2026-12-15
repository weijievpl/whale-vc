package com.rvc.app.island

import org.junit.Assert.*
import org.junit.Test

class IslandWindowPolicyTest {
    @Test fun collapsedPlacementUsesSavedAnchorWithWrapContent() {
        val anchor=CutoutAnchorCalculator.AnchorPx(412,27)
        assertEquals(IslandWindowPolicy.Placement(IslandWindowPolicy.Width.WRAP_CONTENT,412,27),IslandWindowPolicy.forExpanded(false,anchor))
    }
    @Test fun expandedPlacementIsFullWidthAtTopStartAndDoesNotMutateAnchor() {
        val saved=CutoutAnchorCalculator.AnchorPx(412,27)
        val expanded=IslandWindowPolicy.forExpanded(true,saved)
        assertEquals(IslandWindowPolicy.Placement(IslandWindowPolicy.Width.MATCH_PARENT,0,27),expanded)
        assertEquals(CutoutAnchorCalculator.AnchorPx(412,27),saved)
    }
    @Test fun collapseRestoresExactCollapsedAnchorAfterExpansion() {
        val original=CutoutAnchorCalculator.AnchorPx(301,19)
        val expand=IslandWindowPolicy.forExpanded(true,original)
        assertEquals(IslandWindowPolicy.Placement(IslandWindowPolicy.Width.MATCH_PARENT,0,19),expand)
        assertEquals(original,run { IslandWindowPolicy.forExpanded(false,original).let { CutoutAnchorCalculator.AnchorPx(it.x,it.y) } })
    }
    @Test fun volumeOnlyCollapsedIsEightDpMicroDotAndRemainsTouchable() {
        val anchor=CutoutAnchorCalculator.AnchorPx(410,72)
        val collapsed=IslandWindowPolicy.forMode(false,IslandTriggerMode.VOLUME_KEY_ONLY,anchor)
        assertEquals(anchor.x,collapsed.x);assertEquals(anchor.y,collapsed.y)
         assertTrue(collapsed.microDot);assertFalse(collapsed.notTouchable)
        val expanded=IslandWindowPolicy.forMode(true,IslandTriggerMode.VOLUME_KEY_ONLY,anchor)
        assertFalse(expanded.microDot);assertFalse(expanded.notTouchable)
        assertEquals(IslandWindowPolicy.Width.MATCH_PARENT,expanded.width)
    }

    @Test fun expandedWindowFillsAnyDisplayAtOrNarrowerThan420Dp() {
        val phone = IslandWindowPolicy.forMode(true, IslandTriggerMode.HYBRID, CutoutAnchorCalculator.AnchorPx(0,6), displayWidthPx=400, density=1f)
        assertEquals(IslandWindowPolicy.Width.MATCH_PARENT, phone.width)
        assertEquals(0, phone.x)
        assertEquals(400, phone.explicitWidthPx)
    }

    @Test fun expandedWindowCapsAt420DpAndCentersOnWideTabletOrLandscape() {
        val tablet = IslandWindowPolicy.forMode(true, IslandTriggerMode.HYBRID, CutoutAnchorCalculator.AnchorPx(0,6), displayWidthPx=1200, density=2f)
        assertEquals(IslandWindowPolicy.Width.FIXED, tablet.width)
        assertEquals(840, tablet.explicitWidthPx)
        assertEquals(180, tablet.x)
        val landscape = IslandWindowPolicy.forMode(true, IslandTriggerMode.TOUCH_ONLY, CutoutAnchorCalculator.AnchorPx(0,8), displayWidthPx=2400, density=3f)
        assertEquals(1260, landscape.explicitWidthPx)
        assertEquals(570, landscape.x)
    }

    @Test fun expandedCardWidthNeverExceedsDisplay() {
        for (width in listOf(1, 120, 400, 800, 1800)) {
            val placement=IslandWindowPolicy.forMode(true,IslandTriggerMode.HYBRID,CutoutAnchorCalculator.AnchorPx(0,0),width,2f)
            assertTrue(placement.explicitWidthPx!! <= width)
            assertTrue(placement.x >= 0)
            assertTrue(placement.x + placement.explicitWidthPx <= width)
        }
    }
    @Test fun touchAndHybridCollapsedModesRemainTouchableAndNotMicroDots() {
        for(mode in listOf(IslandTriggerMode.TOUCH_ONLY,IslandTriggerMode.HYBRID)) {
            val placement=IslandWindowPolicy.forMode(false,mode,CutoutAnchorCalculator.AnchorPx(1,6))
            assertFalse(placement.microDot);assertFalse(placement.notTouchable)
        }
    }

    @Test fun expandedSafeTopFallsBackToDimenAndFloorWhenServiceInsetsAreZero() {
        // Service context on Android 14–17 may return 0 insets and null cutout.
        val withDimen = IslandWindowPolicy.expandedSafeTopPx(cutoutTopPx = 0, insetStatusBarPx = 0, dimenStatusBarPx = 128, density = 3f)
        assertEquals(128 + 24, withDimen)
        val allZero = IslandWindowPolicy.expandedSafeTopPx(cutoutTopPx = 0, insetStatusBarPx = 0, dimenStatusBarPx = 0, density = 3f)
        assertEquals(108 + 24, allZero)
    }

    @Test fun expandedSafeTopHonorsLargerCutoutOrStatusBarInset() {
        val top = IslandWindowPolicy.expandedSafeTopPx(cutoutTopPx = 150, insetStatusBarPx = 120, dimenStatusBarPx = 110, density = 3.5f)
        assertEquals(150 + 28, top)
    }

    @Test fun expandedFlagsOmitNoLimitsWhileCollapsedRetainsCutoutPlacement() {
        val expandedFlags = IslandWindowPolicy.islandFlags(expanded = true, mode = IslandTriggerMode.HYBRID)
        val collapsedFlags = IslandWindowPolicy.islandFlags(expanded = false, mode = IslandTriggerMode.HYBRID)
        val noLimits = android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val watchOutside = android.view.WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        assertEquals(0, expandedFlags and noLimits)
        assertNotEquals(0, expandedFlags and watchOutside)
        assertNotEquals(0, collapsedFlags and noLimits)
    }
}
