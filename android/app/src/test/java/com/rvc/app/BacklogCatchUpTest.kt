/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-215：拿真的播放环和真的出口跑，只有时间是假的。引擎 300 毫秒一段，说话的块算 185 毫秒才送到，停顿块马上送到；
 * 播放 20 毫秒取一拍。说话的每个样本都编了号，少一个、改一个都看得出来。
 */
class BacklogCatchUpTest {
    private class Show(
        val blocks: Int,
        val speaks: (Int) -> Boolean = { it % 14 < 9 },
        /** 这一段比平常再晚多少毫秒。 */
        val lateMs: (Int) -> Int = { 0 },
        /** 一开始就多排着多少毫秒。 */
        val backlogMs: Int = 440,
        val music: (Long) -> Boolean = { false },
        val policy: Boolean = true,
    ) {
        val catchUp = BacklogCatchUp(RATE, BEAT)
        /** 说话的块写进来之前，环里排着多少毫秒。 */
        val reserve = ArrayList<Int>()
        val cutAt = ArrayList<Long>()
        val dryAt = ArrayList<Long>()
        private var said = 0
        private var heard = 0
        private var wrong: String? = null

        /** 说话的第 [n] 个样本是多少；离零很远，和静音分得开。 */
        private fun word(n: Int) = 0.1f + (n % 7_919) / 10_000f

        fun run(): Show {
            var now = 0L
            val outlet = VoiceOutlet(OutputSpscRing()) { now * 1_000_000L }
            val mark = VoiceOutlet.QueueMark()
            outlet.admit("引擎")
            if (backlogMs > 0) {
                mark.idleNext()
                outlet.write("引擎", FloatArray(backlogMs * RATE / 1000), mark)
            }
            var dueAt = 0L
            val times = LongArray(blocks) { k ->
                dueAt = maxOf(dueAt, (k + 1) * 300L + (if (speaks(k)) 185 else 2) + lateMs(k))
                dueAt
            }
            now = times[0]
            var next = 0
            val beat = FloatArray(BEAT)
            while (next < blocks) {
                while (next < blocks && times[next] <= now) {
                    val speech = speaks(next)
                    val block = FloatArray(HOP) { if (speech) word(said++) else 0f }
                    if (!speech) mark.idleNext()
                    outlet.write("引擎", block, mark)
                    if (speech) reserve += mark.before * 1000 / RATE
                    next++
                }
                val move = if (!policy || !catchUp.wants) 0 else catchUp.consider(
                    quiet = outlet.quietAhead(catchUp.lookahead, BacklogCatchUp.QUIET_PEAK), alone = !music(now),
                )
                val held = move == BacklogCatchUp.HOLD && outlet.hold(beat)
                val got = if (held) BEAT else outlet.read(beat, move.coerceAtLeast(0))
                if (outlet.skipped > 0) cutAt += now
                if (got < BEAT) dryAt += now
                for (v in beat) if (v > 0.05f) {
                    if (v != word(heard) && wrong == null) wrong = "第 $heard 个样本：说的 ${word(heard)}，放的 $v"
                    heard++
                }
                if (held) catchUp.held() else catchUp.played(outlet.skipped, got < BEAT)
                outlet.tell(catchUp)
                now += 20
            }
            return this
        }

        /** 放出来的就是说过的，一个不少、一个没变。最后一段还没放完，所以只比放过的。 */
        fun assertEveryWordIntact() {
            assertNull(wrong)
            assertTrue("说了 $said，放了 $heard", heard in said - 4 * HOP..said)
        }
    }

    /** 对照：不裁的话，断过一次声攒下的 440 毫秒一直都在。 */
    @Test fun withoutItTheBacklogStaysForever() {
        val show = Show(400, policy = false).run()
        assertEquals(440, show.reserve.first())
        assertEquals(440, show.reserve.last())
        assertTrue(show.dryAt.isEmpty())
    }

    @Test fun theBacklogGoesAwayInPausesAndNotOneWordIsTouched() {
        val show = Show(500).run()
        assertEquals(440, show.reserve.first())
        assertEquals("留下 80 毫秒", 80, show.reserve.last())
        assertTrue("没有因此断过", show.dryAt.isEmpty())
        show.assertEveryWordIntact()
        assertEquals("裁掉的正好是多出来的", 360L, show.catchUp.cutSamples * 1000 / RATE)
        assertEquals("一次 5 毫秒", 72, show.catchUp.cuts)
        for (i in show.cutAt.indices) {
            val within = show.cutAt.count { it in show.cutAt[i] until show.cutAt[i] + 1_000 }
            assertTrue("一秒里裁了 $within 次", within * 5 <= 20)
        }
    }

