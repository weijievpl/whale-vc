/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import com.rvc.app.ownvoice.GateKit.FRAME
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-220 G1：7 秒录音够不够格、混进别人怎么办，不够格要说得出为什么。 */
class OwnerEnrollTest {
    private val room = GateKit.room(60)
    private val frames = OwnerEnroll.SECONDS * 50

    /** 第几次算、说多像。 */
    private fun enroll(talk: FloatArray, room: FloatArray = this.room, say: (Int, FloatArray) -> Unit = { n, e -> GateKit.like(0.95f, e, side = 1 + n) }) =
        OwnerEnroll.of(room, talk, VoicePrint { _, e -> say(calls++, e) }.also { calls = 0 }, 0.32f)

    private var calls = 0
    private fun why(result: OwnerEnroll.Result) = (result as OwnerEnroll.Again).why

    @Test fun aCleanRecordingUsesAllTwelveWindows() {
        val made = enroll(GateKit.talk(frames)) as OwnerEnroll.Ready
        assertEquals(12, calls)
        assertEquals(12, made.kept)
        assertEquals(1f, VoicePrint.likeness(made.centre, made.centre), 1e-5f)
        assertTrue("平均以后更接近本人", VoicePrint.likeness(made.centre, GateKit.owner()) > 0.98f)
    }

    /** 有人插了两句：和大家不像的两窗不要，剩下的照样能用，而且一点没掺进去。 */
    @Test fun twoForeignWindowsAreLeftOut() {
        val made = enroll(GateKit.talk(frames)) { n, e -> if (n in 3..4) { e.fill(0f); e[100] = 1f } else GateKit.like(0.95f, e, side = 1 + n) } as OwnerEnroll.Ready
        assertEquals(10, made.kept)
        assertEquals(12, made.candidates)
        assertEquals(0f, made.centre[100], 0f)
    }

    @Test fun halfSomebodyElseIsRefused() {
        val result = enroll(GateKit.talk(frames)) { n, e -> if (n % 2 == 0) { e.fill(0f); e[100] = 1f } else GateKit.like(0.95f, e, side = 1 + n) }
        assertTrue(why(result), why(result).contains("不像同一个人"))
    }

    /** 每一窗之间只是勉强像：平均出来也认不稳本人，不能用。 */
    @Test fun aPrintThatBarelyKnowsItselfIsRefused() {
        val result = enroll(GateKit.talk(frames)) { n, e -> e.fill(0f); e[n] = 1f; e[(n + 1) % 12] = 0.4f }
        assertTrue(why(result).contains("不像同一个人"))
    }

    @Test fun tooLittleSpeechSaysSo() {
        val short = GateKit.talk(frames).also { it.fill(0.0001f, 200 * FRAME, it.size) }
        assertTrue(why(enroll(short)).contains("时间不够"))
        assertEquals("没说够就不去算", 0, calls)
        assertTrue(why(enroll(GateKit.room(frames))).contains("时间不够"))
    }

    /** 后 2 秒没出声：轻声那半没有，平时小声说话会认不出来。 */
    @Test fun bothHalvesMustBeHeard() {
        fun only(range: IntRange) = GateKit.noise(frames, 6L) { if (it in range) 0.05f else 0.0003f }
        assertTrue(why(enroll(only(0..252))).contains("最后 2 秒"))
        val natural = enroll(GateKit.talk(frames)) { n, e -> if (n < 3) e.fill(Float.NaN) else GateKit.like(0.95f, e, side = 1 + n) }
        assertEquals("前面缺几窗没关系，两段都有就行", 9, (natural as OwnerEnroll.Ready).kept)
    }

    @Test fun aNoisyRoomAndABrokenRecordingAreNamed() {
        val loud = GateKit.room(60, level = 0.03f)
        assertTrue(why(enroll(GateKit.talk(frames, level = 0.04f), room = loud)).contains("太吵"))
        val broken = GateKit.talk(frames).also { for (i in 0 until 60_000 step 60) it[i] = 1f }
        assertTrue(why(enroll(broken)).contains("录破了"))
    }

    @Test fun aRecordingOfTheWrongLengthIsAMistakeNotAPrint() {
        assertTrue(runCatching { enroll(GateKit.talk(frames - 1)) }.isFailure)
    }
}
