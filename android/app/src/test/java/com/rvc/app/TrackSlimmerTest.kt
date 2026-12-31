/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-215：有线耳机上把声卡缓冲收小；出一点问题就放回去，这次变声不再收。 */
class TrackSlimmerTest {
    /** 一台照要求给的声卡。 */
    private class Card(stock: Int = 9_600, burst: Int = 192, val slimmer: TrackSlimmer = TrackSlimmer(stock, burst, 48_000)) {
        var frames = stock
        val asked = ArrayList<Int>()
        var wired = true
        var writing = true
        var underruns = 0

        fun begin() = take(slimmer.begin(wired))

        /** 过 [halves] 个半秒。 */
        fun pass(halves: Int, turn: Int = 1) = repeat(halves) { take(slimmer.check(wired, writing, underruns, turn)) }

        private fun take(ask: Int) {
            if (ask == 0) return
            asked += ask
            frames = ask
            slimmer.answered(ask, ask, ask)
        }
    }

    @Test fun wiredStartsSmallAndGoesOneStepFurtherAfterACleanMinute() {
        val card = Card()
        card.begin()
        assertEquals("还没开始放，一步到 120 毫秒", listOf(5_760), card.asked)
        card.pass(TrackSlimmer.SETTLE + TrackSlimmer.MINUTE - 1)
        assertEquals("不到一分钟不动", 5_760, card.frames)
        card.pass(20)
        assertEquals("80 毫秒", 3_840, card.frames)
        var last = 5_760
        for (ask in card.asked.drop(1)) {
            assertTrue("正在放，一次最多收 10 毫秒：$last → $ask", last - ask in 1..480)
            assertEquals("按声卡一次取的整数倍", 0, ask % 192)
            last = ask
        }
        card.pass(1_000)
        assertEquals("不再往下", 3_840, card.frames)
    }

    @Test fun sizesAreRoundedUpToWhatTheCardTakesAtOnce() {
        val card = Card(burst = 256)
        card.begin()
        assertEquals(5_888, card.frames)
    }

    @Test fun bluetoothSpeakerAndUnknownRoutesAreLeftAlone() {
        val card = Card()
        card.wired = false
        card.begin()
        card.pass(1_000)
        assertTrue(card.asked.isEmpty())
    }

    /** 声卡一次取 20 毫秒的，收一步就要多等 20 毫秒，注入那头会听出来。 */
    @Test fun aCardThatTakesBigBitesOrSaysNothingIsLeftAlone() {
        for (burst in listOf(960, 0, -1)) {
            val card = Card(burst = burst)
            card.begin()
            card.pass(1_000)
            assertTrue("$burst", card.asked.isEmpty())
        }
        val unknown = Card(stock = -1)
        unknown.begin()
        unknown.pass(100)
        assertTrue(unknown.asked.isEmpty())
        val small = Card(stock = 4_800)
        small.begin()
        assertTrue("本来就比第一档小", small.asked.isEmpty())
    }

    @Test fun twoUnderrunsInAMinuteGoBackOneStepAndLock() {
        val card = Card()
        card.begin()
        card.pass(TrackSlimmer.SETTLE + TrackSlimmer.MINUTE + 20)
        assertEquals(3_840, card.frames)
        card.asked.clear()
        card.underruns = 1
        card.pass(50)
        assertTrue("一次还不动", card.asked.isEmpty())
        card.underruns = 2
        card.pass(1)
        assertTrue("一点一点放大", card.frames in 3_841..4_416)
        card.pass(10)
        assertEquals("回到上一档，不是一下子回到最大", 5_760, card.frames)
        assertEquals(TrackSlimmer.Stop.UNDERRUN, card.slimmer.stop)
        card.pass(1_000)
        assertEquals("这次变声不再收", 5_760, card.frames)
        assertTrue(card.slimmer.describe(), card.slimmer.describe() == "收到 120ms 这一档，不再收（一分钟里声卡断了两次流）")
    }

    @Test fun underrunsMoreThanAMinuteApartAreNotTrouble() {
        val card = Card()
        card.begin()
        repeat(5) {
            card.underruns++
            card.pass(TrackSlimmer.MINUTE + 5)
        }
        assertNull(card.slimmer.stop)
    }

    /** 静音时没人往声卡里写，次数自己会涨。 */
    @Test fun underrunsWhileMutedDoNotCount() {
        val card = Card()
        card.begin()
        card.pass(30)
        card.writing = false
        card.underruns = 40
        card.pass(10)
        card.writing = true
        card.underruns = 43
        card.pass(TrackSlimmer.SETTLE)
        card.pass(30)
        assertNull(card.slimmer.stop)
        assertEquals(5_760, card.frames)
    }

    @Test fun twoMissedBeatsInARowGoAllTheWayBackFromTheFirstStep() {
        val card = Card()
        card.begin()
        card.pass(TrackSlimmer.SETTLE + 5)
        card.slimmer.beat(dry = true)
        card.slimmer.beat(dry = false)
        card.slimmer.beat(dry = true)
        card.pass(1)
        assertNull("零散缺一拍不算", card.slimmer.stop)
        repeat(2) { card.slimmer.beat(dry = true) }
        card.pass(1)
        assertEquals(TrackSlimmer.Stop.DRY, card.slimmer.stop)
        card.pass(20)
        assertEquals(9_600, card.frames)
        card.pass(1_000)
        assertEquals(9_600, card.frames)
    }

    /** 换引擎、刚开始那几秒缺拍是常事。 */
    @Test fun missedBeatsRightAfterANewEngineDoNotCount() {
        val card = Card()
        card.begin()
        card.pass(30)
        repeat(5) { card.slimmer.beat(dry = true) }
        card.pass(1, turn = 2)
        card.pass(30, turn = 2)
        assertNull(card.slimmer.stop)
    }

    @Test fun unpluggingGivesItAllBackAndPluggingInStartsOver() {
        val card = Card()
        card.begin()
        card.pass(30)
        card.wired = false
        card.pass(1)
        assertTrue("还在放就一点一点来", card.frames in 5_761..6_336)
        card.writing = false
        card.pass(1)
        assertEquals("拔耳机时本机会先静音，声卡空着，一步到位", 9_600, card.frames)
        card.writing = true
        card.pass(200)
        assertEquals(9_600, card.frames)
        card.wired = true
        card.pass(TrackSlimmer.SETTLE + 20)
        assertEquals("插回来，稳定几秒再收", 5_760, card.frames)
    }

    @Test fun aSystemThatRefusesIsNotAskedAgain() {
        val refuses = TrackSlimmer(9_600, 192, 48_000)
        assertEquals(5_760, refuses.begin(wired = true))
        refuses.answered(5_760, result = -3, readBack = 9_600)
        repeat(1_000) { assertEquals(0, refuses.check(wired = true, writing = true, underruns = 0, turn = 1)) }
        assertEquals(TrackSlimmer.Stop.REFUSED, refuses.stop)
        assertEquals(9_600, refuses.frames)

        val other = TrackSlimmer(9_600, 192, 48_000)
        other.answered(other.begin(wired = true), result = 7_000, readBack = 7_000)
        assertEquals("给的不是要的：放回去", 7_576, other.check(wired = true, writing = true, underruns = 0, turn = 1))
        other.answered(7_576, result = 7_000, readBack = 7_000)
        repeat(100) { assertEquals("连放回也不照着给，就停在那里", 0, other.check(wired = true, writing = true, underruns = 0, turn = 1)) }
    }
}