    @Test fun someoneWhoNeverPausesIsNeverCut() {
        val show = Show(300, speaks = { true }).run()
        assertEquals(0, show.catchUp.cuts)
        assertEquals(440, show.reserve.last())
        show.assertEveryWordIntact()
    }

    /** 跟着伴奏唱：裁了人声，后面的就和伴奏错开了。 */
    @Test fun nothingIsCutWhileMusicPlays() {
        val stop = 200 * 300L
        val show = Show(500, music = { it < stop }).run()
        assertTrue("放着的时候一次都没裁", show.cutAt.none { it < stop })
        assertEquals("停了再裁", 80, show.reserve.last())
        show.assertEveryWordIntact()
    }

    /** 停顿块来得早，看着像多排了 180 多毫秒。照那个数裁，下一句开头就断。 */
    @Test fun theFirstWordAfterALongSilenceIsNotLost() {
        val show = Show(700, speaks = { if (it in 200 until 500) false else it % 14 < 9 }).run()
        assertTrue("断在 ${show.dryAt}", show.dryAt.isEmpty())
        assertTrue("最少还剩 ${show.reserve.min()} 毫秒", show.reserve.min() >= 80)
        show.assertEveryWordIntact()
    }

    /** 晚到的那一段后面紧跟着停顿块，两段挤在同一拍里到：晚了多少还是得知道。 */
    @Test fun aLateBlockFollowedByAPauseIsStillNoticed() {
        val show = Show(120, lateMs = { if (it == 50) 200 else 0 }).run()
        assertEquals(200, show.catchUp.latest * 1000 / RATE)
    }

    @Test fun aDeviceThatIsSometimesLateKeepsMore() {
        val show = Show(700, lateMs = { if (it % 100 == 50) 200 else 0 }).run()
        assertTrue("断在 ${show.dryAt}", show.dryAt.isEmpty())
        assertEquals("最晚 200，再加一拍", 220, show.catchUp.target * 1000 / RATE)
        assertEquals(220, show.reserve.last())
        show.assertEveryWordIntact()
    }

    /** 手机慢慢变热，每段多算一毫秒：前后两段比不出来，余量却一直在少。 */
    @Test fun whenTheDeviceSlowsDownTheReserveIsPutBackBeforeItRunsOut() {
        val heat = { k: Int -> if (k % 14 < 9) (k - 250).coerceIn(0, 150) else 0 }
        val show = Show(700, lateMs = heat).run()
        assertTrue("先裁过", show.catchUp.cuts > 0)
        assertTrue("在停顿里补了几拍", show.catchUp.holds > 0)
        assertTrue("断在 ${show.dryAt}", show.dryAt.isEmpty())
        assertTrue("最后又有余量了：${show.reserve.last()}", show.reserve.last() >= 40)
        show.assertEveryWordIntact()
    }

    /** 一段比一段晚一点，单看哪两段都不算晚。 */
    @Test fun smallDelaysThatAddUpAreCountedTogether() {
        val catchUp = BacklogCatchUp(RATE, BEAT)
        for (k in 0 until 40) catchUp.arrived(9_600, (k + 1L) * HOP, (k * 300L + k * 25L) * 1_000_000L)
        assertEquals("连着八段各晚 25 毫秒", 200 * RATE / 1000, catchUp.latest)
        assertEquals(220 * RATE / 1000, catchUp.target)
        assertFalse(catchUp.wants)
    }

