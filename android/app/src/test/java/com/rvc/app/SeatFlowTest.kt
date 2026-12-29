/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 在三席之间走动：同一时刻只有一次操作；决定走时报一声，停稳了才算到；没走成的，什么都不报。 */
class SeatFlowTest {
    /** 假的横轨：滑动停在半路，等单测说走完才走完。 */
    private class Rail(override var at: Float = 0f) : SeatRail {
        val log = ArrayList<String>()
        var gliding: Pair<Int, CompletableDeferred<Unit>>? = null
        var holding = 0

        /** 拖着的时候横轨被别的滚动抢走。 */
        var stolen = false

        override suspend fun follow(wanted: ReceiveChannel<Float>) {
            holding++
            try {
                for (want in wanted) {
                    if (stolen) throw CancellationException("被抢")
                    at = want
                }
            } finally {
                holding--
            }
        }

        override suspend fun glide(seat: Int, velocity: Float) {
            log += "滑到 $seat"
            pushed = velocity
            val gate = CompletableDeferred<Unit>()
            gliding = seat to gate
            try {
                gate.await()
            } finally {
                if (gliding?.second === gate) gliding = null
            }
            at = seat.toFloat()
        }

        var pushed = 0f

        override suspend fun jump(seat: Int) {
            log += "跳到 $seat"
            at = seat.toFloat()
        }

        /** 滑动走到 [part]（1 是走完）。 */
        fun play(part: Float = 1f) {
            val (seat, gate) = checkNotNull(gliding) { "没有在滑" }
            if (part < 1f) at += (seat - at) * part else {
                gliding = null
                gate.complete(Unit)
            }
        }
    }

    private val scope = CoroutineScope(Dispatchers.Unconfined + Job())
    private val rail = Rail()
    private var calm = false
    private val told = ArrayList<String>()
    private val built = sortedSetOf(0)
    private val flow = SeatFlow(0, 3, rail, scope) { calm }.also {
        it.onReach = { seats -> built.addAll(seats) }
        it.onLeave = { to -> told += "要去 $to" }
        it.onHome = { seat, byHand -> told += if (byHand) "到 $seat，震一下" else "到 $seat" }
    }

    @After fun close() = scope.cancel()

    private fun resting(seat: Int) {
        assertEquals(seat, flow.home)
        assertEquals("停在整整的一席上", seat.toFloat(), flow.at, 0f)
        assertFalse(flow.busy)
        assertFalse(flow.leaving)
        assertEquals("手放开了横轨", 0, rail.holding)
    }

    @Test fun aTapLeavesAtOnceButArrivesOnlyWhenItStops() {
        flow.go(1, byHand = true)
        assertEquals("决定走的那一刻就报", listOf("要去 1"), told)
        assertTrue(flow.leaving && flow.busy)
        assertEquals("路上还算在原来那一席，读屏的选中不变", 0, flow.home)
        rail.play(.6f)
        assertEquals("快到了也不算到", listOf("要去 1"), told)
        rail.play()
        assertEquals(listOf("要去 1", "到 1，震一下"), told)
        resting(1)
    }

    /** 从第一席点第三席：路过的那一页不搭、不报、不停。 */
    @Test fun goingAcrossNeverStopsAtTheMiddlePage() {
        flow.go(2, byHand = true)
        rail.play(.5f)
        assertEquals(1f, flow.at, 0f)
        rail.play()
        assertEquals(listOf("要去 2", "到 2，震一下"), told)
        assertEquals("中间那页没有因此被搭起来", setOf(0, 2), built.toSet())
        resting(2)
    }

    @Test fun tappingWhereYouAreDoesNothing() {
        flow.go(0, byHand = true)
        assertEquals(emptyList<String>(), told + rail.log)
        assertFalse(flow.busy)
    }

    @Test fun draggingPartWayAndBackTellsNobody() {
        for (part in listOf(.25f, .5f)) {
            val drag = flow.grab(reach = 1)
            drag.by(part)
            assertEquals("页面和胶囊都在手指底下", part, flow.at, 0f)
            assertFalse("没松手就没有离开", flow.leaving)
            drag.letGo(0f)
            rail.play()
            resting(0)
        }
        assertEquals("试听、刷新都不受打扰", emptyList<String>(), told)
    }

