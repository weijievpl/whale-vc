/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.rack.RackCompare.Order
import com.rvc.app.rack.RackCompare.Pick
import com.rvc.app.rack.RackCompare.Verdict
import com.rvc.app.rack.RackReadings.Match
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-205：「对比」按钮和盲听。 */
class RackCompareTest {
    private val plain = Order(RackSide.COMMITTED, false)
    private val dry = Order(RackSide.DRY, false)

    /** 从按下起每 8 毫秒问一次时间，[ms] 后松手；返回松手前最后听到的那一边。 */
    private fun RackCompare.hold(ms: Long, from: Long = 1_000): Order {
        press(from)
        for (t in 0 until ms step 8) tick(from + t)
        tick(from + ms)
        val during = order
        release(from + ms)
        return during
    }

    @Test fun aTapStaysAndAHoldComesBack() {
        val c = RackCompare()
        assertEquals("按住的时候还没到 180 毫秒，不变", plain, c.hold(179))
        assertEquals("点一下就停在另一边", dry, c.order)
        assertTrue(c.active)
        c.hold(20)
        assertEquals("再点一下回来", plain, c.order)
        for (ms in listOf(180L, 181L, 5_000L)) {
            assertEquals("按住 $ms 毫秒：临时听另一边", dry, c.hold(ms))
            assertEquals("松手回来，不再算点了一下", plain, c.order)
        }
        c.hold(20)
        assertEquals("停在干声时按住，临时听润色", plain, c.hold(400))
        assertEquals(dry, c.order)
    }

    @Test fun aLateTimerStillKnowsALongPress() {
        val c = RackCompare()
        c.press(0)
        assertFalse("主线程忙，没轮到问时间就松手了：不当成点了一下，也就没有变化", c.release(300))
        assertEquals(plain, c.order)
        c.press(1_000)
        assertFalse(c.tick(1_179))
        assertTrue(c.tick(1_180))
        assertFalse("只在到点的那一下说变了", c.tick(1_181))
        assertTrue("手势被抢走也要回来", c.cancel())
        assertEquals(plain, c.order)
        assertFalse("抢走之后再松手不算数", c.release(1_200))
        assertEquals(plain, c.order)
    }

    @Test fun quickReversalsAlwaysEndWhereTheyShould() {
        val c = RackCompare()
        repeat(41) { c.press(it * 100L); c.release(it * 100L + 30) }
        assertEquals("点了单数下", dry, c.order)
        c.choose(dry = false)
        assertEquals(plain, c.order)
        c.choose(dry = true)
        c.choose(dry = true)
        assertEquals("读屏直接选，选两次还是它", dry, c.order)
        c.reset()
        assertEquals(plain, c.order)
        assertFalse(c.active)
    }

    @Test fun theBlindTestHidesWhichIsWhichUntilAnswered() {
        for (first in listOf(true, false)) {
            val c = RackCompare { first }
            c.press(0)
            c.startBlind()
            assertTrue(c.blind && c.active)
            assertEquals(1, c.hearing)
            val one = c.order
            c.hear(2)
            val two = c.order
            assertEquals(2, c.hearing)
            assertEquals("一边一个，都配平", setOf(Order(RackSide.POLISHED, true), Order(RackSide.DRY, true)), setOf(one, two))
            assertEquals(if (first) RackSide.POLISHED else RackSide.DRY, one.side)
            c.hear(3)
            assertEquals("没有第三个", 2, c.hearing)
            assertThrows(IllegalStateException::class.java) { c.onDry }
            c.press(10)
            assertFalse("盲听时对比按钮不起作用", c.tick(900) || c.release(1_000))
            c.choose(dry = true)
            assertEquals(two, c.order)

            assertEquals(Verdict(first, prefersPolished = first, counts = true), c.answer(Pick.FIRST, Match.DONE))
            assertEquals("揭晓以后回到平时", plain, c.order)
            assertEquals(0, c.hearing)
            assertNull("没在盲听就没有答案", c.answer(Pick.FIRST, Match.DONE))
        }
    }

    @Test fun onlyMatchedListeningCounts() {
        for (match in Match.entries) {
            val c = RackCompare { true }
            c.startBlind()
            val verdict = c.answer(Pick.SECOND, match)!!
            assertEquals(match == Match.DONE, verdict.counts)
            assertEquals("选了 ②，② 是干声", false, verdict.prefersPolished)
        }
        val c = RackCompare { true }
        c.startBlind()
        assertNull("听不出来就是没有偏好", c.answer(Pick.SAME, Match.DONE)!!.prefersPolished)
        c.startBlind()
        c.reset()
        assertNull("离开这一页，这次作废", c.answer(Pick.FIRST, Match.DONE))
    }

    @Test fun theCoinIsFair() {
        val c = RackCompare()
        val first = (1..2_000).count { c.startBlind(); c.answer(Pick.SAME, Match.DONE)!!.firstWasPolished }
        assertTrue("① 是润色的次数：$first / 2000", first in 850..1_150)
    }
}
