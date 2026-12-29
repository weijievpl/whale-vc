/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 三席排成的那条横轨。真的是一份 PagerState（见 [PagerRail]），单测里换成假的。 */
internal interface SeatRail {
    /** 眼下走到哪里，见 [SeatMath]。 */
    val at: Float

    /** 跟着手走，每收到一个位置就挪过去；[wanted] 关了才放手。 */
    suspend fun follow(wanted: ReceiveChannel<Float>)

    /** 滑到 [seat]，[velocity] 是松手时每秒几页。 */
    suspend fun glide(seat: Int, velocity: Float)

    /** 直接换到 [seat]，不滑。 */
    suspend fun jump(seat: Int)
}

/**
 * T-197 在三席之间走动（纯 JVM，可单测）：点底栏、拖底栏、在页面上横滑、从别处跳过来，都经过这里。
 *
 * - 同一时刻只有一次操作。新的一来，旧的当场作废，从眼下的位置接着走，不跳回去。
 * - 决定要走的那一刻就报 [onLeave]：离开的页马上停下试听和刷新。真的停稳了才报 [onHome]，换选中、震一下、开始加载都在那之后；
 *   从第一席到第三席，路过的那一页什么都不做。
 * - 拖到一半又松回来、被系统打断、来了第二根手指，都回到 [home]，不报离开也不报到达。
 *
 * 所有方法都在主线程调用。
 */
@Stable
internal class SeatFlow(
    first: Int,
    val count: Int,
    private val rail: SeatRail,
    private val scope: CoroutineScope,
    /** 开了减弱动效：直接换过去，不滑。 */
    private val calm: () -> Boolean,
) {
    /** 最后停稳的那一席。 */
    var home: Int by mutableIntStateOf(first)
        private set

    /** 已经决定离开 [home]，还没停稳：这时哪一页都不算打开着。 */
    var leaving: Boolean by mutableStateOf(false)
        private set

    /** 有没有一次操作还没收尾。 */
    var busy: Boolean by mutableStateOf(false)
        private set

    /** 要用到第几席到第几席了：还没搭好的先搭起来。 */
    var onReach: (IntRange) -> Unit = {}
    var onLeave: (to: Int) -> Unit = {}

    /** 停稳在新的一席。[byHand] 是人点的、滑的，不是别处的按钮带过来的。 */
    var onHome: (seat: Int, byHand: Boolean) -> Unit = { _, _ -> }

    val at: Float get() = rail.at

    private var ticket = 0
    private var job: Job? = null
    private var hand: Drag? = null

    /** 去第 [seat] 席。[snap] 是不要动画。已经停在那里就什么都不做。 */
    fun go(seat: Int, byHand: Boolean, snap: Boolean = false) {
        val to = seat.coerceIn(0, count - 1)
        if (to == home && !busy) return
        onReach(to..to)
        hand = null
        val mine = ++ticket
        busy = true
        if (to != home) leave(to)
        replace { land(mine, to, 0f, byHand, snap) }
    }

    /** 往旁边走一席；已经在头上了返回 false。 */
    fun step(by: Int): Boolean {
        val to = home + by
        if (to !in 0 until count) return false
        go(to, byHand = true)
        return true
    }

    /** 手指拿到了这次拖动。最多离开动手的那一席 [reach] 席。 */
    fun grab(reach: Int): Drag {
        val from = rail.at
        val anchor = from.roundToInt()
        // 正从第一席滑向第三席时被按住，手里的位置可能已经超出一席：从那里接着走，不拽回来。
        val low = minOf((anchor - reach).coerceAtLeast(0).toFloat(), from)
        val high = maxOf((anchor + reach).coerceAtMost(count - 1).toFloat(), from)
        onReach(low.toInt()..ceil(high).toInt())
        val drag = Drag(++ticket, from, anchor, low, high)
        busy = true
        hand = drag
        replace {
            try {
                rail.follow(drag.wanted)
            } catch (stolen: CancellationException) {
                // 横轨被别的滚动抢走了：手还没松，等松手再走完，不能停在半路。
                if (drag.ticket != ticket || !currentCoroutineContext().isActive) throw stolen
            }
            val landing = drag.landing.await()
            land(drag.ticket, landing.seat, landing.velocity, byHand = true, snap = false)
        }
        return drag
    }

    /** 弹层盖上来、窗口没了焦点：手上的拖动不算数，回到 [home]。 */
    fun abandon() {
        hand?.cancel()
    }

    private fun replace(work: suspend () -> Unit) {
        val before = job
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            before?.cancelAndJoin()
            work()
        }
    }

    private fun leave(to: Int) {
        leaving = true
        onLeave(to)
    }

    private suspend fun land(mine: Int, seat: Int, velocity: Float, byHand: Boolean, snap: Boolean) {
        try {
            if (snap || calm()) rail.jump(seat) else rail.glide(seat, velocity)
        } catch (stolen: CancellationException) {
            // 新的操作接手了就真的走开；只是滚动被别人抢了一下，照样把这次走完，不能停在半路。
            if (mine != ticket || !currentCoroutineContext().isActive) throw stolen
        }
        if (mine == ticket && rail.at != seat.toFloat()) rail.jump(seat)
        if (mine != ticket) return
        hand = null
        busy = false
        leaving = false
        if (seat == home) return
        home = seat
        onHome(seat, byHand)
    }

    internal class Landing(val seat: Int, val velocity: Float)

    /** 手上的一次拖动。松过手、或者被新的操作顶掉以后，再叫它什么都不会发生。 */
    internal inner class Drag(internal val ticket: Int, private val from: Float, private val anchor: Int, private val low: Float, private val high: Float) {
        /** 只留最新的一个位置：手比画面快的时候，中间的不用补走。 */
        internal val wanted = Channel<Float>(Channel.CONFLATED)
        internal val landing = CompletableDeferred<Landing>()
        private var last = from

        /** 从抓住的地方算起，一共走了 [travel] 席。 */
        fun by(travel: Float) {
            if (over) return
            last = (from + travel).coerceIn(low, high)
            wanted.trySend(last)
        }

        /** 在页面上松手。 */
        fun letGo(velocity: Float) = finish(SeatMath.afterPage(last, anchor, velocity, count), velocity)

        /** 在底栏上松手。 */
        fun letGoOnBar(velocity: Float) = finish(SeatMath.afterBar(last, home, count), velocity)

        fun cancel() = finish(home, 0f)

        private val over: Boolean get() = landing.isCompleted || ticket != this@SeatFlow.ticket

        private fun finish(seat: Int, velocity: Float) {
            if (over) return
            if (seat != home) leave(seat)
            // 往回弹的时候，手上的劲儿和要去的方向相反，不带进去。
            landing.complete(Landing(seat, if ((seat - last) * velocity > 0f) velocity else 0f))
            wanted.close()
        }
    }
}
