/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-220 G4：什么时候算旁人、什么时候放开；拿不准一律放开。 */
class OwnerJudgeTest {
    private val judge = OwnerJudge(0.32f)
    private var now = 1_000_000L
    private val step = 19_200L

    private fun hear(similarity: Float, fresh: Boolean = true): Speaker {
        now += step
        judge.heard(similarity, now, fresh)
        return judge.speaker
    }

    @Test fun oneLowScoreIsNotEnough() {
        assertEquals(Speaker.WATCHING, hear(0.05f))
        assertEquals("连着两次才算旁人", Speaker.OTHER, hear(0.05f))
        assertEquals("像本人了马上放开", Speaker.OWNER, hear(0.7f))
        assertEquals(Speaker.OWNER, hear(0.05f))
    }

    @Test fun aMiddlingScoreBreaksTheCount() {
        hear(0.05f)
        assertEquals(Speaker.WATCHING, hear(0.45f))
        assertEquals("从头数", Speaker.WATCHING, hear(0.05f))
    }

    /** 本人偶尔有一窗分数低（咳嗽、笑）：不会被压。 */
    @Test fun anOwnerWithTheOddBadWindowIsNeverPressed() {
        repeat(40) { i -> assertTrue("第 $i 窗", hear(if (i % 3 == 2) 0.1f else 0.6f) != Speaker.OTHER) }
    }

    /** 中间那一带保持原样，但不续期：一直拿不准，1.2 秒后就放开。 */
    @Test fun theMiddleBandHoldsButDoesNotRenew() {
        hear(0.05f)
        hear(0.05f)
        val sure = judge.sureAt
        assertEquals(Speaker.OTHER, hear(0.32f))
        assertEquals("拿不准的不算新证据", sure, judge.sureAt)
        assertEquals(Speaker.OTHER, hear(0.32f))
        assertEquals(Speaker.OTHER, hear(0.32f))
        assertEquals("超过 1.2 秒就作废", Speaker.WATCHING, hear(0.32f))
    }

    @Test fun aStrangerWhoKeepsTalkingStaysPressed() {
        repeat(2) { hear(0.08f) }
        repeat(50) { assertEquals(Speaker.OTHER, hear(0.02f + it % 5 * 0.03f)) }
        assertEquals(now, judge.sureAt)
    }

    @Test fun nothingUsableCountsAsNothing() {
        hear(0.05f)
        now += step
        judge.unsure(now)
        assertEquals("听不清的一窗把计数清掉", Speaker.WATCHING, hear(0.05f))
        assertEquals(Speaker.OTHER, hear(0.05f))
        repeat(4) { now += step; judge.heard(Float.NaN, now) }
        assertEquals("算不出来的不能一直压着", Speaker.WATCHING, judge.speaker)
    }

    /** 刚换人开口时窗里多半还是上一句：低分先不算，高分照认。 */
    @Test fun aSentenceJustStartedCannotCondemnButCanClear() {
        repeat(5) { assertEquals(Speaker.WATCHING, hear(0.05f, fresh = false)) }
        assertEquals(Speaker.OWNER, hear(0.6f, fresh = false))
    }

    @Test fun aNewSentenceAndABrokenRecordingLetGo() {
        repeat(2) { hear(0.05f) }
        judge.newSentence()
        assertEquals(Speaker.WATCHING, judge.speaker)
        hear(0.6f)
        judge.newSentence()
        assertEquals("本来就是本人的不用重来", Speaker.OWNER, judge.speaker)
        judge.broke()
        assertEquals(Speaker.WATCHING, judge.speaker)
        assertEquals("断过以后旧分数不掺进来", Speaker.OWNER, hear(0.39f))
    }

    @Test fun theSliderMovesBothLinesTogether() {
        judge.lean(0)
        val keep = judge.high to judge.low
        judge.lean(100)
        assertEquals(0.16f, judge.high - keep.first, 1e-5f)
        assertEquals(0.16f, judge.low - keep.second, 1e-5f)
        assertEquals("间隔不变", 0.12f, judge.high - judge.low, 1e-5f)
        judge.lean(50)
        assertEquals(0.38f, judge.high, 1e-5f)
        // 同一串分数：更保留我时放行，更压旁人时压下。
        fun run(lean: Int) = OwnerJudge(0.32f).let { j -> j.lean(lean); for (i in 1..4) j.heard(0.24f, i * step); j.speaker }
        assertFalse(run(0) == Speaker.OTHER)
        assertEquals(Speaker.OTHER, run(100))
    }
}
