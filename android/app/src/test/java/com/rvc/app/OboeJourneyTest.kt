/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.AudioTimelineTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-215：Oboe 想用、试了、选中、在用是四件事，没用上要说得出卡在哪。 */
class OboeJourneyTest {
    private fun asked(on: Boolean = true, api: Int = 35, aec: Boolean = true) = OboeJourney().apply {
        asked(on, OboeOutputPolicy.refusalBefore(on, api, aec))
    }

    @Test fun theFirstUnmetConditionIsTheReason() {
        assertEquals(OboeStop.PREF_OFF, OboeOutputPolicy.refusalBefore(userEnabled = false, apiLevel = 20, aecAvailable = false))
        assertEquals(OboeStop.API, OboeOutputPolicy.refusalBefore(userEnabled = true, apiLevel = 25, aecAvailable = false))
        assertEquals(OboeStop.AEC_UNAVAILABLE, OboeOutputPolicy.refusalBefore(userEnabled = true, apiLevel = 26, aecAvailable = false))
        assertNull(OboeOutputPolicy.refusalBefore(userEnabled = true, apiLevel = 26, aecAvailable = true))
        assertEquals("库都没加载，别的都谈不上", OboeStop.BRIDGE, OboeOutputPolicy.refusalAfter(available = false, started = false, echoControlActive = false))
        assertEquals("没有回声消除就不会去启动，不能怪流没开起来", OboeStop.AEC_INACTIVE, OboeOutputPolicy.refusalAfter(available = true, started = false, echoControlActive = false))
        assertEquals(OboeStop.OPEN, OboeOutputPolicy.refusalAfter(available = true, started = false, echoControlActive = true))
        assertNull(OboeOutputPolicy.refusalAfter(available = true, started = true, echoControlActive = true))
    }

    @Test fun aSwitchThatIsOffIsNeverReportedAsTried() {
        val off = asked(on = false)
        off.started(running = false)
        assertFalse(off.requested || off.attempted || off.selected || off.active)
        assertEquals("requested=false attempted=false selected=false active=false | 原因=PREF_OFF（开关没开）", off.describe())
    }

    @Test fun wantingItIsNotTheSameAsUsingIt() {
        val refused = asked()
        assertTrue(refused.requested && refused.attempted)
        refused.tried(OboeStop.AEC_INACTIVE)
        refused.started(running = false)
        assertFalse(refused.selected || refused.active)
        assertEquals("没选中就不会有「流断了」", OboeStop.AEC_INACTIVE, refused.stop)

        val used = asked()
        used.tried(null)
        assertTrue("选中了还没出声", used.selected && !used.active)
        used.started(running = true)
        assertEquals("requested=true attempted=true selected=true active=true", used.describe())
    }

    @Test fun dyingBeforeTheFirstBeatOrWhilePlayingKeepsItsOwnReason() {
        val early = asked().apply { tried(null); started(running = false) }
        assertTrue(early.selected && !early.active)
        assertEquals(OboeStop.DISCONNECTED, early.stop)
        val short = asked().apply { tried(null); started(running = true); broke(stillRunning = true) }
        assertEquals(OboeStop.SHORT_WRITE, short.stop)
        assertTrue("换回去了，但确实选中过", short.selected && !short.active)
        val gone = asked().apply { tried(null); started(running = true); broke(stillRunning = false) }
        assertEquals(OboeStop.DISCONNECTED, gone.stop)
    }

    /** 停下以后才导出报告是常事：不能还写着正在出声，也不能把正常停下写成断了。 */
    @Test fun aNormalStopIsNeitherStillPlayingNorAFailure() {
        val done = asked().apply { tried(null); started(running = true); ended() }
        assertTrue(done.selected && !done.active)
        assertNull(done.stop)
        assertEquals("requested=true attempted=true selected=true active=false | 一直用到变声停下", done.describe())
        val broken = asked().apply { tried(null); started(running = true); broke(stillRunning = true); ended() }
        assertEquals("坏过的还是写坏的原因", OboeStop.SHORT_WRITE, broken.stop)
        assertFalse(broken.describe().contains("一直用到"))
    }

    @Test fun theReportShowsAllFourSteps() {
        val telemetry = AudioTimelineTelemetry(capacity = 4)
        telemetry.beginSession(AudioTimelineTelemetry.SessionMeta(deviceModel = "x", oboeRequested = true))
        val path = asked().apply { tried(OboeStop.OPEN) }
        telemetry.updateOboePath(path::describe)
        val md = telemetry.formatMarkdownReport()
        assertTrue(md, md.contains("- Oboe 四步: requested=true attempted=true selected=false active=false | 原因=OPEN（"))
    }
}
