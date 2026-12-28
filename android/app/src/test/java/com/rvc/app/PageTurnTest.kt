/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.LaunchedEffect
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 切页：什么时候都不会两页的字叠在一起，头一次打开也一样；连着点不跳；空闲时挨个把页面备好。 */
class PageTurnTest {
    private val pages = 0..4
    private fun visible(presence: (Int) -> Float) = pages.filter { PageFadePolicy.alpha(presence(it)) > .001f }

    /** 外壳里那一段：[PageTurn.stage] 一换就从头走一遍。 */
    private fun ComposeStage.drive(turn: PageTurn, reduceMotion: Boolean = false) =
        show { LaunchedEffect(turn.stage, reduceMotion) { turn.run(snap = reduceMotion) } }

    /** 走到停下来，[each] 每一帧看一眼。返回走了几帧。 */
    private fun ComposeStage.untilStill(turn: PageTurn, page: Int, each: () -> Unit = {}): Int {
        for (n in 1..200) {
            frame()
            each()
            if (turn.presence(page) == 1f) return n
        }
        throw AssertionError("停不下来：${pages.map(turn::presence)}")
    }

    @Test fun thereAreNeverTwoPagesInSight() {
        val random = Random(158)
        repeat(200) {
            var stage = PageStage.resting(0)
            repeat(12) {
                val cut = listOf(0f, 1f, random.nextFloat()).random(random)
                for (step in 0..20) assertTrue("最多看得见一页", visible { stage.presence(it, cut * step / 20) }.size <= 1)
                val before = pages.map { PageFadePolicy.alpha(stage.presence(it, cut)) }
                val next = random.nextInt(5)
                stage = stage.turn(next, cut)
                val after = pages.map { PageFadePolicy.alpha(stage.presence(it, 0f)) }
                val faint = PageFadePolicy.alpha(PageFadePolicy.FIRST_SIGHT)
                if (before.max() > faint + .001f) pages.forEach { assertEquals("又点了别的页，看得见的从眼下的样子接着走", before[it], after[it], .001f) }
                else if (before.max() < faint - .001f) assertEquals("屏上几乎是空的，就让新页马上露面", listOf(next), visible { stage.presence(it, 0f) })
                assertEquals("走完就只剩要去的那页", 1f, stage.presence(stage.active, 1f), 0f)
            }
        }
    }

    /** 真机上看到的那一下：新页头一次搭，搭的那几帧很慢，旧页还没淡完，新页已经整页亮着。 */
    @Test fun aPageOpenedForTheFirstTimeWaitsUnseen() = ComposeStage().use { stage ->
        val turn = PageTurn(0)
        stage.drive(turn)
        turn.to(4, fresh = true)
        assertEquals("刚搭好的那一刻还看不见", 0f to 1f, turn.presence(4) to turn.presence(0))
        for (slow in listOf(180_000_000L, 60_000_000L, 30_000_000L)) {
            stage.frame(slow)
            assertEquals("还在卡，旧页原样留着", listOf(0), visible(turn::presence))
            assertEquals(1f, turn.presence(0), 0f)
        }
        val seen = LinkedHashSet<List<Int>>()
        stage.untilStill(turn, 4) { seen.add(visible(turn::presence)) }
        assertEquals("旧页淡完，新页才出来", listOf(listOf(0), listOf(4)), seen.filter { it.isNotEmpty() })
    }

    @Test fun aPhoneThatNeverSmoothsOutStillGetsThere() = ComposeStage().use { stage ->
        val turn = PageTurn(0)
        stage.drive(turn)
        turn.to(1, fresh = true)
        var frames = 0
        while (turn.presence(1) < 1f) {
            stage.frame(50_000_000L)
            assertTrue(visible(turn::presence).size <= 1)
            assertTrue("不会一直等下去", ++frames < 16)
        }
    }

    @Test fun aPageOpenedBeforeStartsRightAway() = ComposeStage().use { stage ->
        val turn = PageTurn(0)
        stage.drive(turn)
        turn.to(1, fresh = false)
        val frames = stage.untilStill(turn, 1)
        assertTrue("150 毫秒走完，不多等：$frames 帧", frames in 15..23)
        turn.to(1, fresh = false)
        stage.frame()
        assertEquals("点自己这一席，什么都不动", 1f, turn.presence(1), 0f)
    }

    /** 前一次切页的动画这一帧还会再写一次进度，不能把刚开始的这一次往前推。 */
    @Test fun tappingAgainHalfwayNeverJumps() = ComposeStage().use { stage ->
        val turn = PageTurn(0)
        stage.drive(turn)
        turn.to(1, fresh = false)
        repeat(9) { stage.frame() }
        for (next in listOf(2, 0, 1)) {
            var last = pages.map { PageFadePolicy.alpha(turn.presence(it)) }
            turn.to(next, fresh = false)
            repeat(7) {
                assertTrue(visible(turn::presence).size <= 1)
                val now = pages.map { PageFadePolicy.alpha(turn.presence(it)) }
                pages.forEach { assertTrue("第 $it 页一帧跳了 ${last[it]} → ${now[it]}", kotlin.math.abs(now[it] - last[it]) < .34f) }
                last = now
                stage.frame()
            }
        }
        stage.untilStill(turn, 1)
        assertEquals(listOf(1), visible(turn::presence))
    }

