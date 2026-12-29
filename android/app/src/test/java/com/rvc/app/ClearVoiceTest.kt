/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.EchidnaRackPresets.Id
import com.rvc.app.rack.MemoryPrefs
import com.rvc.app.rack.RackDesk
import com.rvc.app.rack.RackPreset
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

    /** 还没选音色时的开关：打开前的样子记在偏好里，关掉原样放回来。 */
    @Test fun turningItOffPutsTheUsersOwnRackBackExactly() {
        for (before in listOf(mine, mine.copy(masterEnabled = false), EchidnaRack.Params(masterEnabled = false))) {
            val prefs = MemoryPrefs()
            prefs.edit().also { EchidnaRack.write(it, before) }.apply()
            val desk = RackDesk(prefs, last = null) { _, done -> done(true) }
            desk.clear(true)
            assertTrue(RackDesk.clearOn(desk.rack))
            desk.clear(true)
            desk.clear(false)
            assertEquals(before.split(), desk.rack)
            assertEquals("偏好里也是", before.split(), EchidnaRack.fromPreferences(prefs))
        }
    }

    /** 机架关着时参数正好和预设一样，不算打开；动过一根滑杆也不算。 */
    @Test fun itIsOnOnlyWhileTheRackReallySoundsLikeIt() {
        val on = RackPreset.CLEAR.on(mine)
        assertTrue(RackDesk.clearOn(on))
        assertFalse(RackDesk.clearOn(on.copy(masterEnabled = false)))
        assertFalse(RackDesk.clearOn(on.copy(eqGains = on.eqGains.toMutableList().also { it[4] = 3f })))
        assertTrue("噪声门是收麦那头的，开不开都算", RackDesk.clearOn(on.copy(gateOn = !on.gateOn)))
        assertTrue("上一版打开的也认得", RackDesk.clearOn(EchidnaRackPresets.all.first { it.id == Id.CLEAR }.params))
    }

    @Test fun aBrokenBackupIsNotHalfUsed() {
        val whole = ClearVoice.encode(mine)
        assertEquals(mine, ClearVoice.decode(whole))
        val broken = listOf(null, "", "{}", "不是 JSON", whole.replace("\"hpfHz\"", "\"x\""), whole.replace("-47.5", "\"很小\""), whole.replace("[1.1", "[7,1.1"))
        for (kept in broken) assertNull("$kept", ClearVoice.decode(kept))
    }

    @Test fun thePresetIsGentleAndNeverTouchesWhatGoesIntoTheModel() {
        val on = RackPreset.CLEAR.on(mine)
        assertTrue("每一段都在 3 dB 以内", on.eqGains.all { it in -3f..3f })
        // 前级的配置里只有高通和噪声门会起作用，其余几项写着数但都是关的。
        fun mic(p: EchidnaRack.Params) = org.json.JSONObject(p.toPreJson()).let { it.getJSONObject("gate").toString() to it.getJSONObject("highpass").toString() }
        assertEquals("收麦那一头照旧", mic(mine), mic(on))
    }
}
