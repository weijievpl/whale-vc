/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import com.rvc.app.LibraryPreviewPolicy.Action
import com.rvc.app.LibraryPreviewPolicy.Icon
import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryPreviewPolicyTest {
    @Test fun runningCurrentRoleStops() {
        assertEquals(Action.STOP, LibraryPreviewPolicy.decide("a", "a", running = true))
        assertEquals(Icon.STOP, LibraryPreviewPolicy.icon("a", "a", running = true))
    }

    @Test fun runningOtherRoleHotSwapsAndKeepsRunning() {
        assertEquals(Action.SWITCH, LibraryPreviewPolicy.decide("b", "a", running = true))
        assertEquals(Icon.PLAY, LibraryPreviewPolicy.icon("b", "a", running = true))
    }

    @Test fun idleCurrentRoleStarts() {
        assertEquals(Action.START, LibraryPreviewPolicy.decide("a", "a", running = false))
        assertEquals(Icon.PLAY, LibraryPreviewPolicy.icon("a", "a", running = false))
    }

    @Test fun idleOtherRoleSwitchesThenStarts() {
        assertEquals(Action.SWITCH_AND_START, LibraryPreviewPolicy.decide("b", "a", running = false))
    }

    @Test fun noCurrentRoleNeverShowsStop() {
        assertEquals(Icon.PLAY, LibraryPreviewPolicy.icon("a", null, running = true))
        assertEquals(Action.SWITCH, LibraryPreviewPolicy.decide("a", null, running = true))
        assertEquals(Action.SWITCH_AND_START, LibraryPreviewPolicy.decide("a", null, running = false))
    }

    @Test fun exactlyOneCardShowsStopWhileRunning() {
        val ids = listOf("a", "b", "c")
        val stops = ids.count { LibraryPreviewPolicy.icon(it, "b", running = true) == Icon.STOP }
        assertEquals(1, stops)
        assertEquals(0, ids.count { LibraryPreviewPolicy.icon(it, "b", running = false) == Icon.STOP })
    }
}