    /** 三段都多出来才算数；裁完到了目标就停，不会一会儿裁一会儿不裁。 */
    @Test fun oneHighReadingIsNotEnough() {
        val catchUp = BacklogCatchUp(RATE, BEAT)
        var k = 0L
        fun arrive(beforeMs: Int) = catchUp.arrived(beforeMs * RATE / 1000, ++k * HOP, k * 300_000_000L)
        repeat(20) { arrive(80) }
        arrive(400)
        arrive(400)
        assertFalse(catchUp.wants)
        arrive(115)
        assertFalse("最少的那次只多一拍半", catchUp.wants)
        repeat(3) { arrive(120) }
        assertTrue(catchUp.wants)
        repeat(3) { assertEquals(if (it < 2) 0 else 240, catchUp.consider(quiet = true, alone = true)) }
        catchUp.played(240, dry = false)
        repeat(BacklogCatchUp.SPACING - 1) {
            assertEquals("刚裁过，歇一会儿", 0, catchUp.consider(quiet = true, alone = true))
            catchUp.played(0, dry = false)
        }
        assertEquals("中间有一点声音就重新数", 0, catchUp.consider(quiet = false, alone = true))
    }

    /** 裁过以后连着缺两拍：第一次把目标放回裁之前，第二次这次变声就不再裁。 */
    @Test fun twiceInTroubleAfterCuttingAndItStopsForGood() {
        val catchUp = BacklogCatchUp(RATE, BEAT)
        var k = 0L
        fun arrive(beforeMs: Int) = catchUp.arrived(beforeMs * RATE / 1000, ++k * HOP, k * 300_000_000L)
        fun cutOnce(level: Int) {
            repeat(3) { arrive(level) }
            assertTrue(catchUp.wants)
            repeat(BacklogCatchUp.SPACING) { catchUp.played(0, dry = false) }
            var cut = 0
            repeat(4) { if (cut == 0) cut = catchUp.consider(quiet = true, alone = true) }
            assertEquals(240, cut)
            catchUp.played(cut, dry = false)
        }
        repeat(20) { arrive(80) }
        cutOnce(400)
        catchUp.played(0, dry = true)
        assertFalse("缺一拍就先停下", catchUp.wants)
        assertEquals("目标加一拍", 100 * RATE / 1000, catchUp.target)
        catchUp.played(0, dry = true)
        assertEquals(1, catchUp.strikes)
        assertEquals("这一轮裁了 5 毫秒，凑整一拍放回去", 120 * RATE / 1000, catchUp.target)
        assertFalse(catchUp.stopped)
        catchUp.played(0, dry = false)

        cutOnce(500)
        repeat(2) { catchUp.played(0, dry = true) }
        assertTrue(catchUp.stopped)
        repeat(5) { arrive(900) }
        assertFalse("排得再多也不裁了", catchUp.wants)
        assertTrue(catchUp.describe(), catchUp.describe().startsWith("这次变声不再裁：裁过之后连着缺拍 2 次"))
    }

    /** 刚开始、网络抖、别的应用抢占造成的断声不是裁出来的。算到它头上，最该裁的时候反而不裁了。 */
    @Test fun gapsItDidNotCauseAreNotHeldAgainstIt() {
        val catchUp = BacklogCatchUp(RATE, BEAT)
        repeat(50) { catchUp.played(0, dry = true) }
        assertEquals(0, catchUp.strikes)
        assertEquals(80 * RATE / 1000, catchUp.target)
        val show = Show(700, lateMs = { if (it == 30) 700 else 0 }, backlogMs = 0).run()
        assertTrue("那一次本来就要断", show.dryAt.isNotEmpty())
        assertEquals("断过之后又追了回来", 80, show.reserve.last())
        assertFalse(show.catchUp.stopped)
    }

    /** 换了引擎：旧引擎的快慢、旧引擎的余量都不作数。 */
    @Test fun aNewEngineIsMeasuredFromScratch() {
        val catchUp = BacklogCatchUp(RATE, BEAT)
        catchUp.onAir(1)
        for (k in 1L..20L) catchUp.arrived(24_000, k * HOP, k * 300_000_000L)
        catchUp.onAir(1)
        assertTrue("还是它，不重来", catchUp.wants)
        catchUp.onAir(2)
        assertFalse("旧的没裁完的，不能裁到新的头上", catchUp.wants)
        catchUp.arrived(24_000, 21L * HOP, 60_000_000_000L)
        assertEquals("隔了一分钟才开口，不算晚了一分钟", 0, catchUp.latest)
        for (k in 22L..23L) catchUp.arrived(24_000, k * HOP, 60_000_000_000L + (k - 21) * 300_000_000L)
        assertTrue("重新看够三段", catchUp.wants)
        catchUp.forget()
        assertFalse(catchUp.wants)
    }

    private companion object {
        const val RATE = 48_000
        const val BEAT = 960
        const val HOP = 14_400
    }
}
