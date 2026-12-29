/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import com.rvc.app.nativeengine.HostNativeBuild
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 专业参数里的每一根滑杆、每一个开关：真的拨一遍，看改到的是不是自己那一项。 */
class RackKnobsTest {
    private val rack = RackPreset.HALL.on(EchidnaRack.Params(gateOn = true, gateThresholdDb = -44f)).copy(reverbWetPercent = 8f).split()

    private val knobs = with(RackKnobs) {
        listOf(MIC_LOW_CUT, GATE, HIGHPASS, SOFTEN_HZ, SOFTEN_AT, SOFTEN_MOST, SQUEEZE_AT, SQUEEZE_RATIO, SQUEEZE_ATTACK, SQUEEZE_RELEASE, SQUEEZE_LIFT, ROOM) +
            (0..4).flatMap { listOf(bandHz(it), bandGain(it), bandQ(it)) }
    }

    @Test fun everyKnobMovesOnlyItsOwnNumber() {
        val start = knobs.map { it.read(rack) }
        for ((i, knob) in knobs.withIndex()) {
            val wanted = knob.range.start + (knob.range.endInclusive - knob.range.start) * 0.3f
            val moved = knob.set(rack, wanted)
            val now = knobs.map { it.read(moved) }
            assertTrue("${knob.label} 第 $i 根动了", now[i] != start[i])
            assertTrue("${knob.label} 对齐到一格", abs(now[i] - wanted) <= if (knob.unit == " Hz") 25f else knob.step)
            assertEquals("${knob.label} 第 $i 根没带动别的", start.filterIndexed { at, _ -> at != i }, now.filterIndexed { at, _ -> at != i })
        }
    }

    /** 拨到头的参数后级都收：不会出现「拨了却没用上」。 */
    @Test fun bothEndsOfEveryKnobAreAccepted() {
        HostNativeBuild.load()
        RackStage.open(48_000, 960)!!.use { stage ->
            for (knob in knobs) for (wanted in listOf(-1e6f, 1e6f)) {
                val p = knob.set(rack, wanted)
                assertTrue("${knob.label} ${knob.read(p)}", knob.read(p) in knob.range)
                assertTrue("${knob.label} ${knob.read(p)} 后级不收", stage.publish(p, 1))
            }
            assertEquals("不是数就当没说", rack, knobs.fold(rack) { p, knob -> knob.set(knob.set(p, Float.NaN), Float.POSITIVE_INFINITY) })
        }
    }

    @Test fun switchesAndGroupResetsStayInTheirLane() {
        assertEquals("关掉高通，麦克风那头照旧", rack.captureHz, RackKnobs.highpass(rack, false).captureHz, 0f)
        assertEquals(0f, RackKnobs.highpass(rack, false).postHz, 0f)
        assertEquals("再打开还是原来那个数", rack, RackKnobs.highpass(RackKnobs.highpass(rack, false), true))
        val low = EchidnaRack.Params(highpassOn = true, highpassHz = 45f)
        assertEquals("原来只在麦克风那头：打开变声后的这个，从最低一格起", 61f, RackKnobs.highpass(low, true).postHz, 0f)
        assertEquals("麦克风那头不受影响", 45f, RackKnobs.highpass(low, true).captureHz, 0f)
        assertEquals(0f to rack.postHz, RackKnobs.micLowCut(rack, false).let { it.captureHz to it.postHz })
        assertEquals(60f to rack.postHz, RackKnobs.micLowCut(RackKnobs.micLowCut(rack, false), true).let { it.captureHz to it.postHz })

        val plain = EchidnaRack.Params()
        val resets = listOf(RackKnobs::plainCut, RackKnobs::plainTone, RackKnobs::plainSoften, RackKnobs::plainSqueeze, RackKnobs::plainRoom)
        val all = resets.fold(rack) { p, reset -> reset(p) }
        assertEquals(
            "五组都复位：数回到出厂的，开关和收麦那头不动",
            rack.copy(
                highpassHz = plain.highpassHz, eqHz = plain.eqHz, eqGains = plain.eqGains, eqQ = plain.eqQ, deesserHz = plain.deesserHz,
                deesserThresholdDb = plain.deesserThresholdDb, deesserMaxCutDb = plain.deesserMaxCutDb, compThresholdDb = plain.compThresholdDb,
                compRatio = plain.compRatio, compMakeupDb = plain.compMakeupDb, compAttackMs = plain.compAttackMs, compReleaseMs = plain.compReleaseMs,
                reverbWetPercent = plain.reverbWetPercent,
            ),
            all,
        )
        assertEquals("各管各的，一组只动自己那几项", 5, resets.map { it(rack) }.toSet().size)
    }

    @Test fun numbersReadTheSameEverywhere() {
        assertEquals("+2.5 dB", RackKnobs.bandGain(0).text(2.5f))
        assertEquals("-2.5 dB", RackKnobs.bandGain(0).text(-2.5f))
        assertEquals("0.90", RackKnobs.bandQ(0).text(0.9f))
        assertEquals("145 ms", RackKnobs.SQUEEZE_RELEASE.text(145f))
        assertEquals("2.3:1", RackKnobs.SQUEEZE_RATIO.text(2.3f))
        assertEquals("-28.5 dB", RackKnobs.SOFTEN_AT.text(-28.5f))
    }

    @Test fun typedNumbersAreForgivingButNeverGuessed() {
        val good = mapOf("12" to 12f, " -3.5 " to -3.5f, "+4" to 4f, "３．５" to 3.5f, "－２，５" to -2.5f, "2。5" to 2.5f, "−6" to -6f, ".5" to .5f, "7." to 7f, "0" to 0f)
        for ((text, value) in good) assertEquals(text, value, typedNumber(text)!!, 0f)
        for (bad in listOf("", " ", "-", ".", "1.2.3", "3 dB", "1e5", "NaN", "Infinity", "0x10", "--3", "五")) assertNull(bad, typedNumber(bad))
        assertNull("大到不是数", typedNumber("9".repeat(60)))
        assertEquals("超出范围的收进来", 160f, RackKnobs.HIGHPASS.set(rack, typedNumber("999")!!).highpassHz, 0f)
    }
}
