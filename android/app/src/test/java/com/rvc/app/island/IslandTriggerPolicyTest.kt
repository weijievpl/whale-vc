package com.rvc.app.island

import org.junit.Assert.*
import org.junit.Test

class IslandTriggerPolicyTest {
    @Test fun touchOnlyAcceptsTouchAndRejectsVolumeKey() {
        assertTrue(IslandTriggerPolicy.acceptsTouch(IslandTriggerMode.TOUCH_ONLY))
        assertFalse(IslandTriggerPolicy.acceptsVolumeKey(IslandTriggerMode.TOUCH_ONLY))
    }
    @Test fun volumeOnlyAcceptsVolumeAndRejectsTouch() {
        assertFalse(IslandTriggerPolicy.acceptsTouch(IslandTriggerMode.VOLUME_KEY_ONLY))
        assertTrue(IslandTriggerPolicy.acceptsVolumeKey(IslandTriggerMode.VOLUME_KEY_ONLY))
    }
    @Test fun hybridAcceptsBothTriggerSources() {
        assertTrue(IslandTriggerPolicy.acceptsTouch(IslandTriggerMode.HYBRID))
        assertTrue(IslandTriggerPolicy.acceptsVolumeKey(IslandTriggerMode.HYBRID))
    }
    @Test fun volumeOnlyCollapsedOverlayShowsMicroDotUntilHardwareExpand() {
        assertTrue(IslandTriggerPolicy.shouldShowVisibleOverlay(true, true, IslandTriggerMode.VOLUME_KEY_ONLY))
        assertTrue(IslandTriggerPolicy.shouldShowVisibleOverlay(true, true, IslandTriggerMode.VOLUME_KEY_ONLY, expanded=true))
        assertTrue(IslandTriggerPolicy.isMicroDot(IslandTriggerMode.VOLUME_KEY_ONLY))
        assertEquals(IslandPresence.CAPSULE, IslandPresencePolicy.target(true, true, IslandTriggerMode.VOLUME_KEY_ONLY, expanded = false, autoHideInApp = true, inApp = false))
        assertEquals(IslandPresence.PANEL, IslandPresencePolicy.target(true, true, IslandTriggerMode.VOLUME_KEY_ONLY, expanded = true, autoHideInApp = true, inApp = false))
    }
    @Test fun overlayNeverShowsWithoutPermissionInAnyMode() {
        for(mode in IslandTriggerMode.entries) {
            assertFalse(IslandTriggerPolicy.shouldShowVisibleOverlay(true,false,mode,expanded=true))
            assertFalse(IslandTriggerPolicy.permissionGrantAllowsEnable(true,false))
        }
    }
    @Test fun disabledOverlayNeverShowsEvenWhenAuthorized() {
        for(mode in IslandTriggerMode.entries) assertFalse(IslandTriggerPolicy.shouldShowVisibleOverlay(false,true,mode,expanded=true))
    }
    @Test fun preferenceModeRoundTripsAllThreeValues() {
        for(mode in IslandTriggerMode.entries) assertEquals(mode,IslandTriggerMode.fromStorage(mode.storageValue))
    }
    @Test fun unknownStoredModeFallsBackToHybrid() = assertEquals(IslandTriggerMode.HYBRID,IslandTriggerMode.fromStorage("unknown"))
    @Test fun failedPermissionRequestDoesNotChangePermissionState() {
        assertFalse(IslandTriggerPolicy.permissionGrantAllowsEnable(false,true))
        assertFalse(IslandTriggerPolicy.permissionGrantAllowsEnable(true,false))
        assertTrue(IslandTriggerPolicy.permissionGrantAllowsEnable(true,true))
    }
    @Test fun nonRootShizukuAlwaysResolvesToTouchOnlyWhileRootPreservesRequestedMode() {
        for (mode in IslandTriggerMode.entries) {
            assertEquals(IslandTriggerMode.TOUCH_ONLY, IslandTriggerPolicy.effectiveModeForRoute(mode, rootAvailable = false))
            assertEquals(mode, IslandTriggerPolicy.effectiveModeForRoute(mode, rootAvailable = true))
        }
    }
    @Test fun effectiveModeForChannelAllowsVolumeModesWhenShizukuOrRootChannelEnabled() {
        for (mode in IslandTriggerMode.entries) {
            assertEquals(IslandTriggerMode.TOUCH_ONLY, IslandTriggerPolicy.effectiveModeForChannel(mode, volumeKeyEnabled = false))
            assertEquals(mode, IslandTriggerPolicy.effectiveModeForChannel(mode, volumeKeyEnabled = true))
        }
    }
}
