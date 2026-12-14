package com.rvc.app.island

import org.junit.Assert.*
import org.junit.Test

class IslandServiceLifecyclePolicyTest {
    @Test fun modeValuesPersistAndRecoverAcrossServiceRecreation() {
        for(mode in IslandTriggerMode.entries) assertEquals(mode,IslandTriggerMode.fromStorage(mode.storageValue))
    }
    @Test fun legacyOrUnknownPreferenceFallsBackToHybrid() {
        assertEquals(IslandTriggerMode.HYBRID,IslandTriggerMode.fromStorage(null))
        assertEquals(IslandTriggerMode.HYBRID,IslandTriggerMode.fromStorage("not-a-mode"))
    }
    @Test fun onlyModesAllowedByCurrentTriggerCanToggle() {
        assertTrue(IslandTriggerPolicy.accepts(IslandTriggerMode.TOUCH_ONLY,IslandTriggerSource.TOUCH))
        assertFalse(IslandTriggerPolicy.accepts(IslandTriggerMode.TOUCH_ONLY,IslandTriggerSource.VOLUME_KEY))
        assertFalse(IslandTriggerPolicy.accepts(IslandTriggerMode.VOLUME_KEY_ONLY,IslandTriggerSource.TOUCH))
        assertTrue(IslandTriggerPolicy.accepts(IslandTriggerMode.VOLUME_KEY_ONLY,IslandTriggerSource.VOLUME_KEY))
        assertTrue(IslandTriggerPolicy.accepts(IslandTriggerMode.HYBRID,IslandTriggerSource.TOUCH))
        assertTrue(IslandTriggerPolicy.accepts(IslandTriggerMode.HYBRID,IslandTriggerSource.VOLUME_KEY))
    }
    @Test fun overlayCannotEnableUnlessPermissionIsGrantedAndRequestSucceeded() {
        assertFalse(IslandTriggerPolicy.permissionGrantAllowsEnable(true,false))
        assertFalse(IslandTriggerPolicy.permissionGrantAllowsEnable(false,true))
        assertTrue(IslandTriggerPolicy.permissionGrantAllowsEnable(true,true))
    }
    @Test fun allModesRequireOverlayPermissionBeforeShowingWindow() {
        for(mode in IslandTriggerMode.entries) {
            assertFalse(IslandTriggerPolicy.shouldShowVisibleOverlay(true,false,mode,expanded=true))
        }
    }
    @Test fun volumeOnlyKeepsVisibleUntouchableDotWhenCollapsedAndShowsPanelWhenExpanded() {
        assertTrue(IslandTriggerPolicy.shouldShowVisibleOverlay(true,true,IslandTriggerMode.VOLUME_KEY_ONLY))
        assertTrue(IslandTriggerPolicy.shouldShowVisibleOverlay(true,true,IslandTriggerMode.VOLUME_KEY_ONLY,expanded=true))
        assertFalse(IslandWindowPolicy.forMode(false,IslandTriggerMode.VOLUME_KEY_ONLY,CutoutAnchorCalculator.AnchorPx(5,6)).notTouchable)
        assertFalse(IslandWindowPolicy.forMode(true,IslandTriggerMode.VOLUME_KEY_ONLY,CutoutAnchorCalculator.AnchorPx(5,6)).notTouchable)
    }
    @Test fun touchAndHybridModesShowCollapsedPillWhenEnabled() {
        assertTrue(IslandTriggerPolicy.shouldShowVisibleOverlay(true,true,IslandTriggerMode.TOUCH_ONLY))
        assertTrue(IslandTriggerPolicy.shouldShowVisibleOverlay(true,true,IslandTriggerMode.HYBRID))
    }
    @Test fun disabledOverlayNeverShowsEvenIfAuthorizedAndExpanded() {
        assertFalse(IslandTriggerPolicy.shouldShowVisibleOverlay(false,true,IslandTriggerMode.HYBRID,expanded=true))
    }
}
