/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.RoleReferenceStore.Confidence
import com.rvc.app.audio.ReferenceProbe.Doubt
import com.rvc.app.audio.ReferenceProbe.POINTS
import com.rvc.app.audio.ReferenceProbe.Point
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-219 / R1：给多少回多少的模型绝不能量出一个数来；真有一段唱得最顺的，才说得出在哪。 */
class ReferenceProbeTest {
    private fun cents(a: Float, b: Float) = abs(1200 * ln(a.toDouble() / b) / ln(2.0))

    /** 带三个泛音的一段声音；[wobble] = 音高来回晃几个半音。 */
    private fun tone(hz: Float, rate: Int, level: Float = 0.2f, wobble: Float = 0f): FloatArray {
        var phase = 0.0
        return FloatArray(rate) { i ->
            phase += hz * 2.0.pow(wobble * sin(2 * PI * 7 * i / rate) / 12) / rate
            (level * (sin(2 * PI * phase) + 0.5 * sin(4 * PI * phase) + 0.3 * sin(6 * PI * phase))).toFloat()
        }
    }

    /** 分数照 [score] 来，回来的音高和问的一样。 */
    private fun group(shift: Float = 0f, score: (Int) -> Float?): List<Point> = List(POINTS) { j ->
        val hz = ReferenceProbe.hz(j)
        score(j)?.let { Point(hz, hz * 2f.pow(shift / 12f), it, true, 9) } ?: Point(hz, 0f, 0f, false)
    }

    private val hill = { j: Int -> if (j in 5..8) 0.95f else 0.7f }

    @Test fun theVowelsAreTheSameEveryTimeAndActuallyVoiced() {
        for (name in ReferenceProbe.GROUPS) {
            val x = ReferenceProbe.vowels(name)
            assertEquals(ReferenceProbe.RATE, x.size)
            assertArrayEquals(x, ReferenceProbe.vowels(name), 0f)
            assertEquals("响度一致", 0.1, sqrt(x.sumOf { it.toDouble() * it } / x.size), 1e-3)
            assertTrue("不破音", x.all { abs(it) < 0.99f })
            val pitches = ReferenceProbe.pitches(x)
            assertTrue(pitches.count { cents(it.coerceAtLeast(1f), 160f) < 20 } > pitches.size * 0.9)
        }
        assertFalse(ReferenceProbe.vowels("aiu").contentEquals(ReferenceProbe.vowels("uea")))
        assertEquals(80f, ReferenceProbe.hz(0), 0f)
        assertEquals(403.2f, ReferenceProbe.hz(POINTS - 1), 0.1f)
    }

    @Test fun theMeterReadsTheSoundNotTheQuestion() {
        for (rate in listOf(32_000, 40_000, 48_000)) for (j in 0 until POINTS) {
            val hz = ReferenceProbe.hz(j)
            val p = ReferenceProbe.point(hz, tone(hz, rate), rate)
            assertTrue("$rate $hz → $p", p.valid && cents(p.heard, hz) < 5 && p.score > 0.95f)
            // 问的是这个，回来的低了五个半音：照实写回来的。
            val off = ReferenceProbe.point(hz * 2f.pow(5 / 12f), tone(hz, rate), rate)
            assertTrue("$off", cents(off.heard, hz) < 5 && off.score < 0.75f)
        }
    }

    @Test fun brokenSoundDoesNotCount() {
        val rate = 40_000
        val cases = mapOf(
            "没声音" to FloatArray(rate), "太轻" to tone(200f, rate, level = 0.001f), "破音" to FloatArray(rate) { if (it / 100 % 2 == 0) 1f else -1f },
            "不是数" to tone(200f, rate).also { it[rate / 2] = Float.NaN }, "太短" to FloatArray(200) { 0.1f },
        )
        for ((name, x) in cases) assertFalse(name, ReferenceProbe.point(200f, x, rate).valid)
        val shaky = ReferenceProbe.point(200f, tone(200f, rate, wobble = 1f), rate)
        assertTrue("晃得厉害的分低：$shaky", shaky.score < ReferenceProbe.point(200f, tone(200f, rate), rate).score - 0.1f)
    }

    @Test fun oneClearStretchInBothGroupsIsTrusted() {
        val v = ReferenceProbe.judge(listOf(group(score = hill), group(score = hill)))
        assertEquals(Confidence.HIGH, v.confidence)
        assertNull(v.doubt)
        assertEquals("两头的几何平均", sqrt(ReferenceProbe.hz(5) * ReferenceProbe.hz(8)), v.hz, 0.06f)
        assertEquals("只留一位小数", v.hz, Math.round(v.hz * 10) / 10f, 0f)
        val probe = v.toProbe("m1")
        assertEquals(listOf<Any?>("m1", v.hz, ReferenceProbe.PROBE_REV, POINTS * 2 * 9, null), listOf(probe.digest, probe.hz, probe.probeRev, probe.validWindows, probe.why))
    }

