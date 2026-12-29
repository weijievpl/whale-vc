/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.spring
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.mandatorySystemGestures
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.pageLeft
import androidx.compose.ui.semantics.pageRight
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.channels.ReceiveChannel

/** 三席真正的那条横轨。位置只有 [PagerState] 这一份，底栏的胶囊也读它。 */
internal class PagerRail(private val pager: PagerState) : SeatRail {
    override val at: Float get() = SeatMath.place(pager.currentPage, pager.currentPageOffsetFraction, pager.pageCount)

    private val pagePx: Float get() = pager.layoutInfo.let { it.pageSize + it.pageSpacing }.toFloat()

    /** 每次都从真正的位置算差多少，不靠一步步累加，走多久都不会越差越远。 */
    override suspend fun follow(wanted: ReceiveChannel<Float>) = pager.scroll(MutatePriority.UserInput) {
        for (want in wanted) scrollBy((want - at) * pagePx)
    }

    /** 接着手上的劲儿滑过去。到了就停，不冲过头再荡回来。 */
    override suspend fun glide(seat: Int, velocity: Float) = pager.scroll {
        val way = (seat - at) * pagePx
        if (way == 0f) return@scroll
        var gone = 0f
        AnimationState(0f, initialVelocity = velocity * pagePx).animateTo(way, Glide) {
            val next = if (way > 0f) value.coerceAtMost(way) else value.coerceAtLeast(way)
            gone += scrollBy(next - gone)
            if (next == way) cancelAnimation()
        }
    }

    override suspend fun jump(seat: Int) = pager.scrollToPage(seat)
}

/** 差不到一个像素就算到了：尾巴拖得再长，眼睛也看不出来，页面却要白等。 */
private val Glide = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 600f, visibilityThreshold = 1f)

/** 自己要左右动的控件，手指按下时在这里报一声。每次按下之前清掉。 */
internal class SwipeGuard {
    var claimed = false
        private set

    fun clear() {
        claimed = false
    }

    fun claim() {
        claimed = true
    }
}

internal val LocalSwipeGuard = staticCompositionLocalOf<SwipeGuard?> { null }

/**
 * 滑杆、横滑的胶囊行、输入框都加上它：手指只要按在上面（连同空隙和补足的热区），这一次怎么滑都不会翻页，滑到头了也不会。
 * 只在手指按下那一刻报一声，不拦也不吃掉任何触摸。
 */
internal fun Modifier.holdsSwipe(): Modifier = this then HoldsSwipeElement

private object HoldsSwipeElement : ModifierNodeElement<HoldsSwipeNode>() {
    override fun create() = HoldsSwipeNode()
    override fun update(node: HoldsSwipeNode) = Unit
    override fun hashCode(): Int = 197
    override fun equals(other: Any?): Boolean = other === this
    override fun InspectorInfo.inspectableProperties() {
        name = "holdsSwipe"
    }
}

private class HoldsSwipeNode : Modifier.Node(), PointerInputModifierNode, CompositionLocalConsumerModifierNode {
    // 页面先收到按下、清掉上一次的，再轮到这里报，最后页面来看有没有人报过。
    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass == PointerEventPass.Initial && pointerEvent.changes.any { it.changedToDownIgnoreConsumed() }) currentValueOf(LocalSwipeGuard)?.claim()
    }

    override fun onCancelPointerInput() = Unit
}

/** 屏幕两边留给系统返回手势的宽度，换算到某一块自己的坐标里。平板上页面不满宽，两边已经空出来的不用再让。 */
internal class SwipeEdges(private val system: WindowInsets, private val density: Density, private val direction: LayoutDirection) {
    private var startsAt = 0f
    private var rootWidth = 0f

    fun place(at: LayoutCoordinates) {
        startsAt = at.positionInRoot().x
        rootWidth = at.findRootCoordinates().size.width.toFloat()
    }

    fun left(): Float = least(system.getLeft(density, direction)) - startsAt

    fun right(width: Float): Float = least(system.getRight(density, direction)) - (rootWidth - startsAt - width)

    private fun least(px: Int): Float = maxOf(px.toFloat(), with(density) { SeatMath.EDGE_DP.dp.toPx() })
}

