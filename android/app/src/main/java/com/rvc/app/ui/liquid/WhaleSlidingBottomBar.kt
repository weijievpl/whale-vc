/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.liquid

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.rvc.app.FloatingBarGeometry
import com.rvc.app.GlassPalette
import com.rvc.app.SeatFlow
import com.rvc.app.SeatMath
import com.rvc.app.materialEdge
import com.rvc.app.materialShadow
import com.rvc.app.rememberSwipeEdges
import com.rvc.app.takenBack
import kotlin.math.round
import kotlinx.coroutines.flow.first

/**
 * 悬浮胶囊底栏。胶囊停在哪里只看 [flow] 的位置：在页面上横滑时就是页面翻到了哪里，点底栏和拖胶囊时由 [flow] 另算，
 * 这里不另走一段动画（T-197）。涨大、拉长、折射还是它自己的。
 *
 * 点一下由 [onTap] 决定去哪；拖着胶囊走时页面不动，松手落到最近的一席，页面这时才滑过去（T-200、T-210）。按下去什么都不动，过了门槛才算拖。
 */
@Composable
internal fun WhaleSlidingBottomBar(
    flow: SeatFlow,
    /** 停稳的那一席：读屏念的选中就是它，路上不变。 */
    selectedIndex: Int,
    onTap: (Int) -> Unit,
    modifier: Modifier = Modifier,
    /** 有它就是真折射的玻璃；为 null 时是原来那颗微透的胶囊。 */
    lens: BarLens? = null,
    content: @Composable (index: Int, selected: Boolean) -> Unit,
) {
    val count = flow.count
    val tap = rememberUpdatedState(onTap)
    val reduceMotion = com.rvc.app.LocalGlassReduceMotion.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val edges = rememberSwipeEdges()
    // 手指按在胶囊上。0 是平时的样子，1 是涨到头；两头都会弹过一点。
    var pressed by remember { mutableStateOf(false) }
    val swell = remember { Animatable(0f) }
    val liquidGlass = GlassPalette.layeredGlass()
    val barShape = RoundedCornerShape(32.dp)
    val barLook = if (lens != null) barLook() else null
    BoxWithConstraints(
        // 这一层不裁切：水滴涨大时要能鼓出胶囊的上下边。
        modifier.fillMaxSize()
            .onGloballyPositioned(edges::place)
            .pointerInput(flow, edges, rtl) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val width = size.width.toFloat()
                    // 从屏幕边上按下的，多半是系统返回：还能点，不能拖。
                    val tapOnly = down.position.x < edges.left() || down.position.x > width - edges.right(width)
                    val speed = VelocityTracker().also { it.addPointerInputChange(down) }
                    var drag: SeatFlow.Scrub? = null
                    var from = down.position.x
                    var tapped = false
                    pressed = true
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val finger = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (finger.takenBack()) break
                            speed.addPointerInputChange(finger)
                            val held = drag
                            if (!finger.pressed) {
                                if (held == null) tapped = true
                                else held.letGo(SeatMath.barTravel(speed.calculateVelocity().x, width, count, rtl))
                                finger.consume()
                                break
                            }
                            // 第二根手指：不拖了，回到原来那一席。
                            if (event.changes.count { it.pressed } > 1) break
                            val now = finger.position
                            if (held == null && !tapOnly && SeatMath.dragsBar(now.x - down.position.x, now.y - down.position.y, viewConfiguration.touchSlop)) {
                                from = SeatMath.grabbedAt(down.position.x, now.x, viewConfiguration.touchSlop)
                                drag = flow.scrub()
                            }
                            drag?.by(SeatMath.barTravel(now.x - from, width, count, rtl))
                            finger.consume()
                        }
                    } finally {
                        pressed = false
                        drag?.cancel()
                    }
                    if (tapped) tap.value(SeatMath.seatUnder(down.position.x, width, count, rtl))
                }
            },
    ) {
        val itemWidth = maxWidth / count
        val widthPx = with(LocalDensity.current) { maxWidth.toPx() }
        val slotWidthPx = widthPx / count
        // 水滴左缘离底栏左边多远。只在图层里读，每挪一点，这里只改一层的位移。
        val spot = remember(flow, widthPx, rtl) { { SeatMath.center(flow.at, widthPx, flow.count, rtl) - widthPx / flow.count / 2f } }
        LaunchedEffect(pressed, reduceMotion) {
            val rise = spring<Float>(dampingRatio = .55f, stiffness = 520f)
            when {
                reduceMotion -> swell.snapTo(0f)
                pressed -> swell.animateTo(1f, rise)
                else -> {
                    // 点一下松得快，也涨起来给人看见，再像果冻一样落回去。
                    if (swell.value > 0f && swell.value < BarLensPolicy.TAP_SWELL) swell.animateTo(BarLensPolicy.TAP_SWELL, rise)
                    swell.animateTo(0f, spring(dampingRatio = .42f, stiffness = 340f))
                }
            }
        }
        // 水滴的果冻劲儿：滑过去时拉长，停下时挤一下再弹圆。只有液态玻璃有；开了减弱动效时一点都不变形。
        val wobbly = liquidGlass && !reduceMotion
        var stretch by remember { mutableFloatStateOf(0f) }
        val jelly = remember(wobbly) { DropletJelly() }
        LaunchedEffect(jelly, spot) {
            stretch = 0f
            if (!wobbly) return@LaunchedEffect
            var rested = spot()
            while (true) {
                // 停着的时候一帧都不算，动了才接着算。
                snapshotFlow(spot).first { it != rested }
                var before = withFrameNanos { it }
                do {
                    val seen = spot()
                    val now = withFrameNanos { it }
                    rested = spot()
                    stretch = jelly.follow(rested, slotWidthPx, (now - before) / 1e9f)
                    before = now
                } while (rested != seen || !jelly.still)
            }
        }
        val inset = FloatingBarGeometry.DROPLET_INSET_DP.dp
        val seat = Modifier.align(AbsoluteAlignment.CenterLeft).size(itemWidth - inset * 2, maxHeight - inset * 2)
        // 【镂空悬浮底栏】胶囊本体自己一层。柔和投影画在裁切之外，与从下方穿过的页面内容分层；不是模糊，也不离屏。
        Box(
            Modifier.matchParentSize()
                .materialShadow(14.dp, barShape, GlassPalette.floatingBarShadow())
                .seenThroughDroplet(lens?.bar)
                .clip(barShape)
                // 真折射的玻璃自己带底色和亮边，不用再画这两层。
                .then(if (lens == null) Modifier.background(GlassPalette.liquidCapsuleBaseBrush()).materialEdge(barShape, rim = 1.dp) else Modifier)
                .border(1.dp, GlassPalette.liquidCapsuleRimBrush(), barShape),
        ) {
            if (lens != null && barLook != null) {
                // 单独一层，记住同一个修饰：图标变色、水滴滑动都不会让整条玻璃重画。
                val glass = remember(lens, barLook) { Modifier.barLens(lens, barLook, 32.dp) }
                Spacer(Modifier.matchParentSize().then(glass))
            } else Box(
                seat
                    // State is read only by the layer block: finger motion updates the RenderNode
                    // without recomposing or remeasuring the bar and its tab contents.
                    .graphicsLayer {
                        translationX = spot() + inset.toPx()
                        scaleX = (1f + .06f * swell.value) * DropletTail.wide(stretch)
                        scaleY = (1f + .10f * swell.value) * DropletTail.thin(stretch)
                    }
                    .clip(RoundedCornerShape(28.dp))
                    .then(
                        if (liquidGlass) {
                            Modifier
                                .background(GlassPalette.liquidLensFillBrush())
                                .border(1.25.dp, GlassPalette.liquidLensRimBrush(), RoundedCornerShape(28.dp))
                        } else {
                            Modifier
                                .background(GlassPalette.primarySoft())
                                .border(1.dp, GlassPalette.primaryRim(), RoundedCornerShape(28.dp))
                        },
                    ),
            )
        }
        Row(Modifier.fillMaxSize().seenThroughDroplet(lens?.tabs)) {
            repeat(count) { index ->
                Box(Modifier.weight(1f).fillMaxSize(), contentAlignment = Alignment.Center) {
                    WhaleBottomBarTab(
                        index = index,
                        selected = index == selectedIndex,
                        highlight = { SeatMath.lit(index, flow.at) },
                        content = content,
                        onSelected = { tap.value(it) },
                        step = flow::step,
                    )
                }
            }
        }
        if (lens != null) {
            // 水滴压在图标上面，里面的图标和字是透过它看到的。它不在胶囊那层里，涨大时不会被切掉。
            val dropletLook = dropletLook()
            val shadow = GlassPalette.floatingBarShadow()
            val droplet = remember(lens, dropletLook, shadow) {
                Modifier.dropletLens(lens, dropletLook, 28.dp, shadow, swell = { swell.value }) {
                    scaleX = BarLensPolicy.wide(swell.value, stretch)
                    scaleY = BarLensPolicy.tall(swell.value, stretch)
                }
            }
            Box(
                // 停在整像素上，透过水滴看到的字才不发虚。
                seat.graphicsLayer { translationX = round(spot() + inset.toPx()) }
                    .then(droplet)
                    .border(1.dp, GlassPalette.liquidLensRimBrush(), RoundedCornerShape(28.dp)),
            )
        }
    }
}

