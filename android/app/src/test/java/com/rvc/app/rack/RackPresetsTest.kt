/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import com.rvc.app.EchidnaRackPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-205 R01：六套出厂数值。频响和压缩量由 C++ 自测对着规格的核算结果量。 */
class RackPresetsTest {
    private val mine = EchidnaRack.Params(
        gateOn = true, gateThresholdDb = -41f, gateReleaseMs = 210f, highpassOn = false, highpassHz = 95f, reverbOn = true, reverbWetPercent = 33f,
    )

    @Test fun everyPresetStaysInsideTheKnobsAndTheBudget() {
        assertEquals(listOf("clear", "near", "radio", "game", "live", "hall"), RackPreset.entries.map { it.id })
        val centres = listOf(50f..220f, 180f..650f, 600f..1_800f, 1_600f..5_000f, 4_500f..14_000f)
        for (preset in RackPreset.entries) {
            val p = preset.on(mine)
            assertTrue(preset.id, p.eqHz.zip(centres).all { (hz, range) -> hz in range })
            assertTrue("相邻两段分得开", p.eqHz.zipWithNext().all { (a, b) -> b / a >= 1.12f })
            assertTrue(p.eqGains.all { it in -6f..6f } && p.eqQ.all { it in 0.4f..3f })
            assertTrue(p.postHz == 0f || p.postHz in 61f..160f)
            assertTrue(p.deesserHz in 4_000f..9_500f && p.deesserThresholdDb in -45f..-15f && p.deesserMaxCutDb in 0f..10f)
            assertTrue(p.compThresholdDb in -40f..-10f && p.compRatio in 1f..5f && p.compMakeupDb in 0f..4f)
            assertTrue(p.compAttackMs in 1f..40f && p.compReleaseMs in 40f..400f)
            assertTrue(!p.reverbOn || p.reverbWetPercent in 1f..20f)
            assertTrue("${preset.id} 最多放大 ${RackHeadroom.linear(p)} 倍", RackHeadroom.linear(p) <= preset.maxLinearGain && preset.maxLinearGain <= 2f)
            assertEquals("出厂的不用再让余量", 0f, RackHeadroom.reservedDb(p), 0f)
        }
        // 规格 §1.2 的核算结果。
        val linear = mapOf("clear" to 1.7783f, "near" to 1.6788f, "radio" to 1.8197f, "game" to 1.8408f, "live" to 1.7378f, "hall" to 1.4962f)
        for (preset in RackPreset.entries) assertEquals(preset.id, linear.getValue(preset.id), RackHeadroom.linear(preset.on(mine)), 1e-3f)
    }

    /** 预设只管变声后的声音：麦克风那一头（高通、噪声门）用户自己怎么设的就怎么留着。 */
    @Test fun thePresetsNeverTouchTheMicrophoneSide() {
        val racks = listOf(mine, mine.copy(highpassOn = true), mine.copy(highpassOn = true, highpassHz = 45f), mine.copy(captureHighpassHz = 30f), EchidnaRack.Params())
        val quiet = EchidnaRack.Params()
        /** 前级里真正起作用的几项。 */
        fun ears(p: EchidnaRack.Params) = listOf(p.captureHz, p.gateOn, p.gateThresholdDb, p.gateReleaseMs)
        for (rack in racks) for (preset in RackPreset.entries) {
            val once = preset.on(rack)
            assertEquals(ears(rack), ears(once))
            assertEquals("来回换多少次都一样", ears(rack), ears(RackPreset.HALL.on(RackPreset.RADIO.on(once))))
            assertEquals("换到同一套，结果也一样", once, preset.on(RackPreset.GAME.on(rack)).copy(highpassHz = once.highpassHz, reverbWetPercent = once.reverbWetPercent))
            assertTrue("总开关跟着打开", preset.on(rack.copy(masterEnabled = false)).masterEnabled)
        }
        assertNotEquals("对照：默认机架确实和这些不一样", ears(quiet), ears(mine))
    }

    @Test fun aRackIsRecognisedByWhatItSoundsLike() {
        for (preset in RackPreset.entries) {
            val p = preset.on(mine)
            assertEquals(preset, RackPreset.matching(p))
            assertNull("机架关着不算", RackPreset.matching(p.copy(masterEnabled = false)))
            val touched = listOf(
                p.copy(eqGains = p.eqGains.toMutableList().also { it[2] += 0.1f }), p.copy(eqHz = p.eqHz.toMutableList().also { it[4] += 1f }),
                p.copy(eqQ = p.eqQ.toMutableList().also { it[0] += 0.05f }), p.copy(compAttackMs = p.compAttackMs + 1), p.copy(compReleaseMs = p.compReleaseMs + 5),
                p.copy(deesserHz = p.deesserHz + 50), p.copy(deesserMaxCutDb = p.deesserMaxCutDb - 0.5f), p.copy(compOn = false), p.copy(highpassOn = true, highpassHz = 120f),
            )
            for (t in touched) assertNull("动过一处就是自己调的", RackPreset.matching(t))
            assertEquals("噪声门是麦克风那头的，不影响认", preset, RackPreset.matching(p.copy(gateOn = false)))
        }
        assertEquals("v0.9.10 打开的「去闷」就是这一套", RackPreset.CLEAR, RackPreset.matching(EchidnaRackPresets.all.first { it.id == EchidnaRackPresets.Id.CLEAR }.params))
        for (scene in EchidnaRackPresets.scenes) assertNull(scene.title, RackPreset.matching(scene.params))
        assertEquals(RackPreset.NEAR, RackPreset.byId("near"))
        assertNull(RackPreset.byId("nope"))
    }

    @Test fun handMadeBoostsAreCountedOnlyWhereTheyApply() {
        val p = EchidnaRack.Params(eqOn = true, eqGains = listOf(3f, -6f, 2f, 0f, 4f), compOn = true, compMakeupDb = 1.5f)
        assertEquals(10.5f, RackHeadroom.boostDb(p), 1e-5f)
        assertEquals("多出来的 4.5 dB 自动让掉", 4.5f, RackHeadroom.reservedDb(p), 1e-5f)
        assertEquals("均衡关着，那几段不算", 0f, RackHeadroom.reservedDb(p.copy(eqOn = false)), 0f)
        assertEquals(9f, RackHeadroom.boostDb(p.copy(compOn = false)), 1e-5f)
        assertEquals("往下压的补偿不抵账", 9f, RackHeadroom.boostDb(p.copy(compMakeupDb = -3f)), 1e-5f)
    }
}
