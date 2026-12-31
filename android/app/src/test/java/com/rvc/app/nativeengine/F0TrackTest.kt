/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-217：音高核的原话只在一处对齐，D1、清浊判定、活力都从这里取。 */
class F0TrackTest {
    @Test fun framesLineUpWithTheContentFeature() {
        val track = F0Track(4)
        track.fill(floatArrayOf(1f, 2f, 3f, 4f, 5f), floatArrayOf(.1f, .2f, .3f, .4f, .5f, 9f), 5, 0.03f, core = 0)
        assertEquals("往后错一帧", listOf(2f, 3f, 4f, 5f), track.hz.toList())
        assertEquals(listOf(.2f, .3f, .4f, .5f), track.peak.toList())
        track.fill(floatArrayOf(7f, 8f), floatArrayOf(.1f, .2f, .9f), 2, 0.03f, core = 0)
        assertEquals("核给少了，用最后一帧补", listOf(8f, 8f, 8f, 8f), track.hz.toList())
        assertEquals("不去读上一块剩下的", listOf(.2f, .2f, .2f, .2f), track.peak.toList())
    }

    @Test fun aBlockWithoutConfidenceNeverShowsTheLastOne() {
        val track = F0Track(3)
        val peaks = floatArrayOf(.9f, .9f, .9f, .9f)
        track.fill(FloatArray(4) { 100f }, peaks, 4, 0.03f, core = 0)
        track.fill(FloatArray(4) { 100f }, peaks, 0, 0.03f, core = 0)
        assertTrue(track.peak.all { it.isNaN() })
        val out = FloatArray(3)
        FormantVoicing.targets(track.hz, track.hz, null, null, null, track.peak, track.threshold, 0, 3, out)
        assertTrue("没有置信度就当认不准", out.all { it == 0f })
    }

    @Test fun onlyAnotherCoreStartsANewEpoch() {
        val track = F0Track(2)
        fun fill(core: Int, threshold: Float) = track.fill(FloatArray(3) { 100f }, FloatArray(3), 3, threshold, core)
        fill(0, 0.03f)
        val first = track.epoch
        repeat(5) { fill(0, 0.03f) }
        assertEquals(first, track.epoch)
        fill(1, 0.006f)
        assertEquals(first + 1, track.epoch)
        assertEquals("门槛跟着核走", 0.006f, track.threshold, 0f)
        fill(0, 0.03f)
        assertEquals("换回来也算换", first + 2, track.epoch)
    }
}