/**
 * 每个 tab 同时排一份「未选中」与一份「选中」内容，按胶囊实际位置在 graphicsLayer 里交叉淡入淡出：
 * 高亮严格跟随胶囊，且胶囊每帧移动只改 RenderNode 透明度，不触发重组/重测（120Hz 红线）。
 */
@Composable
private fun WhaleBottomBarTab(
    index: Int,
    selected: Boolean,
    highlight: () -> Float,
    content: @Composable (index: Int, selected: Boolean) -> Unit,
    onSelected: (Int) -> Unit,
    step: (Int) -> Boolean,
) {
    Box(
        Modifier.semantics(mergeDescendants = true) {
            role = Role.Tab
            this.selected = selected
            onClick { onSelected(index); true }
            if (selected) customActions = listOf(CustomAccessibilityAction("上一页") { step(-1) }, CustomAccessibilityAction("下一页") { step(1) })
        },
        contentAlignment = Alignment.Center,
    ) {
        // 未选中副本只负责视觉，清空语义，避免读屏把标签念两遍。
        Box(
            Modifier
                .clearAndSetSemantics {}
                .graphicsLayer {
                    alpha = 1f - highlight()
                    // 图标和字互不重叠，透明度直接乘到每一笔上，滑动时不必为每一格开离屏缓冲。
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                },
        ) { content(index, false) }
        Box(
            Modifier.graphicsLayer {
                alpha = highlight()
                compositingStrategy = CompositingStrategy.ModulateAlpha
            },
        ) { content(index, true) }
    }
}
