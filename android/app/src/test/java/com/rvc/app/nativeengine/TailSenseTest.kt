/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.nativeengine.HotPathSignals.allocatedBytes
import com.rvc.app.nativeengine.NativeEngineConfig.Tier
import java.util.Random
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-236：哪里是一句话的收尾。四个档位都按真实的滑窗走一遍，声音是写出来的响度曲线，不是真人录音。 */
class TailSenseTest {
    private val t = NativeRvcEngine.T

    /** 一段响度（dB）和音高。 */
    private class Line(val db: MutableList<Double> = ArrayList(), val hz: MutableList<Float> = ArrayList()) {
        val size get() = db.size
        fun add(frames: Int, sung: Boolean = true, at: (Int) -> Double) = repeat(frames) {
            db += at(it)
            hz += if (sung) 200f else 0f
        }

        fun rest(frames: Int) = add(frames, sung = false) { -75.0 }
    }

    /** 十二个字：字和字之间凹下去 [dip] dB，第 6、第 10 个字前面是清音，最后一个字慢慢落下 [drop] dB。返回最后一个字从哪开始。 */
    private fun Line.sentence(seed: Long, dip: Double, drop: Double): Int {
        val r = Random(seed)
        var last = 0
        for (word in 0 until 12) {
            val loud = -18.0 - word / 4.0 - r.nextDouble() * 3
            if (word == 5 || word == 9) add(6, sung = false) { -45.0 }
            last = size
            if (word < 11) add(20) { loud + r.nextDouble() - if (it < 3) dip * (3 - it) / 6 else if (it >= 16) dip * (1 - kotlin.math.abs(it - 17.5) / 2.5) else 0.0 }
            else add(30) { loud + r.nextDouble() - if (it < 8) 0.0 else drop * (it - 8) / 22 }
        }
        return last
    }

    private fun Line.heard(tier: Tier): FloatArray {
        val sense = TailSense()
        val out = FloatArray(size)
        var k = 0
        while (k * tier.block + t <= size) {
            val at = k++ * tier.block
            val energy = FloatArray(t) { 10.0.pow(db[at + it] / 10).toFloat() }
            sense.read(energy, FloatArray(t) { hz[at + it] }, tier.emittedStart, tier.emittedStart + tier.block, t)
            for (i in tier.emittedStart until tier.emittedStart + tier.block) out[at + i] = sense.amount[i]
        }
        return out
    }

    @Test fun onlyTheEndOfASentenceCounts() {
        for (tier in Tier.entries) for (seed in 1L..10L) for (dip in listOf(0.0, 6.0, 10.0)) {
            val line = Line().apply { rest(t) }
            val first = line.size
            val end = line.sentence(seed, dip, 20.0)
            val stop = line.size
            line.rest(60)
            val again = line.size
            val lastAgain = line.sentence(seed + 100, dip, 20.0)
            val over = line.size
            line.rest(2 * t)
            val got = line.heard(tier)
            for ((from, tail, to) in listOf(Triple(first, end, stop), Triple(again, lastAgain, over))) {
                assertTrue("$tier 凹 $dip dB：句子中间 ${(from until tail).maxOf { got[it] }}", (from until tail).all { got[it] < 0.1f })
                assertTrue("$tier 凹 $dip dB：句尾 ${(tail until to).maxOf { got[it] }}", (tail until to).maxOf { got[it] } > 0.9f)
            }
        }
    }

    /** 忽然收住的字、越说越响的、从头到尾一样响的，都不算收尾；停顿里也没有。 */
    @Test fun aVoiceThatStopsShortHasNoTail() {
        for (tier in Tier.entries) {
            val line = Line().apply {
                rest(t)
                add(80) { -20.0 }
                rest(40)
                add(80) { -40.0 + it / 4.0 }
                rest(40)
                add(200) { -30.0 }
                rest(2 * t)
            }
            assertTrue("$tier", line.heard(tier).all { it == 0f })
        }
    }

    /** 给多少一帧一帧慢慢来，块和块之间也一样；切块大小不一样，结果差不多。 */
    @Test fun theAmountNeverJumps() {
        for (tier in Tier.entries) {
            val line = Line().apply { rest(t); sentence(3, 8.0, 24.0); rest(2 * t) }
            val got = line.heard(tier)
            for (i in 1 until got.size) if (line.hz[i] > 0f) assertTrue("$tier 第 $i 帧 ${got[i - 1]} → ${got[i]}", got[i] - got[i - 1] in -0.13f..0.13f)
            assertTrue(got.all { it in 0f..1f })
        }
    }

    @Test fun oddNumbersAreNotATail() {
        val sense = TailSense()
        val energy = FloatArray(t) { if (it % 7 == 0) Float.NaN else if (it % 5 == 0) Float.POSITIVE_INFINITY else 0f }
        sense.read(energy, FloatArray(t) { 200f }, 65, 95, t)
        assertTrue(sense.amount.all { it.isFinite() && it in 0f..1f })
        sense.read(FloatArray(10), FloatArray(10), 0, 10, 10)
        assertEquals("短的窗口不越界", 0f, sense.amount[0], 0f)
    }

    @Test fun nothingIsAllocatedWhileRunning() {
        val sense = TailSense()
        val energy = FloatArray(t) { 10.0.pow(-2.0 - it / 50.0).toFloat() }
        val hz = FloatArray(t) { 200f }
        repeat(50) { allocatedBytes() }
        repeat(500) { sense.read(energy, hz, 65, 95, t) }
        val before = allocatedBytes()
        repeat(2_000) { sense.read(energy, hz, 65, 95, t) }
        assertTrue(allocatedBytes() - before < 2_000)
    }
}
