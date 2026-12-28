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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.unit.dp
import com.rvc.app.FloatingBarGeometry
import com.rvc.app.GlassPalette
import com.rvc.app.materialEdge
import com.rvc.app.materialShadow
import com.rvc.app.ui.design.WhaleHaptic
import com.rvc.app.ui.design.rememberWhaleHaptics
import kotlin.math.round
import kotlinx.coroutines.launch

@Composable
internal fun WhaleSlidingBottomBar(
    selectedIndex: Int,
    onSelected: (Int) -> Unit,
    tabsCount: Int,
    modifier: Modifier = Modifier,
    /** 有它就是真折射的玻璃；为 null 时是原来那颗微透的胶囊。 */
    lens: BarLens? = null,
    content: @Composable (index: Int, selected: Boolean) -> Unit,
) {
    val count = tabsCount.coerceAtLeast(1)
    val haptics = rememberWhaleHaptics()
    val drag = remember { ReleaseCommitDrag() }
    var settled by remember { mutableIntStateOf(LiquidGlassPolicies.clampIndex(selectedIndex, count)) }
    var dragging by remember { mutableStateOf(false) }
    var dragOffsetPx by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    var visualSelected by remember { mutableIntStateOf(LiquidGlassPolicies.clampIndex(selectedIndex, count)) }
    val onSelectedState = rememberUpdatedState(onSelected)
    val selectedIndexState = rememberUpdatedState(selectedIndex)
    val reduceMotion = com.rvc.app.LocalGlassReduceMotion.current
    val density = LocalDensity.current
    val offsetPx = remember { Animatable(0f) }
    // 手指按在胶囊上。0 是平时的样子，1 是涨到头；两头都会弹过一点。
    var pressed by remember { mutableStateOf(false) }
    val swell = remember { Animatable(0f) }
    val animationScope = rememberCoroutineScope()
    val viewConfiguration = LocalViewConfiguration.current
    val liquidGlass = GlassPalette.layeredGlass()
    val barShape = RoundedCornerShape(32.dp)
    val barLook = if (lens != null) barLook() else null
    BoxWithConstraints(
        // 这一层不裁切：水滴涨大时要能鼓出胶囊的上下边。
        modifier.fillMaxSize()
            .pointerInput(count) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val initial = drag.onDown(down.position.x, size.width.toFloat(), count, down.position.y, viewConfiguration.touchSlop)
                    var released = false
                    try {
                    // A tap's destination is recorded immediately, but page selection is committed
                    // only after the matching UP, just like a drag that crosses several slots.
                    val initialVisual = LiquidGlassPolicies.visualSelectedIndex(false, Float.NaN, settled, count)
                    if (visualSelected != initialVisual) visualSelected = initialVisual
                    dragging = false
                    pressed = true
                    var pointer = down.id
                    var previousSlot = initial
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointer }
                            ?: event.changes.firstOrNull { it.pressed }?.also { pointer = it.id }
                            ?: break
                        if (!change.pressed) {
                            val successor = event.changes.firstOrNull { it.pressed }
                            if (successor != null) { pointer = successor.id; continue } else break
                        }
                        val slot = drag.onMove(change.position.x, change.position.y)
                        if (drag.isDragging()) {
                            dragging = true
                            dragOffsetPx = (change.position.x - size.width.toFloat() / count / 2f)
                                .coerceIn(0f, size.width.toFloat() - size.width.toFloat() / count)
                        }
                        val indicatorLeft = (change.position.x - size.width.toFloat() / count / 2f)
                            .coerceIn(0f, size.width.toFloat() - size.width.toFloat() / count)
                        if (drag.isDragging()) dragOffsetPx = indicatorLeft
                        val nextVisual = LiquidGlassPolicies.visualSelectedIndex(drag.isDragging(), drag.dragPosition, settled, count)
                        if (visualSelected != nextVisual) visualSelected = nextVisual
                        if (slot != previousSlot) {
                            previousSlot = slot
                            haptics.perform(WhaleHaptic.PICK)
                        }
                        change.consume()
                    }
                    val committed = drag.onRelease()
                    // 拖过去时每跨一席已经震过；直接点另一席的，在松手换页这一下补上。
                    if (!dragging) haptics.picked(already = committed == settled)
                    // 松手这一帧就让胶囊出发：点击时不再等父级切页重组完成、LaunchedEffect
                    // 重启后才开始滑动（那段等待正是“胶囊还没到、图标先亮”的来源）。
                    val releaseOffset = if (dragging) dragOffsetPx else Float.NaN
                    animationScope.launch {
                        if (!releaseOffset.isNaN()) offsetPx.snapTo(releaseOffset)
                        offsetPx.animateTo(
                            targetValue = size.width.toFloat() * committed / count,
                            animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else
                                spring(dampingRatio = .76f, stiffness = 520f, visibilityThreshold = .25f),
                        )
                    }
                    settled = committed
                    visualSelected = committed
                    dragging = false
                    released = true
                    onSelectedState.value(committed)
                    } finally {
                        pressed = false
                        if (!released) {
                            drag.onRelease()
                            dragging = false
                            visualSelected = LiquidGlassPolicies.clampIndex(selectedIndexState.value, count)
                        }
                    }
                }
            },
    ) {
        val itemWidth = maxWidth / count
        val widthPx = with(density) { maxWidth.toPx() }
        LaunchedEffect(settled, selectedIndex, dragging, widthPx, count, reduceMotion) {
            if (!dragging) {
                val selected = LiquidGlassPolicies.clampIndex(selectedIndex, count)
                settled = selected
                visualSelected = selected
                offsetPx.animateTo(
                    targetValue = widthPx * selected / count,
                    animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else
                        spring(dampingRatio = .76f, stiffness = 520f, visibilityThreshold = .25f),
                )
            }
        }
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
        val slotWidthPx = widthPx / count
        // 水滴的果冻劲儿：滑过去时拉长，停下时挤一下再弹圆。只有液态玻璃有；开了减弱动效时一点都不变形。
        val wobbly = liquidGlass && !reduceMotion
        var stretch by remember { mutableFloatStateOf(0f) }
        val jelly = remember(wobbly) { DropletJelly() }
        LaunchedEffect(jelly, dragging, settled, slotWidthPx) {
            if (!wobbly) {
                stretch = 0f
                return@LaunchedEffect
            }
            var before = withFrameNanos { it }
            do {
                val now = withFrameNanos { it }
                stretch = jelly.follow(if (dragging) dragOffsetPx else offsetPx.value, slotWidthPx, (now - before) / 1e9f)
                before = now
            } while (dragging || offsetPx.isRunning || !jelly.still)
        }
        val inset = FloatingBarGeometry.DROPLET_INSET_DP.dp
        val seat = Modifier.align(Alignment.CenterStart).size(itemWidth - inset * 2, maxHeight - inset * 2)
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
                        translationX = (if (dragging) dragOffsetPx else offsetPx.value) + inset.toPx()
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
                        selected = index == visualSelected,
                        highlight = {
                            LiquidGlassPolicies.highlightFraction(
                                if (dragging) dragOffsetPx else offsetPx.value,
                                slotWidthPx,
                                index,
                            )
                        },
                        content = content,
                        onSelected = onSelectedState.value,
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
                seat.graphicsLayer { translationX = round((if (dragging) dragOffsetPx else offsetPx.value) + inset.toPx()) }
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
) {
    Box(
        Modifier.semantics(mergeDescendants = true) {
            role = Role.Tab
            this.selected = selected
            onClick { onSelected(index); true }
        },
        contentAlignment = Alignment.Center,
    ) {
        // 未选中副本只负责视觉，清空语义，避免读屏把标签念两遍。
        Box(
            Modifier
                .clearAndSetSemantics {}
                .graphicsLayer {
                    val f = highlight()
                    alpha = if (f.isNaN()) (if (selected) 0f else 1f) else 1f - f
                    // 图标和字互不重叠，透明度直接乘到每一笔上，滑动时不必为每一格开离屏缓冲。
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                },
        ) { content(index, false) }
        Box(
            Modifier.graphicsLayer {
                val f = highlight()
                alpha = if (f.isNaN()) (if (selected) 1f else 0f) else f
                compositingStrategy = CompositingStrategy.ModulateAlpha
            },
        ) { content(index, true) }
    }
}
