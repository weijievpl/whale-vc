/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.AudioMixBus
import com.rvc.app.RvcResampler
import com.rvc.app.nativeengine.HotPathSignals.noise
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-205 R04：交出去的样本都在 -1 dBFS 以内；本来就在里面的一个都不动。 */
class OutputGuardTest {
    @After fun restoreTheBus() {
        AudioMixBus.playbackLimiter.enabled = true
        AudioMixBus.playbackLimiter.requestReset()
    }

    @Test fun theIntegerCeilingIsTheSameNumber() {
        assertEquals(OutputGuard.CEILING_PCM16, (OutputGuard.CEILING * 32767f).toInt())
        assertEquals(OutputGuard.CEILING_PCM16.toShort(), OutputGuard.toPcm16(Float.MAX_VALUE))
        assertEquals((-OutputGuard.CEILING_PCM16).toShort(), OutputGuard.toPcm16(-40_000f))
        for (v in listOf(0f, 0.4f, -0.4f, 0.6f, -0.6f, 1234.2f, -29_202.4f)) assertEquals(Math.round(v).toShort(), OutputGuard.toPcm16(v))
    }

    @Test fun onlyTheSamplesOutsideAreTouched() {
        val x = floatArrayOf(0.5f, -0.89f, 0.8912509f, 0.95f, -3f, 0f, 9f)
        OutputGuard.capInPlace(x, 6)
        assertArrayEquals(floatArrayOf(0.5f, -0.89f, 0.8912509f, OutputGuard.CEILING, -OutputGuard.CEILING, 0f, 9f), x, 0f)
        OutputGuard.capInPlace(x, 99)
        assertEquals("长度写多了也不越界", OutputGuard.CEILING, x[6], 0f)
    }

    /** 送给对方的那一路：音量推过头、重采样冲高，都收在上限里；没超的和直接换成整数一样。 */
    @Test fun theInjectedStreamNeverPassesTheCeiling() {
        val loud = FloatArray(9_600) { (0.88 * sin(2 * PI * 9_700 * it / 40_000)).toFloat() }
        for (rate in listOf(40_000, 48_000)) for (gain in listOf(1f, 1.8f)) {
            val out = RvcResampler.Stream().process(loud, rate, gain)
            assertTrue("$rate Hz ×$gain 最高 ${out.maxOf { abs(it.toInt()) }}", out.all { abs(it.toInt()) <= OutputGuard.CEILING_PCM16 })
        }
        assertTrue("对照：推到 1.8 倍本来会顶到头", loud.any { abs(it * 1.8f) > 1f })
        val soft = noise(4_800, 3L, 0.4f)
        val expected = ShortArray(soft.size) { RvcResampler.clampToShort(soft[it] * 1.5f) }
        assertArrayEquals(expected, RvcResampler.Stream().process(soft, 48_000, 1.5f))
    }

    @Test fun theLocalStreamNeverPassesTheCeilingWithEitherLimiter() {
        for (knee in listOf(true, false)) {
            AudioMixBus.playbackLimiter.enabled = knee
            repeat(20) { turn ->
                val x = noise(960, 40L + turn, 4f)
                AudioMixBus.mixInPlace(x, x.size, 0L)
                assertTrue("拐点限幅=$knee，最高 ${x.maxOf { abs(it) }}", x.all { it.isFinite() && abs(it) <= OutputGuard.CEILING + 1e-6f })
            }
        }
    }
}
