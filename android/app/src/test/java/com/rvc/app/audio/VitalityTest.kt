/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.audio.VitalityPlan.Verdict
import kotlin.math.abs
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-217：起伏放大几倍、以谁为中心、收在哪里。全部按半音算。 */
class VitalityTest {
    private val boss = 103f
    private fun up(hz: Float, st: Double): Float = (hz * 2.0.pow(st / 12)).toFloat()
    private fun plan(strength: Int, shift: Float = 12f, speaker: Float? = boss, range: PitchRangeMapper.Config? = null) =
        VitalityPlan.of(strength, shift, speaker, range)
    private fun role(center: Float, low: Float = 85f, high: Float = 125f) = PitchRangeMapper.Config(low, boss, high, center)

    /** 移调之后偏离中心多少半音。 */
    private fun VitalityPlan.off(st: Double, speaker: Float = boss): Double =
        fold(stretch(up(speaker, st))) - VitalityPlan.semitones(speaker) - shift

    @Test fun theCurvePassesThroughTheAgreedPointsAndNeverTurnsBack() {
        for ((strength, gain) in mapOf(0 to 1.00f, 50 to 1.25f, 80 to 1.45f, 100 to 1.60f)) assertEquals("$strength%", gain, VitalityCurve.gain(strength), 1e-6f)
        assertEquals("拖到两档之间按比例", 1.35f, VitalityCurve.gain(65), 1e-6f)
        for (s in 1..100) assertTrue("$s%", VitalityCurve.gain(s) > VitalityCurve.gain(s - 1))
        assertEquals(1f, VitalityCurve.gain(-5), 0f)
        assertEquals(1.6f, VitalityCurve.gain(140), 1e-6f)
    }

    /** 103 Hz 的嗓子移到 206 Hz，平时起伏一共 6.5 个半音。 */
    @Test fun aHundredAndThreeHertzVoiceOpensUpByTheAgreedAmount() {
        for ((strength, span) in mapOf(50 to 8.125, 80 to 9.425, 100 to 10.399)) {
            for (range in listOf(null, role(206f))) {
                val p = plan(strength, range = range)!!
                assertEquals("$strength%", span, p.off(3.25) - p.off(-3.25), 1e-3)
                assertEquals("中心不动，差不到一音分", 0.0, p.off(0.0), 0.01)
            }
        }
    }

    /** T-236：都在默认值时，和没有这几根杆一位不差。 */
    @Test fun defaultProsodyChangesNothing() {
        for (strength in listOf(0, 1, 50, 80, 100)) for (range in listOf(null, role(206f), role(150f))) for (shift in listOf(-5f, 0f, 12f)) {
            val old = VitalityPlan.of(strength, shift, boss, range)
            val new = VitalityPlan.of(strength, shift, boss, range, Prosody(tailLift = 2f, targetHz = 300f))
            assertEquals(old == null, new == null)
            if (old == null || new == null) continue
            for (st in -12..12) assertEquals(old.fold(old.stretch(up(boss, st.toDouble()))), new.fold(new.stretch(up(boss, st.toDouble()))), 0.0)
        }
    }

    @Test fun theRangeIsScaledAroundTheSpeaker() {
        for (scale in listOf(0.5f, 0.8f, 1.4f)) for (strength in listOf(0, 80)) {
            val p = VitalityPlan.of(strength, 12f, boss, role(206f), Prosody(rangeScale = scale))!!
            assertEquals("倍数乘在一起", 1.5 * scale * VitalityCurve.gain(strength), p.off(1.5), 2e-3)
            assertEquals("中心不动", 0.0, p.off(0.0), 0.01)
        }
    }

    /** 收拢是整条线朝目标压过去：一半就是走到半路、起伏剩一半，1 就是一条平线。 */
    @Test fun compressingPullsEverythingTowardsTheTarget() {
        fun at(compress: Float, target: Float, st: Double, range: PitchRangeMapper.Config? = null) =
            VitalityPlan.of(0, 12f, boss, range, Prosody(targetHz = target, compress = compress))!!.let { it.fold(it.stretch(up(boss, st))) }
        val from = VitalityPlan.semitones(boss) + 12
        val goal = VitalityPlan.semitones(260f)
        for (st in listOf(-3.0, 0.0, 3.0)) {
            assertEquals((from + st + goal) / 2, at(0.5f, 260f, st), 0.02)
            assertEquals(goal, at(1f, 260f, st), 1e-3)
        }
        assertEquals("没点目标就朝音色自己的中心", (from + VitalityPlan.semitones(190f)) / 2, at(0.5f, 0f, 0.0, role(190f)), 0.02)
        assertEquals("连音色的中心也不知道：只收起伏，不挪地方", from + 1.5, at(0.5f, 0f, 3.0), 0.02)
        for (target in listOf(70f, 450f)) for (compress in listOf(0.05f, 0.5f, 1f)) for (st in -20..20) {
            val hz = 2.0.pow(at(compress, target, st.toDouble(), role(206f)) / 12)
            assertTrue("点了名的目标再远也算得出来，而且不出 50–1100 Hz：$hz", hz in VitalityPlan.FLOOR_HZ - 0.1..VitalityPlan.CEILING_HZ + 1.0)
        }
    }

