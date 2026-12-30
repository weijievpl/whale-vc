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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 在三席之间走动：在页面上横滑，页面跟着手走；拖着胶囊时页面不动；点底栏、松开胶囊，页面和胶囊一起滑过去，胶囊从不往回跳。
 * 同一时刻只有一次操作；决定走时报一声，停稳了才算到；没走成的，什么都不报。
 */
class SeatFlowTest {
    /** 假的横轨：滑动停在半路，等单测说走完才走完。 */
    private class Rail : SeatRail {
        /** 页面到过的每一个位置。 */
        val moves = ArrayList<Float>()
        override var at = 0f
            set(value) {
                field = value
                moves += value
            }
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

        /** 换页要等一等的时候（另一个滚动还没收尾）。 */
        var wait: CompletableDeferred<Unit>? = null

        override suspend fun jump(seat: Int) {
            log += "换到 $seat"
            wait?.await()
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

    /** 胶囊自己滑的那一段，也等单测说走完才走完。 */
    private class Slip(var left: Float, val velocity: Float, val tell: (Float) -> Unit) {
        val gate = CompletableDeferred<Unit>()
    }

    private var slipping: Slip? = null

    private suspend fun slide(from: Float, velocity: Float, left: (Float) -> Unit) {
        val slip = Slip(from, velocity, left)
        slipping = slip
        try {
            slip.gate.await()
        } finally {
            if (slipping === slip) slipping = null
        }
    }

    /** 胶囊滑到 [part]（1 是滑完）。 */
    private fun slip(part: Float = 1f) {
        val now = checkNotNull(slipping) { "胶囊没有在滑" }
        if (part < 1f) {
            now.left *= 1f - part
            now.tell(now.left)
        } else {
            now.gate.complete(Unit)
        }
    }

    private val scope = CoroutineScope(Dispatchers.Unconfined + Job())
    private val rail = Rail()
    private var calm = false
    private val told = ArrayList<String>()
    private val built = sortedSetOf(0)
    private var passed = 0
    private val flow = SeatFlow(0, 3, rail, scope, { calm }, ::slide).also {
        it.onReach = { seats -> built.addAll(seats) }
        it.onLeave = { to -> told += "要去 $to" }
        it.onHome = { seat, byHand -> told += if (byHand) "到 $seat，震一下" else "到 $seat" }
        it.onPass = { passed++ }
    }

    @After fun close() = scope.cancel()

    private fun resting(seat: Int) {
        assertEquals(seat, flow.home)
        assertEquals("停在整整的一席上", seat.toFloat(), flow.at, 0f)
        assertFalse(flow.busy)
        assertFalse(flow.leaving)
        assertTrue("页面和胶囊都停好了", flow.still)
        assertEquals("手放开了横轨", 0, rail.holding)
    }

    /** 页面和胶囊都走完。 */
    private fun settle() {
        while (!flow.still) if (rail.gliding != null) rail.play() else slip()
    }

    /** T-210 点底栏：页面滑过去，胶囊同时动身，停稳了才算到。 */
    @Test fun aTapSlidesThePageAndTheDropletTogether() {
        flow.go(1, byHand = true)
        assertEquals(listOf("滑到 1") to listOf("要去 1"), rail.log to told)
        assertEquals("动身那一下谁也不跳", 0f to 0f, rail.at to flow.at)
        slip(.6f)
        assertEquals("胶囊不等页面", .6f, flow.at, .0001f)
        rail.play(.5f)
        assertEquals("页面走到哪里，都不拽胶囊", .6f, flow.at, .0001f)
        assertTrue("路上哪一页都不算打开着", flow.busy && flow.leaving && flow.home == 0)
        rail.play()
        assertEquals(listOf("要去 1", "到 1，震一下"), told)
        assertFalse("页面停好了就能点，不用等胶囊", flow.busy || flow.leaving)
        assertEquals("页面先到，胶囊也不跳", .6f, flow.at, .0001f)
        slip()
        resting(1)
    }

    /** 从一头点到另一头，来回都是：路过的那一页先搭好，不露空白；只报一次到达，不报路过的。 */
    @Test fun goingAcrossBuildsTheMiddlePageButNeverOpensIt() {
        for ((from, to) in listOf(0 to 2, 2 to 0)) {
            flow.go(from, byHand = false)
            settle()
            told.clear()
            built.clear()
            flow.go(to, byHand = true)
            assertEquals("动身之前就搭好了", setOf(0, 1, 2), built.toSet())
            rail.play(.5f)
            assertEquals("正从中间过", 1f, rail.at, 0f)
            assertEquals("中间那页什么都不做", listOf("要去 $to"), told)
            slip()
            assertEquals("胶囊先到，就在那里等", to.toFloat(), flow.at, 0f)
            rail.play(.5f)
            assertEquals(to.toFloat(), flow.at, 0f)
            rail.play()
            assertEquals(listOf("要去 $to", "到 $to，震一下"), told)
            resting(to)
        }
    }

    @Test fun tappingWhereYouAreDoesNothing() {
        flow.go(0, byHand = true)
        assertEquals(emptyList<String>(), told + rail.log)
        assertTrue(flow.still && slipping == null)
    }

    /** 减弱动效时一下换过去，换页偶尔要等上一个滚动收尾：等的时候胶囊留在原地，不会先跳过去再滑回来。 */
    @Test fun theDropletWaitsUntilThePageHasSwitched() {
        calm = true
        val gate = CompletableDeferred<Unit>()
        rail.wait = gate
        flow.go(2, byHand = true)
        assertTrue("还没换好，哪一页都不算打开着", flow.busy && flow.leaving)
        assertEquals(0 to 0f, flow.home to flow.at)
        assertNull(slipping)
        gate.complete(Unit)
        resting(2)
    }

    /** T-200：拖着胶囊怎么走，页面一个像素都不动。T-210：松手那一刻页面才滑过去，胶囊从手松开的地方直接收尾，不跟着页面倒回去。 */
    @Test fun thePagesHoldStillWhileTheDropletIsDragged() {
        val drag = flow.scrub()
        for (travel in List(41) { it / 20f } + listOf(9f, -9f, 1.6f)) {
            drag.by(travel)
            assertEquals("胶囊一比一跟着手，到头就停", travel.coerceIn(0f, 2f), flow.at, 0f)
            assertEquals("页面没动", 0f, rail.at, 0f)
        }
        assertTrue("一次都没碰过横轨，谁也没惊动", rail.moves.isEmpty() && rail.log.isEmpty() && told.isEmpty())
        assertEquals("路过的页不搭", setOf(0), built.toSet())
        assertFalse(flow.leaving || flow.busy)

        drag.letGo(0f)
        assertEquals("页面从静止滑起", listOf("滑到 2") to 0f, rail.log to rail.pushed)
        assertEquals("路过的页先搭好", setOf(0, 1, 2), built.toSet())
        val path = arrayListOf(flow.at)
        assertEquals("胶囊从手松开的地方接着走", 1.6f, flow.at, .0001f)
        for (part in listOf(.2f, .3f, .5f)) {
            rail.play(part)
            path += flow.at
            slip(part)
            path += flow.at
        }
        assertTrue("页面还在后面", rail.at < 1.6f)
        slip()
        path += flow.at
        rail.play()
        path += flow.at
        assertEquals("一步都没往回走：$path", path.sorted(), path)
        assertEquals(listOf("要去 2", "到 2，震一下"), told)
        resting(2)
    }

    /** 没拖过半、拖过去又拖回来、被系统收走、弹层盖上来：页面没动过，胶囊自己回去。松过手以后再来的收尾也不算数。 */
    @Test fun aDropletThatComesBackTurnsNothing() {
        val endings = listOf<(SeatFlow.Scrub) -> Unit>(
            { it.by(.4f); it.letGo(0f) },
            { it.by(.5f); it.letGo(3f) },
            { it.by(1.8f); it.by(.2f); it.letGo(0f) },
            { it.by(1.8f); it.cancel() },
            { it.by(1.8f); flow.abandon() },
        )
        for (end in endings) {
            val drag = flow.scrub()
            end(drag)
            drag.by(2f)
            drag.letGo(0f)
            slip()
            resting(0)
        }
        assertTrue(rail.moves.isEmpty() && rail.log.isEmpty() && told.isEmpty())
    }

    /** 走到另一席上面轻轻震一下；手在两席正中间抖，不会一直震。 */
    @Test fun everySeatPassedIsFeltOnce() {
        val drag = flow.scrub()
        fun felt(vararg travels: Float): Int {
            travels.forEach(drag::by)
            return passed
        }
        assertEquals(0, felt(.2f, .5f, .55f, .49f, .52f))
        assertEquals(1, felt(.6f))
        assertEquals("退回一点点还算在这一席", 1, felt(.55f, .48f, .6f))
        assertEquals(2, felt(1.7f))
        assertEquals("一下拖回头也只震一下", 3, felt(.1f))
        drag.cancel()
        assertEquals(3, felt(1.9f))
    }

    /** 在页面上横滑：每一步胶囊和页面都是同一个数，松手滑过去的路上也是。 */
    @Test fun thePageAndTheDropletMoveAsOneWhenThePageIsSwiped() {
        val drag = flow.grab()
        for (step in List(21) { it / 20f } + .7f) {
            drag.by(step)
            assertEquals("页面在手指底下", step, rail.at, 0f)
            assertEquals("胶囊和页面同步", rail.at, flow.at, 0f)
        }
        drag.letGo(0f)
        rail.play(.5f)
        assertEquals(rail.at, flow.at, 0f)
        assertTrue(rail.at > .7f)
        rail.play()
        assertEquals("页面是滑过去的，胶囊没有另走一段", listOf("滑到 1"), rail.log)
        assertNull(slipping)
        resting(1)
    }

    @Test fun draggingPartWayAndBackTellsNobody() {
        for (part in listOf(.25f, .5f)) {
            val drag = flow.grab()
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
        flow.grab().run { by(.75f); letGo(0f) }
        assertEquals(listOf("要去 1"), told)
        assertTrue(flow.leaving)
        rail.play(.6f)
        assertEquals("快到了也不算到", listOf("要去 1"), told)
        assertEquals("路上还算在原来那一席，读屏的选中不变", 0, flow.home)
        rail.play()
        assertEquals(listOf("要去 1", "到 1，震一下"), told)
        resting(1)
    }

    @Test fun aSwipeReachesOneNeighbourOnly() {
        val drag = flow.grab()
        drag.by(1.9f)
        assertEquals("手再长也只到隔壁", 1f, flow.at, 0f)
        drag.by(-3f)
        assertEquals("头上没有更前面的了", 0f, flow.at, 0f)
        drag.cancel()
        rail.play()
        assertEquals("要用到的先搭好", setOf(0, 1), built.toSet())
    }

    /** 返回手势、来电话、第二根手指、弹层盖上来：回到原处，谁都不惊动。松过手以后再来的收尾，也不能把它拉回去。 */
    @Test fun anInterruptedDragGoesHome() {
        val lost = flow.grab()
        lost.by(.9f)
        flow.abandon()
        lost.by(.2f)
        assertEquals("不算数以后，手再动也没用", .9f, flow.at, 0f)
        rail.play()
        resting(0)

        val done = flow.grab()
        done.by(.9f)
        done.letGo(0f)
        done.cancel()
        flow.abandon()
        rail.play()
        resting(1)
    }

    /** 胶囊还在滑就又点了别处：从眼下接着走，不跳。 */
    @Test fun aNewTapTakesOverFromWhereTheDropletIs() {
        flow.go(2, byHand = true)
        slip(.4f)
        val here = flow.at
        flow.go(1, byHand = true)
        assertEquals("不跳", here, flow.at, .0001f)
        settle()
        assertEquals("没停稳过的不算到", listOf("要去 2", "要去 1", "到 1，震一下"), told)
        assertEquals(listOf("滑到 2", "滑到 1"), rail.log)
        resting(1)
    }

    /** 页面正滑到一半就打开了机架、工坊：页面马上停回原来那一席，工具页不会盖在两页中间。 */
    @Test fun openingAToolWhileThePageSlidesStopsItAtOnce() {
        flow.go(2, byHand = true)
        rail.play(.5f)
        slip(.45f)
        flow.go(flow.home, byHand = false)
        assertEquals("页面已经停好", 0f, rail.at, 0f)
        assertFalse(flow.busy || flow.leaving)
        assertEquals("胶囊不跳", .9f, flow.at, .0001f)
        slip()
        resting(0)
        assertEquals("没到过第三席", listOf("要去 2"), told)
    }

    /** 页面正滑到一半又点回原来那一席：从眼下滑回去，谁都不惊动。 */
    @Test fun changingYourMindSlidesBackQuietly() {
        flow.go(1, byHand = true)
        rail.play(.5f)
        slip(.7f)
        flow.go(0, byHand = true)
        assertEquals("都不跳", .5f to .7f, rail.at to flow.at)
        settle()
        resting(0)
        assertEquals(listOf("滑到 1", "滑到 0") to listOf("要去 1"), rail.log to told)
    }

    /** 甩出去还没停就又按住：从手指按住的地方接着拖。 */
    @Test fun catchingAMovingPageContinuesFromThere() {
        flow.go(1, byHand = false)
        settle()
        told.clear()
        flow.grab().run { by(.2f); letGo(4f) }
        rail.play(.25f)
        val caught = flow.at
        assertEquals(1.4f, caught, .0001f)
        val drag = flow.grab()
        drag.by(-.1f)
        assertEquals(caught - .1f, flow.at, .0001f)
        drag.letGo(-2f)
        rail.play()
        assertEquals("往回甩，回到手底下的这一席", listOf("要去 2"), told)
        resting(1)
    }

    /** 连着快甩两下，走两页：第二下从手底下的那一席算，不会被当成还在第一席。 */
    @Test fun twoQuickFlicksTurnTwoPages() {
        flow.grab().run { by(.3f); letGo(4f) }
        rail.play(.8f)
        flow.grab().run { by(.2f); letGo(4f) }
        rail.play()
        resting(2)
        assertEquals("第二席只是路过", listOf("要去 1", "要去 2", "到 2，震一下"), told)
    }

    /** 点完底栏，胶囊还没滑到就在页面上横滑：页面照样一比一跟手，胶囊走完剩下那段就又和页面是同一个数。 */
    @Test fun swipingBeforeTheDropletArrivesStillFollowsTheHand() {
        flow.go(1, byHand = true)
        slip(.5f)
        rail.play()
        val drag = flow.grab()
        assertEquals("胶囊不跳", .5f, flow.at, .0001f)
        drag.by(.4f)
        assertEquals(1.4f, rail.at, .0001f)
        assertEquals(.9f, flow.at, .0001f)
        slip()
        assertEquals(rail.at, flow.at, 0f)
        drag.cancel()
        rail.play()
        resting(1)
    }

    /** 点完底栏，页面还在滑就在页面上按住：页面归手管，胶囊不跳，走完剩下那段又和页面是同一个数。 */
    @Test fun catchingThePageAfterATapKeepsTheDropletInPlace() {
        flow.go(2, byHand = true)
        rail.play(.4f)
        slip(.5f)
        val drag = flow.grab()
        assertEquals("都不跳", .8f to 1f, rail.at to flow.at)
        drag.by(.3f)
        assertEquals(1.1f, rail.at, .0001f)
        slip()
        assertEquals(rail.at, flow.at, 0f)
        drag.letGo(0f)
        settle()
        resting(1)
    }

    /** 页面还在滑就按住胶囊：页面自己滑完停好，胶囊从眼下的位置归手管。 */
    @Test fun takingTheDropletLetsTheSlidingPageFinish() {
        flow.grab().run { by(.8f); letGo(0f) }
        rail.play(.5f)
        val drag = flow.scrub()
        assertEquals(.9f, flow.at, .0001f)
        drag.by(.3f)
        rail.play()
        assertEquals(1 to 1f, flow.home to rail.at)
        assertEquals("页面停好了，胶囊还在手里", 1.2f, flow.at, .0001f)
        drag.by(1f)
        assertEquals("之后页面不再动", 1f, rail.at, 0f)
        drag.letGo(0f)
        settle()
        assertEquals(listOf("要去 1", "到 1，震一下", "要去 2", "到 2，震一下"), told)
        resting(2)
    }

    /** 一只手在页面上拖着，另一只手又去按胶囊，反过来也一样：先来的那次不算数。 */
    @Test fun theLaterHandWins() {
        val page = flow.grab()
        page.by(.4f)
        val drag = flow.scrub()
        page.by(.9f)
        rail.play()
        assertEquals("页面回了原处", 0f, rail.at, 0f)
        drag.by(.8f)
        assertEquals(1.2f, flow.at, .0001f)
        val again = flow.grab()
        drag.by(1.5f)
        drag.letGo(0f)
        slip()
        again.by(.3f)
        assertEquals(.3f, flow.at, .0001f)
        again.cancel()
        rail.play()
        resting(0)
        assertEquals(emptyList<String>(), told)
    }

    @Test fun theHandsSpeedCarriesOnlyTheWayItGoes() {
        flow.grab().run { by(.3f); letGo(3f) }
        assertEquals(3f, rail.pushed, 0f)
        rail.play()
        flow.grab().run { by(.2f); letGo(-.5f) }
        assertEquals("往回弹，方向一致才带着劲儿", -.5f, rail.pushed, 0f)
        rail.play()
        flow.grab().run { by(.2f); letGo(.5f) }
        assertEquals("没甩动又要往回走，手上的劲儿不带进去", 0f, rail.pushed, 0f)
        rail.play()
        resting(1)

        flow.scrub().run { by(.8f); letGo(3f) }
        assertEquals("胶囊也一样，页面不带", 3f to 0f, slipping!!.velocity to rail.pushed)
        settle()
        flow.scrub().run { by(-.2f); letGo(-3f) }
        assertEquals(0f, slipping!!.velocity, 0f)
        slip()
        resting(2)
    }

    @Test fun reducedMotionChangesPagesWithoutSliding() {
        calm = true
        flow.go(2, byHand = true)
        resting(2)
        flow.scrub().run {
            by(-.8f)
            assertEquals("拖的时候还是跟着手", 1.2f, flow.at, .0001f)
            letGo(0f)
        }
        resting(1)
        flow.grab().run { by(-.8f); letGo(0f) }
        resting(0)
        assertEquals("都是直接到", listOf("换到 2", "换到 1", "换到 0"), rail.log)
        assertNull(slipping)
    }

    /** 滚动被别的东西抢走了一下：照样走完，不会停在两页中间、哪一页都打不开。 */
    @Test fun aStolenMoveStillArrives() {
        flow.grab().run { by(.8f); letGo(0f) }
        rail.gliding!!.second.completeExceptionally(CancellationException("被抢"))
        resting(1)
        assertEquals(listOf("滑到 1", "换到 1"), rail.log)

        flow.go(2, byHand = false)
        rail.gliding!!.second.completeExceptionally(CancellationException("被抢"))
        slip()
        resting(2)
        assertEquals("不是人点的就不震", listOf("要去 1", "到 1，震一下", "要去 2", "到 2"), told)
    }

    @Test fun aStolenDragStillEndsWhenTheFingerLifts() {
        val drag = flow.grab()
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
        assertTrue("不用等胶囊滑完", flow.step(1))
        settle()
        assertFalse(flow.step(1))
        resting(2)
    }

    /** 随便怎么点、怎么拖、怎么打断：胶囊从不跳，拖着它时页面从不动；停下来以后一定整整地停在一席上，报到的都报过要走。 */
    @Test fun noSequenceLeavesItBetweenPages() {
        val random = java.util.Random(200)
        repeat(300) {
            var page: SeatFlow.Drag? = null
            var drop: SeatFlow.Scrub? = null
            repeat(25) {
                val (droplet, pages) = flow.at to rail.at
                val part = listOf(.3f, 1f)[random.nextInt(2)]
                val act = random.nextInt(11)
                when (act) {
                    0, 1 -> flow.go(random.nextInt(3), byHand = true)
                    2 -> page = flow.grab()
                    3 -> page?.letGo(random.nextFloat() * 6f - 3f)
                    4 -> drop = flow.scrub()
                    5 -> drop?.letGo(random.nextFloat() * 6f - 3f)
                    6 -> flow.abandon()
                    7 -> drop?.by(random.nextFloat() * 4f - 2f)
                    8 -> page?.by(random.nextFloat() * 4f - 2f)
                    9 -> if (rail.gliding != null) rail.play(part)
                    else -> if (slipping != null) slip(part)
                }
                if (act <= 6) assertEquals("第 $act 种：胶囊跳了一下", droplet, flow.at, .001f)
                if (act == 4 || act == 7) assertEquals("碰胶囊不动页面", pages, rail.at, 0f)
                assertTrue(flow.at in 0f..2f)
                assertTrue("最多一只手抓着横轨", rail.holding <= 1)
            }
            page?.cancel()
            drop?.cancel()
            flow.go(flow.home, byHand = false)
            settle()
            resting(flow.home)
        }
        told.filter { it.startsWith("到") }.forEach { arrived -> assertTrue("要去 ${arrived[2]}" in told) }
    }
}
