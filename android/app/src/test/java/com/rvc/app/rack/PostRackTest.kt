/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-219：变声后那一级按配方的刻度取整，写不下就说写不下。 */
class PostRackTest {
    private val plain = EchidnaRack.Params()

    @Test fun halvesRoundAwayFromZeroAndNonsenseIsRefused() {
        assertEquals(listOf(29, -29, 3, -3, 0, 0), listOf(0.285f, -0.285f, 0.025f, -0.025f, 0.0049f, -0f).map { PostRack.steps(it, 100f) })
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, 1e30f)) assertNull(PostRack.steps(bad, 1f))
    }

    @Test fun onlyWhatIsHeardAfterTheVoiceCounts() {
        val quiet = plain.copy(masterEnabled = false, eqOn = true, reverbOn = true)
        assertTrue("总开关关着，什么都听不到", PostRack.of(quiet).bypass)
        val rack = RackPreset.LIVE.on(plain)
        val other = rack.copy(gateOn = true, gateThresholdDb = -20f, captureHighpassHz = 45f)
        assertEquals("麦克风那一头不算", PostRack.of(rack), PostRack.of(other))
        assertEquals("关着的写什么数都一样", PostRack.of(plain.copy(highpassOn = false)), PostRack.of(plain.copy(highpassOn = false, compRatio = 4.4f)))
    }

    @Test fun everyPresetAndTouchFitsAndComesBackTheSame() {
        for (preset in RackPreset.entries) for (air in listOf(null) + AirTouch.entries) {
            val rack = preset.on(plain).let { air?.on(it) ?: it }
            val post = PostRack.of(rack)
            assertTrue("$preset $air", post.fits())
            val mic = plain.copy(gateOn = true, gateThresholdDb = -37f, captureHighpassHz = 55f)
            val back = post.on(mic)
            assertEquals("$preset $air", post, PostRack.of(back))
            assertEquals(heard(rack.withMicOf(back)), heard(back))
            assertEquals(listOf<Any>(true, -37f, 55f), listOf(back.gateOn, back.gateThresholdDb, back.captureHz))
        }
    }

    /** 拖到贴着的两段，频率带小数，取整以后也还分得开。 */
    @Test fun bandsDraggedTogetherStillFit() {
        var tight = 0
        for (low in 1_600..1_790 step 1) {
            val hz = listOf(120f, 400f, low.toFloat() + 0.45f, (low + 0.45f) * EqLimits.APART, 8_000f)
            val post = runCatching { PostRack.of(plain.copy(eqOn = true, eqHz = hz)) }.getOrNull() ?: continue
            tight++
            assertTrue(post.fits())
        }
        assertTrue("$tight", tight > 180)
        val crossed = plain.copy(eqOn = true, eqHz = listOf(200f, 201f, 1_000f, 3_000f, 8_000f))
        assertEquals("均衡第 2 段和旁边的靠得太近，配方里写不下", (runCatching { PostRack.of(crossed) }.exceptionOrNull() as PostRackUnfit).why)
        assertFalse(PostRack(room = 21).fits())
    }
}
