/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import com.rvc.app.InputSpscRing
import com.rvc.app.ownvoice.GateKit.FRAME
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-220 G4 / G5：旁路自己从头跑到尾——原声进、判断出；慢了、断了、模型坏了各自怎么收场。 */
class SideListenerTest {
    private val tap = InputSpscRing(slotCount = SideListener.TAP_SLOTS)
    private val board = VerdictBoard()
    private val mic = GateKit.Mic(tap)
    private var likeness = 0.6f
    private var costNs = 5_000_000L
    private var now = 0L
    private var broken = 0
    private val net = GateKit.Net { _, e ->
        now += costNs
        if (broken > 0) { broken--; error("算不动") }
        GateKit.like(likeness, e)
    }
    private val owner = GateKit.owner()
    private val listener = SideListener(tap, board, VoicePrint(net), owner, 0.32f) { now }
    private var end: SideListener.End? = null

    private fun hear(pcm: FloatArray) = mic.say(pcm) { listener.turn(50, 0)?.let { end = end ?: it } }

    /** 从现在往回 [frames] 拍的那一刻，判断是什么。 */
    private fun verdict(frames: Int) = board.look(HeardAt.shift(mic.end, -frames * FRAME))

    @Test fun theOwnerIsNeverPressed() {
        likeness = 0.6f
        hear(GateKit.talk(600))
        assertEquals(Speaker.OWNER, listener.speaker)
        for (back in 0..500 step 7) assertEquals("往回 $back 拍", VerdictBoard.PASS, verdict(back))
        assertTrue("每 0.4 秒听一次：${net.calls.get()}", net.calls.get() in 26..28)
        assertNull(end)
    }

    /** 判断从听出来的那一刻起算，不追溯：前面已经放过去的不会事后被压。 */
    @Test fun aStrangerIsPressedFromTheSecondLowScoreOn() {
        likeness = 0.05f
        hear(GateKit.talk(100))
        assertEquals("听满 1.5 秒后的第一次是第 80 拍，第二次是第 100 拍", 2, net.calls.get())
        assertEquals(Speaker.OTHER, listener.speaker)
        assertEquals(VerdictBoard.PRESS, verdict(0))
        assertEquals(VerdictBoard.PASS, verdict(1))
        hear(GateKit.talk(400, seed = 9L))
        for (back in 0..390 step 13) assertEquals(VerdictBoard.PRESS, verdict(back))
    }

    /** 停顿以后有人开口：从开口前一点就放开，重新听；本人的字头不会被上一个人连累。 */
    @Test fun theNextSentenceStartsOpenEvenRightAfterAStranger() {
        likeness = 0.05f
        hear(GateKit.talk(200))
        hear(GateKit.room(20))
        assertEquals(VerdictBoard.PRESS, verdict(0))
        likeness = 0.7f
        hear(GateKit.talk(10))
        assertEquals("开口的第一拍就是开着的", VerdictBoard.PASS, verdict(10))
        assertEquals("停顿里还压着", VerdictBoard.PRESS, verdict(14))
        hear(GateKit.talk(60, seed = 4L))
        for (back in 0..70) assertEquals("往回 $back 拍", VerdictBoard.PASS, verdict(back))
        assertEquals(Speaker.OWNER, listener.speaker)
    }

    /** 停多久都一样：下一句的第一拍永远是开着的。例行的那次判断正好落在开口的那一拍上时，也不许盖过去。 */
    @Test fun theFirstFrameOfASentenceIsOpenWhateverThePause() {
        for (quiet in SpeechMeter.PAUSE_FRAMES..60) {
            val tap = InputSpscRing(slotCount = SideListener.TAP_SLOTS)
            val board = VerdictBoard()
            val mic = GateKit.Mic(tap)
            val listener = SideListener(tap, board, VoicePrint { _, e -> GateKit.like(0.05f, e) }, GateKit.owner(), 0.32f) { 0L }
            mic.say(GateKit.talk(200) + GateKit.room(quiet) + GateKit.talk(10, seed = 5L)) { listener.turn(50, 0) }
            assertEquals("停了 $quiet 拍", VerdictBoard.PASS, board.look(HeardAt.shift(mic.end, -10 * FRAME)))
            assertEquals("停之前那句还是压着的", VerdictBoard.PRESS, board.look(HeardAt.shift(mic.end, -(10 + quiet + 5) * FRAME)))
        }
    }

