/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import androidx.compose.runtime.MonotonicFrameClock
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-120：外形怎么从胶囊长成控制台，以及那条唯一的进度怎么走。动画用真的弹簧在 JVM 上逐帧跑。 */
class IslandMotionTest {

    private val width = 1120f
    private val height = 980f
    private val seed = IslandSeed(width = 660f, height = 140f, centerX = 500f)
    private val radius = 98f
    private val steps = (0..100).map { it / 100f }

    // ---------------------------------------------------------------- 外形

    @Test fun growsFromTheCapsuleToTheWholeWindow() {
        val small = IslandMorph.frame(0f, width, height, seed, radius)
        assertEquals("与胶囊同宽同高同位置", listOf(170f, 830f, 140f), listOf(small.left, small.right, small.bottom))
        assertEquals("胶囊是半圆头", 70f, small.radius, 0f)
        val full = IslandMorph.frame(1f, width, height, seed, radius)
        assertEquals("铺满窗口", listOf(0f, width, height, radius), listOf(full.left, full.right, full.bottom, full.radius))
        val frames = steps.map { IslandMorph.frame(it, width, height, seed, radius) }
        assertTrue("一路只长不缩", frames.zipWithNext().all { (a, b) -> b.width >= a.width && b.bottom >= a.bottom })
        assertTrue("从头到尾不出窗口，否则会被裁成直边", frames.all { it.left >= 0f && it.right <= width && it.bottom <= height })
        assertTrue("圆角从不超过短边的一半", frames.all { it.radius <= minOf(it.width, it.bottom) / 2f + .01f })
    }

    /** 弹簧会冲过头：超出的那一点折回来，外形轻轻回弹，而不是画到窗口外面。 */
    @Test fun overshootTurnsIntoASmallBounceInsideTheWindow() {
        assertEquals(.95f, IslandMorph.settle(1.05f), 1e-4f)
        assertEquals(0f, IslandMorph.settle(-.03f), 0f)
        val bounced = IslandMorph.frame(1.02f, width, height, seed, radius)
        assertTrue(bounced.width < width && bounced.width > width * .98f && bounced.right <= width)
    }

    @Test fun theCapsuleItselfShrinksIntoARoundHole() {
        val dot = IslandMorph.frame(0f, 660f, 140f, IslandSeed(100f, 100f), 105f)
        assertEquals("宽高相等、半径一半就是正圆", listOf(100f, 100f, 50f), listOf(dot.width, dot.bottom, dot.radius))
        assertEquals("圆心在胶囊正中，也就是挖孔正中", 330f, dot.centerX, 0f)
    }

    /** 两份内容从不同时出现；外形还小的时候控制台的字不露面。 */
    @Test fun capsuleTextLeavesBeforePanelContentArrives() {
        assertEquals(1f, IslandMorph.seedAlpha(0f), 0f)
        assertEquals(0f, IslandMorph.contentAlpha(0f), 0f)
        assertEquals(1f, IslandMorph.contentAlpha(1f), 0f)
        for (p in steps) assertTrue("进度 $p 时两份字叠在一起", IslandMorph.seedAlpha(p) == 0f || IslandMorph.contentAlpha(p) == 0f)
        assertEquals("缩没之前已经淡掉", 0f, IslandMorph.vanishAlpha(0f), 0f)
        assertEquals("离挖孔远的时候一直是实的", 1f, IslandMorph.vanishAlpha(.5f), 0f)
    }

    /** T-129：展开途中玻璃和胶囊的底叠在一起，合起来直直地从胶囊的浓度走到玻璃的浓度，不会中途忽然透一下。 */
    @Test fun theShellNeverThinsOutHalfway() {
        val capsule = 245 / 255f
        val panel = 224 / 255f
        val total = steps.map { p -> 1f - (1f - IslandMorph.underlay(p, capsule, panel)) * (1f - panel * p) }
        assertEquals("贴着挖孔时就是胶囊的底", capsule, IslandMorph.underlay(0f, capsule, panel), 1e-4f)
        assertEquals("撑满以后只剩玻璃", 0f, IslandMorph.underlay(1f, capsule, panel), 1e-4f)
        assertTrue("一路平稳", total.zipWithNext().all { (a, b) -> b <= a + 1e-4f } && total.all { it >= panel - 1e-4f })
        assertEquals("玻璃本身不透明时也不会除以零", 0f, IslandMorph.underlay(1f, 1f, 1f), 0f)
    }

    // ---------------------------------------------------------------- 节奏

    @Test fun longTravelsStopWithinHalfAPixel() {
        for (travel in listOf(200f, 900f, 1200f)) assertTrue(IslandMotionPolicy.threshold(travel) * travel <= .51f)
        assertEquals("路程为零也不会除以零", .004f, IslandMotionPolicy.threshold(0f), 0f)
        assertEquals("再远也有个底，动画总会结束", .0004f, IslandMotionPolicy.threshold(100_000f), 0f)
    }

