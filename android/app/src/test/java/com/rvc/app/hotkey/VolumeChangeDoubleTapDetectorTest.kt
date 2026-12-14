/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.hotkey

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class VolumeChangeDoubleTapDetectorTest {
    @Test
    fun doubleTapVolumeUpWithinWindowTriggersExpandAndRestoresAnchorVolume() {
        val d = VolumeChangeDoubleTapDetector()
        assertNull(d.onVolumeChanged(3, prevVolume = 8, newVolume = 9, uptimeMs = 1000L, expandKey = VolumeKeyStateMachine.Key.VOLUME_UP))
        val hit = d.onVolumeChanged(3, prevVolume = 9, newVolume = 10, uptimeMs = 1250L, expandKey = VolumeKeyStateMachine.Key.VOLUME_UP)
        assertNotNull(hit)
        assertEquals(VolumeKeyStateMachine.Command.ToggleExpand, hit!!.command)
        assertEquals(3, hit.restoreStream)
        assertEquals(8, hit.restoreVolume)
    }

    @Test
    fun doubleTapVolumeDownTriggersBypassWhenUpIsExpandKey() {
        val d = VolumeChangeDoubleTapDetector()
        assertNull(d.onVolumeChanged(3, prevVolume = 8, newVolume = 7, uptimeMs = 1000L, expandKey = VolumeKeyStateMachine.Key.VOLUME_UP))
        val hit = d.onVolumeChanged(3, prevVolume = 7, newVolume = 6, uptimeMs = 1300L, expandKey = VolumeKeyStateMachine.Key.VOLUME_UP)
        assertNotNull(hit)
        assertEquals(VolumeKeyStateMachine.Command.ToggleBypass, hit!!.command)
        assertEquals(8, hit.restoreVolume)
    }

    @Test
    fun expandKeyVolumeDownSwapsExpandAndBypassCommands() {
        val d = VolumeChangeDoubleTapDetector()
        assertNull(d.onVolumeChanged(3, prevVolume = 10, newVolume = 9, uptimeMs = 2000L, expandKey = VolumeKeyStateMachine.Key.VOLUME_DOWN))
        val hit = d.onVolumeChanged(3, prevVolume = 9, newVolume = 8, uptimeMs = 2200L, expandKey = VolumeKeyStateMachine.Key.VOLUME_DOWN)
        assertEquals(VolumeKeyStateMachine.Command.ToggleExpand, hit?.command)
        assertEquals(10, hit?.restoreVolume)
    }

    @Test
    fun selfRollbackBroadcastIsSuppressedAndDoesNotRetrigger() {
        val d = VolumeChangeDoubleTapDetector()
        assertNull(d.onVolumeChanged(3, 8, 9, 1000L, VolumeKeyStateMachine.Key.VOLUME_UP))
        val hit = d.onVolumeChanged(3, 9, 10, 1200L, VolumeKeyStateMachine.Key.VOLUME_UP)
        assertNotNull(hit)
        // System broadcasts our own rollback from 10 -> 8 right after; must be ignored cleanly.
        assertNull(d.onVolumeChanged(3, 10, 8, 1230L, VolumeKeyStateMachine.Key.VOLUME_UP))
        // Even a single down-press right after cooldown must NOT pair with the suppressed rollback.
        assertNull(d.onVolumeChanged(3, 8, 7, 1750L, VolumeKeyStateMachine.Key.VOLUME_UP))
    }

    @Test
    fun gapExceedingWindowDoesNotTriggerDoubleTap() {
        val d = VolumeChangeDoubleTapDetector()
        assertNull(d.onVolumeChanged(3, 5, 6, 1000L, VolumeKeyStateMachine.Key.VOLUME_UP))
        assertNull(d.onVolumeChanged(3, 6, 7, 1500L, VolumeKeyStateMachine.Key.VOLUME_UP))
    }

    @Test
    fun reversingDirectionResetsPendingTapAndDoesNotTrigger() {
        val d = VolumeChangeDoubleTapDetector()
        assertNull(d.onVolumeChanged(3, 5, 6, 1000L, VolumeKeyStateMachine.Key.VOLUME_UP))
        assertNull(d.onVolumeChanged(3, 6, 5, 1150L, VolumeKeyStateMachine.Key.VOLUME_UP))
        val downHit = d.onVolumeChanged(3, 5, 4, 1300L, VolumeKeyStateMachine.Key.VOLUME_UP)
        assertEquals(VolumeKeyStateMachine.Command.ToggleBypass, downHit?.command)
        assertEquals(6, downHit?.restoreVolume)
    }

    @Test
    fun unchangedOrInvalidVolumeValuesAreIgnored() {
        val d = VolumeChangeDoubleTapDetector()
        assertNull(d.onVolumeChanged(3, 8, 8, 1000L, VolumeKeyStateMachine.Key.VOLUME_UP))
        assertNull(d.onVolumeChanged(3, -1, 8, 1100L, VolumeKeyStateMachine.Key.VOLUME_UP))
        assertNull(d.onVolumeChanged(3, 8, -1, 1200L, VolumeKeyStateMachine.Key.VOLUME_UP))
    }
}