@Composable
internal fun rememberSwipeEdges(): SwipeEdges {
    val system = WindowInsets.systemGestures.union(WindowInsets.mandatorySystemGestures)
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    return remember(system, density, direction) { SwipeEdges(system, density, direction) }
}

/** 页面里的横滑滑到头，剩下的位移不交给翻页。 */
private val KeepLeftovers = object : NestedScrollConnection {}

/**
 * 三席排在一起左右翻。[enabled] 是上面没有盖着工具页。
 * Pager 自带的手势关掉，归谁由 [seatSwipe] 统一判断；三页都留在组合里，横着挪只动位置，不重新排版。
 */
@Composable
internal fun SeatPager(flow: SeatFlow, pager: PagerState, enabled: Boolean, modifier: Modifier = Modifier, page: @Composable (seat: Int) -> Unit) {
    val guard = remember { SwipeGuard() }
    val edges = rememberSwipeEdges()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    CompositionLocalProvider(LocalSwipeGuard provides guard) {
        HorizontalPager(
            state = pager,
            modifier = modifier
                .onGloballyPositioned(edges::place)
                .then(if (enabled) Modifier.seatSwipe(flow, guard, edges, rtl).pageActions(flow) else Modifier),
            beyondViewportPageCount = flow.count - 1,
            userScrollEnabled = false,
            key = { it },
            pageNestedScrollConnection = KeepLeftovers,
        ) { seat -> page(seat) }
    }
}

/** 读屏的「上一页 / 下一页」。 */
private fun Modifier.pageActions(flow: SeatFlow): Modifier = semantics {
    pageLeft("上一页") { flow.step(-1) }
    pageRight("下一页") { flow.step(1) }
}

/** 在页面上横滑翻页。归谁见 [SwipeReferee]；拿到手以后，页面里的东西就再也收不到这根手指。 */
private fun Modifier.seatSwipe(flow: SeatFlow, guard: SwipeGuard, edges: SwipeEdges, rtl: Boolean): Modifier = pointerInput(flow, guard, edges, rtl) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        guard.clear()
        val width = size.width.toFloat()
        // 页面正在滑：按下去的地方马上就不是它了，这一下不交给里面的按钮，只看是不是还要接着滑。
        val blind = flow.busy
        if (blind) down.consume()
        // 同一次按下，里面的控件都看过、也报过了。
        awaitPointerEvent(PointerEventPass.Main)
        val referee = SwipeReferee(viewConfiguration.touchSlop)
        val owner = referee.down(down.position.x, down.position.y, width, edges.left(), edges.right(width), held = guard.claimed)
        if (owner == SwipeOwner.OTHERS && !blind) return@awaitEachGesture
        val speed = VelocityTracker().also { it.addPointerInputChange(down) }
        var drag: SeatFlow.Drag? = null
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val finger = event.changes.firstOrNull { it.id == down.id } ?: break
                val cancelled = finger.takenBack()
                if (blind || drag != null) event.changes.forEach { it.consume() }
                if (!finger.pressed) {
                    speed.addPointerInputChange(finger)
                    if (!cancelled) drag?.letGo(SeatMath.pageTravel(speed.calculateVelocity().x, width, rtl))
                    break
                }
                // 第二根手指：多半是误碰，不翻了。
                if (event.changes.count { it.pressed } > 1) break
                speed.addPointerInputChange(finger)
                val held = drag
                if (held != null) {
                    held.by(SeatMath.pageTravel(finger.position.x - referee.from, width, rtl))
                    continue
                }
                awaitPointerEvent(PointerEventPass.Main)
                when (referee.move(finger.position.x, finger.position.y, taken = !blind && finger.isConsumed)) {
                    SwipeOwner.WATCHING -> Unit
                    SwipeOwner.OTHERS -> if (!blind) break
                    SwipeOwner.PAGE -> {
                        finger.consume()
                        drag = flow.grab(reach = 1).also { it.by(SeatMath.pageTravel(finger.position.x - referee.from, width, rtl)) }
                    }
                }
            }
        } finally {
            // 松过手的不受影响；被系统收走、来了第二根手指、页面被盖住，都回到原处。
            drag?.cancel()
        }
    }
}

/** 系统把这根手指收走了（返回手势、来电话），不是真的松手：框架报上来的是一个已经吃掉的抬起。 */
internal fun PointerInputChange.takenBack(): Boolean = !pressed && isConsumed