    /** 给 220 Hz 回 220 Hz 的那种：哪一格都一样好，量不出它本来的音高。 */
    @Test fun aModelThatJustFollowsNeverGetsANumber() {
        for (flat in listOf(1f, 0.9f, 0.76f)) told(Doubt.EDGE, group { flat })
        // 一头高一头低，最好的那段顶到了边上。
        told(Doubt.EDGE, group { 1f - it * 0.02f })
        told(Doubt.EDGE, group { 0.7f + it * 0.02f })
        told(Doubt.WEAK, group { 0.6f })
        told(Doubt.SPLIT, group { if (it in 3..5 || it in 9..11) 0.95f else 0.7f })
        told(Doubt.FLIP, group(shift = 12f, score = hill))
        told(Doubt.FLIP, group(shift = -12f, score = hill))
    }

    private fun told(why: Doubt, points: List<Point>) {
        assertTrue("$why", ReferenceProbe.hopeless(points))
        for (groups in listOf(listOf(points), listOf(points, group(score = hill)), listOf(group(score = hill), points))) {
            val v = ReferenceProbe.judge(groups)
            assertEquals(why, v.doubt)
            assertEquals("一个数都不给", 0f, v.hz, 0f)
            assertEquals(Confidence.REVIEW, v.confidence)
        }
    }

    @Test fun silenceHasNoAnswer() {
        val v = ReferenceProbe.judge(listOf(group { null }))
        assertEquals(listOf<Any?>(Confidence.NONE, Doubt.SILENT, 0f), listOf(v.confidence, v.doubt, v.hz))
        assertThrows(IllegalArgumentException::class.java) { ReferenceProbe.judge(listOf(group(score = hill))) }
    }

    @Test fun aWeakCaseShowsTheNumberButIsNotTrusted() {
        fun both(score: (Int) -> Float?) = ReferenceProbe.judge(listOf(group(score = score), group(score = score)))
        for ((why, v) in listOf(
            Doubt.NARROW to both { if (it in 6..7) 0.95f else 0.7f },
            Doubt.SHALLOW to both { if (it in 5..8) 0.95f else 0.86f },
            Doubt.SHALLOW to both { if (it in 5..8) 0.95f else if (it < 5) 0.7f else null },
        )) {
            assertEquals(why, v.doubt)
            assertEquals(Confidence.REVIEW, v.confidence)
            assertTrue(v.hz > 0f)
        }
        val near = ReferenceProbe.judge(listOf(group(score = hill), group { if (it in 6..9) 0.95f else 0.7f }))
        assertEquals(Doubt.APART to true, near.doubt to (near.hz > 0f))
        assertEquals(2f, near.spreadSt, 0.01f)
        val far = ReferenceProbe.judge(listOf(group(score = hill), group { if (it in 9..12) 0.95f else 0.7f }))
        assertEquals("差得太多，取中间两头都不对", 0f, far.hz, 0f)
    }

    // ---- 一格一格地测 ----

    /** [best] 附近唱得稳，离远了就晃。 */
    private class Singer(private val tone: (Float, Float) -> FloatArray, private val best: Float?) : ProbeVoice {
        override val rate = 32_000
        val asked = ArrayList<Pair<Int, Float>>()
        override fun speak(group: Int, hz: Float): FloatArray {
            asked += group to hz
            val far = best?.let { abs(12 * ln(hz / it) / ln(2f)) } ?: 0f
            return tone(hz, if (far <= 4f) 0f else 2f)
        }
    }

    private fun singer(best: Float?) = Singer({ hz, wobble -> tone(hz, 32_000, wobble = wobble) }, best)

    @Test fun aSweepFindsTheComfortablePitchFromSoundAlone() {
        val voice = singer(200f)
        val end = ReferenceSweep().go(voice, { true }, { false }) as ReferenceSweep.End.Told
        assertEquals("$end", Confidence.HIGH, end.verdict.confidence)
        assertTrue("$end", cents(end.verdict.hz, 200f) < 110)
        assertEquals(POINTS * 2, voice.asked.size)
    }

    @Test fun aFollowerIsDroppedAfterTheFirstGroup() {
        val voice = singer(null)
        val end = ReferenceSweep().go(voice, { true }, { false }) as ReferenceSweep.End.Told
        assertEquals(Doubt.EDGE, end.verdict.doubt)
        assertEquals("第二组不必再费电", POINTS, voice.asked.size)
    }

    /** 光是打开模型就把时间用光：每次也往前走几格，点几下就能量完。 */
    @Test fun aPhoneThatIsAlwaysLateStillFinishes() {
        val voice = singer(200f)
        val sweep = ReferenceSweep()
        var tries = 0
        while (sweep.go(voice, { true }, { true }) == ReferenceSweep.End.Late) assertTrue("$tries", ++tries < 10)
        assertEquals(POINTS * 2, voice.asked.size)
        assertEquals(5, tries)
    }

    @Test fun anInterruptedSweepGoesOnWhereItStopped() {
        val voice = singer(200f)
        val sweep = ReferenceSweep()
        assertEquals(ReferenceSweep.End.Yielded, sweep.go(voice, { voice.asked.size < 4 }, { false }))
        assertEquals(ReferenceSweep.End.Late, sweep.go(voice, { true }, { voice.asked.size >= 20 }))
        assertEquals(20, sweep.done)
        val end = sweep.go(voice, { true }, { false }) as ReferenceSweep.End.Told
        assertEquals("每一格只问一次", List(POINTS * 2) { it / POINTS to ReferenceProbe.hz(it % POINTS) }, voice.asked)
        assertEquals(Confidence.HIGH, end.verdict.confidence)
    }
}
