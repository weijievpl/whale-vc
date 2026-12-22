package com.rvc.app.island

import org.junit.Assert.*
import org.junit.Test

class IslandHotfixPolicyTest {
    @Test fun corruptLegacyCoordinatesForceV2FirstDisplayReset() {
        for (legacyX in listOf(true, false)) for (legacyY in listOf(true, false)) {
            assertTrue(CutoutAnchorCalculator.shouldResetLegacyAnchor(false, false, legacyX, legacyY))
        }
    }
    @Test fun completeV2AnchorWinsOverAnyLegacyValues() {
        assertFalse(CutoutAnchorCalculator.shouldResetLegacyAnchor(true, true, true, true))
        assertFalse(CutoutAnchorCalculator.shouldResetLegacyAnchor(true, true, false, false))
    }
    @Test fun incompleteV2AnchorAlwaysResetsInsteadOfMixingAxes() {
        assertTrue(CutoutAnchorCalculator.shouldResetLegacyAnchor(true, false, false, false))
        assertTrue(CutoutAnchorCalculator.shouldResetLegacyAnchor(false, true, true, true))
    }
    @Test fun initialCutoutXCentersTheActualPillWidthAroundHole() {
        val hole = listOf(CutoutAnchorCalculator.RectPx(440, 0, 640, 72))
        assertEquals(CutoutAnchorCalculator.AnchorPx(470, 6), CutoutAnchorCalculator.initialCollapsedAnchor(1080, 140, 72, hole, 6))
    }
    @Test fun defaultPlacementHonorsMinimumSixDpTopInsetWithoutCutout() {
        assertEquals(CutoutAnchorCalculator.AnchorPx(470, 6), CutoutAnchorCalculator.initialCollapsedAnchor(1080, 140, 0, emptyList(), 6))
    }
    @Test fun collapsedCapsuleFadesAfterFourSecondsWithoutInteraction() {
        assertEquals(1f,IslandRestingAlphaPolicy.targetAlpha(false,false,3_999L),0f)
        assertEquals(.35f,IslandRestingAlphaPolicy.targetAlpha(false,false,4_000L),0f)
        assertEquals(IslandRestingAlphaPolicy.IDLE_DELAY_MS,4_000L)
    }
    @Test fun interactionResetsIdleClockAndExpandedOrMicroDotRemainOpaque() {
        assertEquals(1f,IslandRestingAlphaPolicy.targetAlpha(false,false,0L),0f)
        assertEquals(1f,IslandRestingAlphaPolicy.targetAlpha(true,false,99_000L),0f)
        assertEquals(1f,IslandRestingAlphaPolicy.targetAlpha(false,true,99_000L),0f)
    }
    @Test fun expandedWindowRemainsTouchEnabledInVolumeOnlyMode() {
        val flags = IslandWindowPolicy.islandFlags(expanded = true, mode = IslandTriggerMode.VOLUME_KEY_ONLY)
        assertEquals(0, flags and android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
    }
}