    @Test fun withoutAVoiceProfileItSaysSoAndLeavesThePitchAlone() {
        val shaped = Prosody(rangeScale = 1.2f)
        assertEquals(VitalityPlan.Verdict.NO_PROFILE, VitalityPlan.check(0, 12f, null, null, shaped))
        assertNull(VitalityPlan.of(0, 12f, null, null, shaped))
        assertEquals(VitalityPlan.Verdict.READY, VitalityPlan.check(0, 12f, boss, null, shaped))
        assertEquals("只动句尾的不算", VitalityPlan.Verdict.OFF, VitalityPlan.check(0, 12f, null, null, Prosody(tailLift = 1f)))
        assertEquals(VitalityPlan.Verdict.MISALIGNED, VitalityPlan.check(0, 0f, boss, role(260f), shaped))
        assertEquals("往目标收过去就对准了", VitalityPlan.Verdict.READY, VitalityPlan.check(0, 0f, boss, role(260f), Prosody(compress = 0.9f)))
    }

    /** C2 按音域宽窄给的系数最多 1.3，绝不能再乘到活力上。 */
    @Test fun theRangeWidthOfTheOldMappingIsNotMultipliedIn() {
        val narrow = role(206f, low = 98f, high = 108f)
        val wide = role(206f, low = 60f, high = 180f)
        assertTrue("前提：两份声纹的旧系数差很多", narrow.k > 1.25f && wide.k < 0.75f)
        for (st in listOf(-9.0, -3.0, 0.0, 2.0, 7.0)) assertEquals(plan(80, range = narrow)!!.off(st), plan(80, range = wide)!!.off(st), 0.0)
        assertEquals("一倍半就是一倍半", 1.45 * 2, plan(80, range = narrow)!!.off(2.0), 1e-5)
    }

    @Test fun theKneeIsSmoothMonotoneAndNeverCrossesTheEdge() {
        for (strength in listOf(50, 80, 100)) {
            val p = plan(strength)!!
            var last = p.off(-30.0)
            var st = -30.0
            while (st < 30.0) {
                st += 0.01
                val now = p.off(st)
                assertTrue("$strength% 在 $st：不回头、不跳", now - last in -1e-6..p.gain * 0.01 + 1e-4)
                assertTrue("$strength% 在 $st：$now", abs(now) <= 7.0 + 1e-9)
                last = now
            }
            assertEquals("两头对称", p.off(9.0), -p.off(-9.0), 1e-5)
            assertEquals("直线段里一点不弯", p.gain * 3.0, p.off(3.0), 0.02)
        }
    }

    @Test fun itFollowsTheRoleOnlyWhenTheShiftIsNearIt() {
        // 移调后 206 Hz；角色高一个半音：两边都包住。
        val near = plan(80, range = role(up(206f, 1.5)))!!
        assertTrue("上面宽一个半半音", near.off(12.0) > 8.4 && near.off(12.0) <= 8.501)
        assertTrue("下面还是自己的", near.off(-12.0) in -7.001..-6.9)
        // 差 4 个半音：只认角色的音域。
        val far = plan(80, range = role(up(206f, 4.0)))!!
        assertTrue(far.off(-12.0) in -3.001..-2.9)
        assertTrue(far.off(12.0) in 10.9..11.001)
        assertEquals("离边太近，放大只会撞墙", Verdict.MISALIGNED, VitalityPlan.check(80, 12f, boss, role(up(206f, 5.5))))
        assertNull(plan(80, range = role(up(206f, 5.5))))
        assertNotNull("没有角色音域就只看自己", plan(80))
        assertNotNull("坏的音域当作没有", plan(80, range = PitchRangeMapper.Config(300f, 103f, 90f, 500f)))
    }

    @Test fun itSaysWhyItCannotRun() {
        assertEquals(Verdict.OFF, VitalityPlan.check(0, 12f, null, null))
        for (missing in listOf(null, 0f, 40f, 1_200f, Float.NaN)) {
            assertEquals("$missing", Verdict.NO_PROFILE, VitalityPlan.check(50, 12f, missing, null))
            assertNull(plan(50, speaker = missing))
        }
        assertEquals(Verdict.READY, VitalityPlan.check(50, 12f, boss, null))
        assertNull("移调不是数", plan(50, shift = Float.NaN))
    }

    @Test fun itStaysWhereTheVoiceModelCanFollow() {
        assertNull("已经唱到顶了", plan(80, shift = 12f, speaker = 900f))
        val deep = plan(100, shift = 0f, speaker = 70f)!!
        val floor = VitalityPlan.semitones(50f) - VitalityPlan.semitones(70f)
        assertTrue("再低也不低过 50 Hz", deep.off(-12.0, 70f) >= floor - 1e-9)
        val high = plan(100, shift = 12f, speaker = 420f)!!
        assertTrue("再高也不高过 1100 Hz", high.off(12.0, 420f) <= VitalityPlan.semitones(1_100f) - VitalityPlan.semitones(840f) + 1e-9)
    }
}