    @Test fun draggingPastHalfTurnsThePage() {
        flow.grab(reach = 1).run { by(.75f); letGo(0f) }
        assertEquals(listOf("要去 1"), told)
        assertTrue(flow.leaving)
        rail.play()
        assertEquals(listOf("要去 1", "到 1，震一下"), told)
        resting(1)
    }

    @Test fun aSwipeReachesOneNeighbourOnly() {
        val drag = flow.grab(reach = 1)
        drag.by(1.9f)
        assertEquals("手再长也只到隔壁", 1f, flow.at, 0f)
        drag.by(-3f)
        assertEquals("头上没有更前面的了", 0f, flow.at, 0f)
        drag.cancel()
        rail.play()
        assertEquals("要用到的先搭好", setOf(0, 1), built.toSet())
    }

    @Test fun theBarCanBeDraggedAllTheWay() {
        val drag = flow.grab(reach = 3)
        drag.by(1.6f)
        assertEquals(1.6f, flow.at, 0f)
        assertEquals(setOf(0, 1, 2), built.toSet())
        drag.letGoOnBar(0f)
        rail.play()
        assertEquals(listOf("要去 2", "到 2，震一下"), told)
        resting(2)
    }

    /** 返回手势、来电话、第二根手指、弹层盖上来：回到原处，谁都不惊动。松过手以后再来的收尾，也不能把它拉回去。 */
    @Test fun anInterruptedDragGoesHome() {
        val lost = flow.grab(reach = 1)
        lost.by(.9f)
        flow.abandon()
        lost.by(.2f)
        assertEquals("不算数以后，手再动也没用", .9f, flow.at, 0f)
        rail.play()
        resting(0)

        val done = flow.grab(reach = 1)
        done.by(.9f)
        done.letGo(0f)
        done.cancel()
        flow.abandon()
        rail.play()
        resting(1)
    }

    /** 还在滑就又点了别处：旧的作废，从眼下接着走，不跳；只报最后真正到的那一席。 */
    @Test fun aNewTapTakesOverFromWhereThePageIs() {
        flow.go(2, byHand = true)
        rail.play(.4f)
        val here = flow.at
        flow.go(1, byHand = true)
        assertEquals("不跳", here, flow.at, 0f)
        rail.play()
        assertEquals(listOf("要去 2", "要去 1", "到 1，震一下"), told)
        assertEquals(listOf("滑到 2", "滑到 1"), rail.log)
        resting(1)
    }

    @Test fun changingYourMindHalfwayReturnsHomeQuietly() {
        flow.go(1, byHand = true)
        rail.play(.5f)
        flow.go(0, byHand = true)
        assertTrue("还没停稳，哪一页都不算打开着", flow.leaving)
        rail.play()
        assertEquals("没到过第二席", listOf("要去 1"), told)
        resting(0)
    }

    /** 甩出去还没停就又按住：从手指按住的地方接着拖。 */
    @Test fun catchingAMovingPageContinuesFromThere() {
        flow.go(2, byHand = true)
        rail.play(.7f)
        val caught = flow.at
        val drag = flow.grab(reach = 1)
        assertEquals(1.4f, caught, .0001f)
        drag.by(-.1f)
        assertEquals(caught - .1f, flow.at, .0001f)
        drag.letGo(-2f)
        rail.play()
        assertEquals("往回甩，回到手底下的这一席", 1, flow.home)
        assertEquals(listOf("要去 2", "要去 1", "到 1，震一下"), told)
    }

    /** 连着快甩两下，走两页：第二下从手底下的那一席算，不会被当成还在第一席。 */
    @Test fun twoQuickFlicksTurnTwoPages() {
        flow.grab(reach = 1).run { by(.3f); letGo(4f) }
        rail.play(.8f)
        flow.grab(reach = 1).run { by(.2f); letGo(4f) }
        rail.play()
        resting(2)
        assertEquals("第二席只是路过", listOf("要去 1", "要去 2", "到 2，震一下"), told)
    }

