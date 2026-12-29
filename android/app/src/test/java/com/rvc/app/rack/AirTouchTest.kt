/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import com.rvc.app.RackWords
import com.rvc.app.nativeengine.HostNativeBuild
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-205：「空气感」三档。 */
class AirTouchTest {
    private val plain = EchidnaRack.Params(masterEnabled = false)
    private val racks = RackPreset.entries.map { it.on(plain) } + plain +
        EchidnaRack.Params(eqOn = true, eqGains = listOf(6f, 6f, 6f, 6f, 6f), compOn = true, compMakeupDb = 4f)

    /** 走出货的 C++ 后级，后半秒的音量变化。 */
    private fun gainDb(p: EchidnaRack.Params, hz: Double, amp: Float): Double = RackStage.open(48_000, 960)!!.use { stage ->
        assertTrue(stage.publish(p, 1))
        val dry = FloatArray(48_000) { (amp * sin(2 * PI * hz * it / 48_000)).toFloat() }
        val out = dry.copyOf()
        val chunk = FloatArray(960)
        for (at in out.indices step 960) {
            out.copyInto(chunk, 0, at, at + 960)
            stage.process(chunk, 960, 1, at.toLong())
            chunk.copyInto(out, at)
        }
        fun rms(x: FloatArray) = sqrt((24_000 until 48_000).sumOf { x[it].toDouble() * x[it] } / 24_000)
        20 * log10(rms(out) / rms(dry))
    }

    /** 小声的气声真的提起来；「嘶」「呲」这种响的，开到最通透也不比原来更响。 */
    @Test fun softAirComesUpAndLoudHissDoesNot() {
        HostNativeBuild.load()
        val soft = AirTouch.entries.map { gainDb(it.on(plain), 10_000.0, 0.003f) }
        assertTrue("$soft", soft[0] < -1.5 && soft[1] > 2 && soft[2] > soft[1] + 0.8)
        for (preset in RackPreset.entries) for (air in AirTouch.entries) for (hz in listOf(6_000.0, 8_000.0, 10_000.0)) {
            // 只看空气感动的这两样：压缩和补偿先关掉。
            val p = air.on(preset.on(plain)).let { it.copy(compOn = false, highpassOn = false, reverbOn = false, eqGains = List(5) { i -> if (i == 4) it.eqGains[4] else 0f }) }
            val loud = gainDb(p, hz, 0.25f)
            assertTrue("${preset.title} + ${air.title}，$hz Hz：$loud dB", loud < 0.0)
        }
        assertEquals("说话的主要频段不受影响", 0.0, gainDb(AirTouch.OPEN.on(plain), 400.0, 0.05f), 0.15)
    }

    @Test fun onlyTheTopBandAndTheDeesserMove() {
        for (rack in racks) for (air in AirTouch.entries) {
            val on = air.on(rack)
            val before = rack.split()
            assertTrue(on.masterEnabled && on.eqOn && on.deesserOn)
            assertEquals(
                before.copy(
                    masterEnabled = true, eqOn = true, eqHz = before.eqHz.take(4) + on.eqHz[4], eqQ = before.eqQ.take(4) + on.eqQ[4],
                    eqGains = (if (before.eqOn) before.eqGains.take(4) else List(4) { 0f }) + on.eqGains[4],
                    deesserOn = true, deesserThresholdDb = on.deesserThresholdDb, deesserMaxCutDb = on.deesserMaxCutDb,
                ),
                on,
            )
            assertTrue("在 8–14 kHz 里", on.eqHz[4] in 8_000f..14_000f && on.eqHz[4] in EqLimits.HZ[4])
        }
    }

    @Test fun itNeverPushesPastTheHeadroom() {
        for (rack in racks) for (air in AirTouch.entries) {
            val before = RackHeadroom.boostDb(rack.copy(eqGains = rack.eqGains.take(4) + 0f))
            val after = RackHeadroom.boostDb(air.on(rack))
            assertTrue("$before → $after", after <= maxOf(before, RackHeadroom.FREE_DB) + 1e-3f)
        }
        val gains = AirTouch.entries.map { it.on(plain).eqGains[4] }
        assertEquals("有余量就提满", listOf(-2f, 2.5f, 4f), gains)
        for (preset in RackPreset.entries) {
            val (dry, soft, open) = AirTouch.entries.map { it.on(preset.on(plain)).eqGains[4] }
            assertTrue("${preset.title}：$dry $soft $open，三档听得出不同", dry < 0f && soft >= 0.8f && open >= soft + 0.5f)
        }
        val full = racks.last()
        assertEquals("本来就满了，一点都不再加", 0f, AirTouch.OPEN.on(full).eqGains[4], 0f)
    }

    @Test fun theSameTierSoundsTheSameHoweverYouGotThere() {
        for (rack in racks) for (air in AirTouch.entries) {
            val once = air.on(rack)
            assertEquals(once, air.on(once))
            for (other in AirTouch.entries) assertEquals("从「${other.title}」换过来", once, air.on(other.on(rack)))
            if (rack !== racks.last()) assertEquals(air, AirTouch.of(once))
        }
        for (rack in racks.dropLast(1)) assertNull("没选过就不亮", AirTouch.of(rack))
        val moved = AirTouch.SOFT.on(plain)
        assertNull("动过一处就是自己调的", AirTouch.of(EqLimits.set(moved, 4, gainDb = moved.eqGains[4] + 0.1f)))
        assertNull(AirTouch.of(moved.copy(masterEnabled = false)))
    }

    @Test fun aPresetWithAirKeepsItsName() {
        for (preset in RackPreset.entries) for (air in AirTouch.entries) {
            val on = air.on(preset.on(plain))
            assertEquals("${preset.title} + ${air.title}", RackWords.nameOf(on))
            assertEquals("换一套预设，空气感回到那一套自己的", preset.on(plain), preset.on(on).copy(masterEnabled = true))
            assertTrue(abs(on.eqGains[4]) <= EqLimits.GAIN_DB)
        }
    }
}
