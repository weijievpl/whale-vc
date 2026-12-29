/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
 * - 只有在页面上横滑，页面才跟着手走，胶囊和它是同一个位置。点底栏、拖底栏、从别处跳过来，页面都是一下换过去，
 *   胶囊自己滑到位（T-200）：以前拖着胶囊从第一席到第三席，整张页面跟着晃，中间那页一闪而过，看着晕。
 * - 同一时刻只有一次操作。新的一来，旧的当场作废，从眼下的位置接着走，不跳回去。
 * - 决定要走的那一刻就报 [onLeave]：离开的页马上停下试听和刷新。页面真的停稳了才报 [onHome]，换选中、震一下、开始加载都在那之后；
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
    /** 胶囊从差 `from` 席滑到不差，`velocity` 是松手时每秒几席，每挪一点报一次还差多少。见 [slideHome]。 */
    private val slide: suspend (from: Float, velocity: Float, left: (Float) -> Unit) -> Unit,
) {
    /** 最后停稳的那一席。 */
    var home: Int by mutableIntStateOf(first)
        private set

    /** 已经决定离开 [home]，还没停稳：这时哪一页都不算打开着。 */
    var leaving: Boolean by mutableStateOf(false)
        private set

    /** 页面有没有一次操作还没收尾。胶囊还在滑不算：页面已经停好了，可以点。 */
    var busy: Boolean by mutableStateOf(false)
        private set

    /** 要用到第几席到第几席了：还没搭好的先搭起来。 */
    var onReach: (IntRange) -> Unit = {}
    var onLeave: (to: Int) -> Unit = {}

    /** 停稳在新的一席。[byHand] 是人点的、滑的，不是别处的按钮带过来的。 */
    var onHome: (seat: Int, byHand: Boolean) -> Unit = { _, _ -> }

    /** 拖着胶囊走到了另一席上面，还没松手。 */
    var onPass: () -> Unit = {}

    /** 胶囊钉在哪里：手正按着它，或者页面正要换过去。[Float.NaN] 是没钉着。 */
    private var pinned by mutableFloatStateOf(Float.NaN)

    /** 胶囊比页面多走了几席：页面先换好了，它自己滑过去，滑到就是 0。 */
    private var ahead by mutableFloatStateOf(0f)

    /** 胶囊停在哪里。在页面上横滑时就是页面的位置，一点不差。 */
    val at: Float get() = if (pinned.isNaN()) (rail.at + ahead).coerceIn(0f, count - 1f) else pinned

    /** 页面和胶囊都停好了，手也没按着胶囊。 */
    val still: Boolean get() = !busy && pinned.isNaN() && ahead == 0f

    private var ticket = 0
    private var job: Job? = null
    private var hand: Drag? = null
    private var held: Scrub? = null
    private var sliding: Job? = null

    /** 去第 [seat] 席：页面一下换过去，胶囊自己滑到位。已经停在那里就什么都不做。 */
    fun go(seat: Int, byHand: Boolean) = cut(seat.coerceIn(0, count - 1), 0f, byHand)

    /** 往旁边走一席；已经在头上了返回 false。 */
    fun step(by: Int): Boolean {
        val to = home + by
        if (to !in 0 until count) return false
        go(to, byHand = true)
        return true
    }

    /** 手指在页面上拿到了这次横滑：页面跟着手走，最多到隔壁一席。 */
    fun grab(): Drag {
        held?.cancel()
        unpin(0f)
        val from = rail.at
        val anchor = from.roundToInt()
        val low = (anchor - 1f).coerceAtLeast(0f)
        val high = (anchor + 1f).coerceAtMost(count - 1f)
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
            land(drag.ticket, landing.seat, byHand = true) {
                if (calm()) rail.jump(landing.seat) else rail.glide(landing.seat, landing.velocity)
            }
        }
        return drag
    }

    /** 手指拿到了胶囊：只有胶囊跟着手走，页面一动不动，松了手才换。页面正滑到一半的，让它自己滑完。 */
    fun scrub(): Scrub {
        hand?.cancel()
        held?.cancel()
        pin()
        return Scrub(at).also { held = it }
    }

    /** 弹层盖上来、窗口没了焦点：手上的拖动不算数，回到 [home]。 */
    fun abandon() {
        hand?.cancel()
        held?.cancel()
    }

    private fun cut(to: Int, velocity: Float, byHand: Boolean) {
        held = null
        if (to == home && !busy) return unpin(velocity)
        onReach(to..to)
        hand = null
        val mine = ++ticket
        busy = true
        // 页面换过去之前胶囊留在原地；换好了再从这里滑过去，不会跟着页面跳一下。
        pin()
        if (to != home) leave(to)
        replace { land(mine, to, byHand, velocity) { rail.jump(to) } }
    }

    private fun pin() {
        if (!pinned.isNaN()) return
        pinned = at
        sliding?.cancel()
        ahead = 0f
    }

    /** 松开胶囊，让它滑到页面所在的那一席。 */
    private fun unpin(velocity: Float) {
        if (pinned.isNaN()) return
        val from = pinned - rail.at
        ahead = from
        pinned = Float.NaN
        sliding = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // 手上的劲儿和要去的方向相反，不带进去。
            if (from != 0f && !calm()) slide(from, if (from * velocity < 0f) velocity else 0f) { ahead = it }
            ahead = 0f
        }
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

    private suspend fun land(mine: Int, seat: Int, byHand: Boolean, velocity: Float = 0f, move: suspend () -> Unit) {
        try {
            move()
        } catch (stolen: CancellationException) {
            // 新的操作接手了就真的走开；只是滚动被别人抢了一下，照样把这次走完，不能停在半路。
            if (mine != ticket || !currentCoroutineContext().isActive) throw stolen
        }
        if (mine == ticket && rail.at != seat.toFloat()) rail.jump(seat)
        if (mine != ticket) return
        // 手又按住了胶囊：页面停好就行，胶囊归手管。
        if (held == null) unpin(velocity)
        hand = null
        busy = false
        leaving = false
        if (seat == home) return
        home = seat
        onHome(seat, byHand)
    }

    internal class Landing(val seat: Int, val velocity: Float)

    /** 在页面上的一次横滑。松过手、或者被新的操作顶掉以后，再叫它什么都不会发生。 */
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

        fun letGo(velocity: Float) = finish(SeatMath.afterPage(last, anchor, velocity, count), velocity)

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

    /** 在底栏上拖着胶囊走的一次。松过手、或者被新的操作顶掉以后，再叫它什么都不会发生。 */
    internal inner class Scrub(private val from: Float) {
        private var over = from.roundToInt()

        /** 从抓住的地方算起，一共走了 [travel] 席。 */
        fun by(travel: Float) {
            if (held !== this) return
            pinned = (from + travel).coerceIn(0f, count - 1f)
            val now = SeatMath.passed(pinned, over)
            if (now == over) return
            over = now
            onPass()
        }

        /** 松手：落到最近的一席，页面这时才换。 */
        fun letGo(velocity: Float) {
            if (held === this) cut(SeatMath.afterBar(pinned, home, count), velocity, byHand = true)
        }

        fun cancel() {
            if (held !== this) return
            held = null
            unpin(0f)
        }
    }
}