    @Test fun theHandsSpeedCarriesOnlyTheWayItGoes() {
        flow.grab(reach = 1).run { by(.3f); letGo(3f) }
        assertEquals(3f, rail.pushed, 0f)
        rail.play()
        flow.grab(reach = 1).run { by(.2f); letGo(-.5f) }
        assertEquals("往回弹，方向一致才带着劲儿", -.5f, rail.pushed, 0f)
        rail.play()
        flow.grab(reach = 1).run { by(.2f); letGo(.5f) }
        assertEquals("没甩动又要往回走，手上的劲儿不带进去", 0f, rail.pushed, 0f)
        rail.play()
        resting(1)
    }

    @Test fun reducedMotionChangesPagesWithoutSliding() {
        calm = true
        flow.go(2, byHand = true)
        assertEquals(listOf("跳到 2"), rail.log)
        assertEquals(listOf("要去 2", "到 2，震一下"), told)
        flow.grab(reach = 1).run { by(-.8f); letGo(0f) }
        assertEquals("拖的时候还是跟着手，松手直接到", listOf("跳到 2", "跳到 1"), rail.log)
        resting(1)
    }

    /** 打开机架、工坊：正在换席就先停回原来那一席，工具页不会盖在两页中间。 */
    @Test fun aToolPageFreezesThePagesWhereTheyWere() {
        flow.go(1, byHand = true)
        rail.play(.5f)
        flow.go(flow.home, byHand = false, snap = true)
        resting(0)
        assertEquals(listOf("要去 1"), told)
    }

    /** 滚动被别的东西抢走了一下：照样走完，不会停在两页中间、哪一页都打不开。 */
    @Test fun aStolenGlideStillArrives() {
        flow.go(1, byHand = false)
        rail.gliding!!.second.completeExceptionally(CancellationException("被抢"))
        resting(1)
        assertEquals(listOf("滑到 1", "跳到 1"), rail.log)
        assertEquals("不是人点的就不震", listOf("要去 1", "到 1"), told)
    }

    @Test fun aStolenDragStillEndsWhenTheFingerLifts() {
        val drag = flow.grab(reach = 1)
        drag.by(.3f)
        rail.stolen = true
        drag.by(.6f)
        assertTrue("手还没松", flow.busy)
        drag.letGo(0f)
        rail.play()
        resting(1)
    }

    @Test fun readersStepOneSeatAtATimeAndStopAtTheEnds() {
        assertFalse(flow.step(-1))
        assertTrue(flow.step(1))
        rail.play()
        assertTrue(flow.step(1))
        rail.play()
        assertFalse(flow.step(1))
        resting(2)
    }

    /** 随便怎么点、怎么拖、怎么打断：停下来以后一定整整地停在一席上，报到的都报过要走。 */
    @Test fun noSequenceLeavesItBetweenPages() {
        val random = java.util.Random(197)
        repeat(300) {
            var drag: SeatFlow.Drag? = null
            repeat(25) {
                when (random.nextInt(8)) {
                    0, 1 -> flow.go(random.nextInt(3), byHand = true)
                    2 -> drag = flow.grab(reach = 1 + 2 * random.nextInt(2))
                    3 -> drag?.by(random.nextFloat() * 4f - 2f)
                    4 -> drag?.letGo(random.nextFloat() * 6f - 3f)
                    5 -> drag?.letGoOnBar(0f)
                    6 -> flow.abandon()
                    else -> if (rail.gliding != null) rail.play(listOf(.3f, 1f)[random.nextInt(2)])
                }
                assertTrue(flow.at in 0f..2f)
                assertTrue("最多一只手抓着横轨", rail.holding <= 1)
            }
            drag?.cancel()
            flow.go(flow.home, byHand = false)
            while (flow.busy) rail.play()
            resting(flow.home)
        }
        told.filter { it.startsWith("到") }.forEach { arrived -> assertTrue("要去 ${arrived[2]}" in told) }
    }
}
