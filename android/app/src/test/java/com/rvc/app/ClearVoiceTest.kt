/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.EchidnaRackPresets.Id
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-198：「自然清亮（去闷）」一键开关：开了生效、关了把用户自己的机架原样放回去。 */
class ClearVoiceTest {
    /** 每一项都和默认值不一样，漏存一项就会露馅。 */
    private val mine = EchidnaRack.Params(
        masterEnabled = true, gateOn = true, gateThresholdDb = -47.5f, gateReleaseMs = 260f,
        eqOn = true, eqGains = listOf(1.1f, -0.7f, 0.3f, 2.2f, -3.9f),
        compOn = true, compThresholdDb = -19f, compRatio = 4.4f, compMakeupDb = 0.6f,
        highpassOn = false, highpassHz = 133f, reverbOn = true, reverbWetPercent = 21f,
        deesserOn = true, deesserThresholdDb = -36.5f,
    )

    @Test fun turningItOffPutsTheUsersOwnRackBackExactly() {
        for (before in listOf(mine, mine.copy(masterEnabled = false), EchidnaRack.Params(masterEnabled = false))) {
            val kept = ClearVoice.encode(before)
            val on = ClearVoice.turnedOn()
            assertTrue(ClearVoice.isOn(on))
            assertFalse(ClearVoice.isOn(before))
            assertEquals(before, ClearVoice.turnedOff(on, kept))
        }
    }

    /** 机架关着时参数正好和预设一样，不算打开；动过一根滑杆也不算。 */
    @Test fun itIsOnOnlyWhileTheRackReallySoundsLikeIt() {
        val on = ClearVoice.turnedOn()
        assertFalse(ClearVoice.isOn(on.copy(masterEnabled = false)))
        assertFalse(ClearVoice.isOn(on.copy(eqGains = on.eqGains.toMutableList().also { it[4] = 3f })))
        assertFalse(ClearVoice.isOn(on.copy(gateOn = true)))
        assertEquals("和场景预设认的是同一款", Id.CLEAR, EchidnaRackPresets.activeId(on))
    }

    @Test fun withNothingKeptItOnlySwitchesTheRackOff() {
        val on = ClearVoice.turnedOn()
        val whole = ClearVoice.encode(mine)
        val broken = listOf(null, "", "{}", "不是 JSON", whole.replace("\"hpfHz\"", "\"x\""), whole.replace("-47.5", "\"很小\""), whole.replace("[1.1", "[7,1.1"))
        for (kept in broken) {
            assertNull("$kept", ClearVoice.decode(kept))
            assertEquals(on.copy(masterEnabled = false), ClearVoice.turnedOff(on, kept))
        }
    }

    @Test fun thePresetIsGentleAndNeverTouchesWhatGoesIntoTheModel() {
        val preset = ClearVoice.preset
        assertTrue(EchidnaRackPresets.validate(preset))
        assertNull("只动机架，不动音调和音色度", preset.voice)
        assertEquals(RackGuidePolicy.Apply.RACK_ONLY, RackGuidePolicy.applyFor(preset))
        assertTrue("每一段都在 3 dB 以内", preset.params.eqGains.all { it in -3f..3f })
        // 前级的配置里只有高通和噪声门会起作用，其余几项写着数但都是关的。
        val plain = EchidnaRack.Params()
        val on = ClearVoice.turnedOn().copy(
            eqGains = plain.eqGains, compThresholdDb = plain.compThresholdDb, compRatio = plain.compRatio,
            compMakeupDb = plain.compMakeupDb, deesserThresholdDb = plain.deesserThresholdDb,
        )
        assertEquals("麦克风那一级和没开时一样", plain.toPreJson(), on.toPreJson())
        assertEquals("和别的预设都分得开", 1, EchidnaRackPresets.all.count { EchidnaRackPresets.matches(it, preset.params) })
    }
}