    /** 每要一帧就往前走 1/120 秒。 */
    private class Frames : MonotonicFrameClock {
        var nanos = 0L
            private set
        val millis: Long get() = nanos / 1_000_000L

        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            yield()
            nanos += 8_333_333L
            return onFrame(nanos)
        }
    }

    /** 跑完 [block] 里启动的全部动画，返回一共走了多少毫秒。 */
    private fun play(block: suspend CoroutineScope.() -> Unit): Long = runBlocking {
        val clock = Frames()
        withContext(clock, block)
        clock.millis
    }

    private fun assertSmooth(seen: List<Float>) {
        assertTrue("至少走了十几帧：${seen.size}", seen.size > 12)
        val jump = seen.zipWithNext().maxOf { (a, b) -> abs(b - a) }
        assertTrue("相邻两帧最多差 $jump，看得出跳", jump < .12f)
    }

    @Test fun openingAndClosingAreSmoothAndEndExactly() {
        for ((from, to) in listOf(false to 1f, true to 0f)) {
            val motion = IslandMotion(reduced = false, arrived = from, fades = false)
            val seen = mutableListOf(motion.form)
            var arrivals = 0
            val took = play {
                motion.start(this)
                motion.go(to, 1200f, onFrame = { seen += motion.form }, onArrived = { arrivals++ })
            }
            assertSmooth(seen)
            assertEquals("停在终点上，不差零头", to, motion.form, 0f)
            assertEquals(1, arrivals)
            assertTrue("走了 $took ms，兜底定时器会先动手", took < IslandMotionPolicy.LEAVE_TIMEOUT_MS)
        }
    }

    /** T-129：眨眼就撑开九成；胶囊自己的出场也赶在备窗动手之前走完，两件事不会撞在一起掉帧。 */
    @Test fun openingIsQuickAndDoneBeforeThePrewarm() {
        val motion = IslandMotion(reduced = false, arrived = false, fades = false)
        val seen = mutableListOf<Float>()
        val took = play {
            motion.start(this)
            motion.go(1f, 700f, onFrame = { seen += motion.form }, onArrived = {})
        }
        val ms = seen.indexOfFirst { it >= .9f } * 1000 / 120
        assertTrue("$ms ms 才撑开九成", ms in 1..133)
        assertTrue("冲过头的那一点看着只是轻轻一弹：${seen.max()}", seen.max() in 1f..1.02f)
        assertTrue("胶囊 $took ms 才停稳", took < IslandPrewarmPolicy.DELAY_MS)
    }

    /** 走到一半改主意：从当前位置掉头，先前那一趟的「到了」不会再来，窗口也就不会被误拆。 */
    @Test fun changingItsMindTurnsAroundFromWhereItIs() {
        val motion = IslandMotion(reduced = false, arrived = false, fades = false)
        val seen = mutableListOf(0f)
        var opened = false
        var closed = false
        play {
            motion.start(this)
            motion.go(1f, 1200f, onFrame = { seen += motion.form }, onArrived = { opened = true })
            while (motion.form < .5f) yield()
            motion.go(0f, 1200f, onFrame = { seen += motion.form }, onArrived = { closed = true })
        }
        assertSmooth(seen)
        assertTrue(seen.max() in .5f..1f)
        assertFalse(opened)
        assertTrue(closed)
        assertEquals(0f, motion.form, 0f)
    }

    /** 窗口刚挂上、界面还没准备好时就要它走：先记着，准备好立刻走，而且只认最后一次。 */
    @Test fun aRequestBeforeTheInterfaceIsReadyIsNotLost() {
        val motion = IslandMotion(reduced = false, arrived = false, fades = true)
        val arrived = mutableListOf<Float>()
        motion.go(1f, 900f, onFrame = {}, onArrived = { arrived += 1f })
        motion.go(0f, 900f, onFrame = {}, onArrived = { arrived += 0f })
        assertEquals(0f, motion.form, 0f)
        play { motion.start(this) }
        assertEquals(listOf(0f), arrived)
    }

    /** 减弱动效：外形和位置一步到位，只剩一次短短的淡入淡出。 */
    @Test fun reducedMotionOnlyFades() {
        val motion = IslandMotion(reduced = true, arrived = false, fades = true)
        assertEquals("外形从第一帧起就是完整的", 1f, motion.form, 0f)
        assertEquals(0f, motion.alpha, 0f)
        val forms = mutableSetOf<Float>()
        val alphas = mutableListOf(0f)
        val took = play {
            motion.start(this)
            motion.go(1f, 1200f, onFrame = { forms += motion.form; alphas += motion.alpha }, onArrived = {})
        }
        assertEquals(setOf(1f), forms)
        assertTrue(alphas.zipWithNext().all { (a, b) -> b >= a } && alphas.last() == 1f)
        assertTrue("$took ms", took <= IslandMotionPolicy.FADE_MS + 20)
    }

    /** 接着胶囊的那一端一直是实的；什么也不留的时候才在挖孔边上淡掉。 */
    @Test fun onlyAVanishingIslandFades() {
        assertEquals(1f, IslandMotion(reduced = false, arrived = false, fades = false).alpha, 0f)
        assertEquals(0f, IslandMotion(reduced = false, arrived = false, fades = true).alpha, 0f)
        assertEquals(1f, IslandMotion(reduced = false, arrived = true, fades = true).alpha, 0f)
    }

    @Test fun safetyTimersAreOrdered() {
        assertTrue(IslandMotionPolicy.HANDOFF_MS < IslandMotionPolicy.FIRST_FRAME_TIMEOUT_MS)
        assertTrue(IslandMotionPolicy.FIRST_FRAME_TIMEOUT_MS < IslandMotionPolicy.LEAVE_TIMEOUT_MS)
        assertTrue("60 Hz 也至少留出两帧换手", IslandMotionPolicy.HANDOFF_MS >= 32L)
        assertTrue("新窗口先动起来，旧窗口随后才退下", IslandMotionPolicy.START_MS in 1L until IslandMotionPolicy.HANDOFF_MS)
    }
}