    /** T-159 P2-3 的反例：变声切到音色，正好走到一半又点设置。以前三页全透明，要再走大半程设置才出来。 */
    @Test fun aThirdTapAtTheCrossingShowsTheNewPageAtOnce() {
        val crossing = PageStage.resting(0).turn(1, 1f)
        assertEquals("交接那一刻，两页都看不见", emptyList<Int>(), visible { crossing.presence(it, .5f) })
        val third = crossing.turn(2, .5f)
        for (step in 0..20) assertEquals("第三页从头到尾都看得见", listOf(2), visible { third.presence(it, step / 20f) })
        assertFalse("没有旧页可等", third.leaving)
        assertTrue("旧页还看得见时，照旧先等它", crossing.turn(2, .2f).leaving)
    }

    /** 怎么连点都不会空着屏：不管什么时候点、点几下、是不是头一次打开，连着几乎全透明的画面不超过两帧。 */
    @Test fun rapidTapsNeverLeaveTheScreenEmpty() {
        val random = Random(163)
        for (frame in listOf(8_333_333L, 16_666_667L)) repeat(60) { round ->
            ComposeStage().use { stage ->
                val turn = PageTurn(0)
                stage.drive(turn)
                stage.frame(frame)
                var empty = 0
                fun look() {
                    empty = if (pages.maxOf { PageFadePolicy.alpha(turn.presence(it)) } < .05f) empty + 1 else 0
                    assertTrue("第 $round 轮连着空了 $empty 帧", empty <= 2)
                }
                repeat(5) {
                    turn.to(random.nextInt(5), fresh = random.nextBoolean())
                    look()
                    repeat(random.nextInt(1, 14)) { stage.frame(frame); look() }
                }
                stage.untilStill(turn, turn.stage.active) { look() }
            }
        }
    }

    /** 点在交接处、新页又是头一次搭：搭的那几帧再慢，也不等，搭好就是看得见的。 */
    @Test fun aFreshPageDoesNotWaitBehindAnEmptyScreen() = ComposeStage().use { stage ->
        val turn = PageTurn(0)
        stage.drive(turn)
        turn.to(1, fresh = false)
        while (pages.maxOf { PageFadePolicy.alpha(turn.presence(it)) } > .1f) stage.frame(1_000_000L)
        turn.to(4, fresh = true)
        for (slow in listOf(180_000_000L, 60_000_000L, 30_000_000L)) {
            stage.frame(slow)
            assertEquals(listOf(4), visible(turn::presence))
        }
        assertTrue("没有另外等", stage.untilStill(turn, 4) <= 12)
    }

    @Test fun reducedMotionSwapsAtOnce() = ComposeStage().use { stage ->
        val turn = PageTurn(0)
        stage.drive(turn, reduceMotion = true)
        turn.to(3, fresh = true)
        stage.frame()
        stage.frame()
        assertEquals(listOf(3), visible(turn::presence))
        assertEquals(1f, turn.presence(3), 0f)
    }

    // ---- 趁空闲把页面备好 ----

    private fun prepared(opened: MutableSet<Int>, onPause: (Long) -> Unit = {}): List<String> = runBlocking {
        val log = ArrayList<String>()
        prepareInTurn(
            listOf(1, 4), ready = { it in opened },
            prepare = { opened += it; log += "搭 $it" },
            quiet = { log += "等空闲" },
            pause = { log += "歇 $it"; onPause(it) },
        )
        log
    }

    @Test fun heavyPagesArePreparedOneAtATime() {
        assertEquals("两页错开，每一页都等到空闲", listOf("歇 $PREPARE_AFTER_MS", "等空闲", "搭 1", "歇 $PREPARE_GAP_MS", "等空闲", "搭 4"), prepared(mutableSetOf(0)))
        assertEquals("已经打开过的不用备，也不为它白等", listOf("歇 $PREPARE_AFTER_MS", "等空闲", "搭 4"), prepared(mutableSetOf(0, 1)))
        assertEquals(emptyList<String>(), prepared(mutableSetOf(0, 1, 4)))
    }

    @Test fun aPageTheUserGotToFirstIsLeftAlone() {
        val opened = mutableSetOf(0)
        val log = prepared(opened) { if (it == PREPARE_AFTER_MS) opened += 1 }
        assertFalse("等的时候人自己点开了", "搭 1" in log)
        assertEquals(setOf(0, 1, 4), opened)
    }

    /** 正在切页时不在后台搭别的页，免得切到一半顿一下。 */
    @Test fun preparingWaitsForTheTurnToFinish() = ComposeStage().use { stage ->
        val turn = PageTurn(0)
        stage.drive(turn)
        turn.to(1, fresh = false)
        stage.frame()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        var still = false
        scope.launch { turn.settled(); still = true }
        repeat(5) { stage.frame() }
        assertFalse(still)
        stage.untilStill(turn, 1)
        stage.frame()
        assertTrue(still)
        scope.cancel()
    }
}
