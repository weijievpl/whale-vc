package com.rvc.app

import com.rvc.app.island.IslandCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhaleCommandCoordinatorTest {
    @Test fun offToggleEngineRequestsRunning() = assertEquals(EngineMode.RUNNING, EngineModePolicy.targetFor(IslandCommand.ToggleEngine, EngineMode.OFF))
    @Test fun previewToggleEngineRequestsOff() = assertEquals(EngineMode.OFF, EngineModePolicy.targetFor(IslandCommand.ToggleEngine, EngineMode.PREVIEW))
    @Test fun explicitStopAlwaysRequestsOff() = assertEquals(EngineMode.OFF, EngineModePolicy.targetFor(IslandCommand.StopEngine, EngineMode.BYPASS))
    @Test fun injectingToggleEngineRequestsOff() = assertEquals(EngineMode.OFF, EngineModePolicy.targetFor(IslandCommand.ToggleEngine, EngineMode.INJECTING))
    @Test fun bypassToggleEngineRequestsRunning() = assertEquals(EngineMode.RUNNING, EngineModePolicy.targetFor(IslandCommand.ToggleEngine, EngineMode.BYPASS))
    @Test fun offToggleBypassRequestsBypass() = assertEquals(EngineMode.BYPASS, EngineModePolicy.targetFor(IslandCommand.ToggleBypass, EngineMode.OFF))
    @Test fun bypassToggleBypassRequestsRunning() = assertEquals(EngineMode.RUNNING, EngineModePolicy.targetFor(IslandCommand.ToggleBypass, EngineMode.BYPASS))
    @Test fun visualCommandsDoNotChangeEngineTarget() = assertEquals(null, EngineModePolicy.targetFor(IslandCommand.ToggleExpand, EngineMode.OFF))
    @Test fun offProjectionIsNotRunning() {
        assertEquals(EngineMode.OFF, EngineModePolicy.project(false, false, false))
    }
    @Test fun previewProjectionHasNoInjection() {
        assertEquals(EngineMode.PREVIEW, EngineModePolicy.project(true, false, false))
    }
    @Test fun injectingProjectionWinsOverPreview() {
        assertEquals(EngineMode.INJECTING, EngineModePolicy.project(true, true, false))
    }
    @Test fun bypassProjectionWinsOverRuntimeFlags() {
        assertEquals(EngineMode.INJECTING, EngineModePolicy.project(true, true, true))
        assertEquals(EngineMode.PREVIEW, EngineModePolicy.project(true, false, true))
        assertEquals(EngineMode.BYPASS, EngineModePolicy.project(false, false, true))
    }
    @Test fun earbackAndVoiceCommandsAreNotEngineTransitions() {
        assertFalse(EngineModePolicy.targetFor(IslandCommand.SetEarbackEnabled(true), EngineMode.INJECTING) != null)
        assertTrue(EngineModePolicy.targetFor(IslandCommand.SelectVoice("role"), EngineMode.INJECTING) == null)
    }
}