    /** 没人再说话：没有新证据，1.2 秒后就算作废，不会一直压着。 */
    @Test fun silenceLetsTheVerdictRunOut() {
        likeness = 0.05f
        hear(GateKit.talk(200))
        hear(GateKit.room(130))
        assertEquals(Speaker.WATCHING, listener.speaker)
        assertEquals(VerdictBoard.PASS, verdict(0))
    }

    /** 旁路堆满了：主路那边丢得干脆，旁路发现号对不上，就从断口后面重新听，断口前的判断管不到后面。 */
    @Test fun aFullTapDropsWithoutWaitingAndTheListenerStartsOver() {
        likeness = 0.05f
        hear(GateKit.talk(200))
        assertEquals(Speaker.OTHER, listener.speaker)
        mic.say(GateKit.talk(200, seed = 3L))
        assertEquals("只存得下 ${SideListener.TAP_SLOTS} 格，其余当场丢掉", 200L - SideListener.TAP_SLOTS, tap.overrunCount())
        val calls = net.calls.get()
        listener.turn(50, 0)
        assertEquals("堆了 2.4 秒也只追最新的一窗", calls + 1, net.calls.get())
        hear(GateKit.talk(1, seed = 6L))
        assertEquals("缺了一截，前面的不算数", Speaker.WATCHING, listener.speaker)
        assertEquals(VerdictBoard.PASS, verdict(0))
        hear(GateKit.talk(70, seed = 7L))
        assertEquals("没听满 1.5 秒之前不下判断", calls + 1, net.calls.get())
    }

    @Test fun aNewStretchOfRecordingForgetsTheOldOne() {
        likeness = 0.05f
        hear(GateKit.talk(200))
        mic.clock.broke()
        hear(GateKit.talk(1))
        assertEquals(Speaker.WATCHING, listener.speaker)
        assertEquals(VerdictBoard.PASS, verdict(0))
        assertEquals("换麦克风以前录到的那些，判断还在", VerdictBoard.PRESS, board.look(mic.end - (1L shl 40) - 5 * FRAME))
    }

    @Test fun aSlowPhoneListensLessOftenAndThenGivesUp() {
        costNs = 150_000_000L
        hear(GateKit.talk(80 + 20 + 20))
        assertEquals(3, net.calls.get())
        assertNull("先听得稀一点", end)
        hear(GateKit.talk(74, seed = 3L))
        assertEquals("改成每半秒一次", 5, net.calls.get())
        hear(GateKit.talk(1, seed = 4L))
        assertEquals("还是跟不上就这次不过滤了", SideListener.End.TOO_SLOW, end)
    }

    @Test fun oneHiccupIsForgiven() {
        for (i in 0 until 30) {
            costNs = if (i % 3 == 2) 1_000_000L else 150_000_000L
            hear(GateKit.talk(20, seed = i.toLong()))
        }
        assertNull(end)
    }

    @Test fun aModelThatKeepsFailingEndsTheSessionButOneFailureDoesNot() {
        broken = 2
        hear(GateKit.talk(300))
        assertNull(end)
        assertEquals("好了就接着认", Speaker.OWNER, listener.speaker)
        likeness = Float.NaN
        hear(GateKit.talk(60, seed = 8L))
        assertEquals(SideListener.End.CANNOT, end)
    }

    @Test fun aHotPhoneStopsAtOnce() {
        assertNull(listener.turn(50, 2))
        assertEquals(SideListener.End.TOO_HOT, listener.turn(50, 3))
    }

    /** 太安静、破音的窗连模型都不跑。 */
    @Test fun unusableWindowsAreNotJudged() {
        hear(GateKit.room(200))
        assertEquals(0, net.calls.get())
        hear(GateKit.talk(100).also { for (i in it.indices step 90) it[i] = 1f })
        assertEquals(0, net.calls.get())
    }

    @Test fun nothingHeardIsLeftBehind() {
        hear(GateKit.talk(200))
        assertTrue(net.features!!.any { it != 0f })
        listener.wipe()
        assertTrue("本人的那份", owner.all { it == 0f })
        assertTrue("最后一次的声谱", net.features!!.all { it == 0f })
    }
}
