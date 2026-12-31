/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-220：频谱和另外写的一份 numpy 对拍（同一套公式、两份代码、不同的 FFT）。差一点点，声纹就全认不准。 */
class KaldiFbankTest {
    /** 扫频的谐波 + 一点噪声 + 直流，中间断开 0.2 秒全零。 */
    private fun signal(): FloatArray {
        var seed = 20_261_231L
        var phase = 0.0
        return FloatArray(KaldiFbank.SAMPLES) { i ->
            phase += 2 * PI * (120 + 60.0 * i / 16_000) / 16_000
            seed = (seed * 1_103_515_245L + 12_345L) and 0x7fffffffL
            val hiss = (seed.toDouble() / 0x7fffffffL * 2 - 1) * 0.01
            if (i in 10_000 until 13_200) 0f
            else (0.2 * sin(phase) + 0.1 * sin(3 * phase) + 0.05 * sin(17 * phase) + hiss + 0.02).toFloat()
        }
    }

    private fun spectrum(pcm: FloatArray, from: Int = 0) =
        FloatArray(KaldiFbank.FRAMES * KaldiFbank.BINS).also { KaldiFbank().into(pcm, from, it) }

    @Test fun matchesAnIndependentImplementation() {
        val out = spectrum(signal())
        val expected = listOf(
            Triple(0, 0, 3.33729), Triple(0, 40, 0.65288), Triple(0, 79, 1.77656), Triple(1, 5, 0.76823), Triple(17, 20, 1.16696),
            Triple(40, 33, 0.58253), Triple(61, 10, 5.86251), Triple(70, 0, -7.27706), Triple(70, 79, -12.36221), Triple(83, 50, 3.96865),
            Triple(100, 12, -0.94495), Triple(120, 64, 0.77640), Triple(147, 0, 1.10364), Triple(147, 39, 0.91021), Triple(147, 79, 1.52624),
        )
        for ((frame, bin, value) in expected) assertEquals("第 $frame 帧第 $bin 带", value, out[frame * KaldiFbank.BINS + bin].toDouble(), 2e-3)
        assertEquals("全部加起来也对得上，不只是抽的这几个", 34_260.17866, out.sumOf { abs(it.toDouble()) }, 1.0)
    }

    @Test fun everyBandAveragesToZeroAndTheVolumeDoesNotMatter() {
        val pcm = signal()
        val out = spectrum(pcm)
        for (b in 0 until KaldiFbank.BINS) assertEquals(0.0, (0 until KaldiFbank.FRAMES).sumOf { out[it * KaldiFbank.BINS + b].toDouble() } / KaldiFbank.FRAMES, 1e-4)
        // 不要全零的那一段：对数有下限，零放大一倍还是零。
        val steady = FloatArray(KaldiFbank.SAMPLES) { pcm[it % 9_000] }
        val a = spectrum(steady)
        val b = spectrum(FloatArray(steady.size) { steady[it] * 2f })
        assertTrue("整体大一倍，减掉平均以后不变", a.indices.all { abs(a[it] - b[it]) < 0.02f })
    }

    /** 同一台前端接着用、换个起点用，结果都一样；安静的一窗也不出怪数。 */
    @Test fun reuseAndOffsetsChangeNothing() {
        val pcm = signal()
        val shifted = FloatArray(500) { 0.3f } + pcm
        val front = KaldiFbank()
        val out = FloatArray(KaldiFbank.FRAMES * KaldiFbank.BINS)
        front.into(FloatArray(KaldiFbank.SAMPLES), 0, out)
        assertTrue("全零也是正常的数", out.all { abs(it) < 1e-5f })
        front.into(shifted, 500, out)
        assertTrue(out.contentEquals(spectrum(pcm)))
        front.wipe()
        front.into(pcm, 0, out)
        assertTrue(out.contentEquals(spectrum(pcm)))
        assertFalse("不够长就不算，不会读到界外", runCatching { front.into(pcm, 1, out) }.isSuccess)
    }

    @Test fun thePrintHasLengthOneAndBadNumbersAreRefused() {
        val pcm = signal()
        val out = FloatArray(VoicePrint.SIZE)
        assertTrue(VoicePrint { _, e -> e.fill(7f) }.of(pcm, 0, out))
        assertEquals(1f, VoicePrint.likeness(out, out), 1e-5f)
        assertFalse(VoicePrint { _, e -> e.fill(0f) }.of(pcm, 0, out))
        assertFalse(VoicePrint { _, e -> e.fill(1f); e[9] = Float.NaN }.of(pcm, 0, out))
        assertFalse(VoicePrint { _, e -> e.fill(1f); e[9] = Float.POSITIVE_INFINITY }.of(pcm, 0, out))
        assertEquals("刚装上时的试算认得出坏模型", "算出来的数不能用", CamPlusOrt.problem { _, e -> e.fill(Float.NaN) })
        var n = 0
        assertEquals("同一段声音两次算得不一样", CamPlusOrt.problem { _, e -> e.fill(0f); e[n++] = 1f })
        assertEquals(null, CamPlusOrt.problem { f, e -> for (i in e.indices) e[i] = f[i] })
    }
}
