/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.liquid

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.unit.dp
import com.rvc.app.GlassPalette

@Composable
fun WhaleSlidingBottomBar(
    selectedIndex: Int,
    onSelected: (Int) -> Unit,
    tabsCount: Int,
    modifier: Modifier = Modifier,
    content: @Composable (index: Int, selected: Boolean) -> Unit,
) {
    val count = tabsCount.coerceAtLeast(1)
    val haptics = LocalHapticFeedback.current
    val drag = remember { ReleaseCommitDrag() }
    var dragFraction by remember { mutableFloatStateOf(Float.NaN) }
    var settled by remember { mutableIntStateOf(LiquidGlassPolicies.clampIndex(selectedIndex, count)) }
    var dragging by remember { mutableStateOf(false) }
    if (!dragging && settled != selectedIndex) settled = LiquidGlassPolicies.clampIndex(selectedIndex, count)
    BoxWithConstraints(
        modifier.fillMaxSize().clip(RoundedCornerShape(32.dp))
            .background(GlassPalette.Surface)
            .border(1.dp, GlassPalette.LineStrong, RoundedCornerShape(32.dp))
            .pointerInput(count, onSelected) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val initial = drag.onDown(down.position.x, size.width.toFloat(), count)
                    // A tap's destination is recorded immediately, but page selection is committed
                    // only after the matching UP, just like a drag that crosses several slots.
                    dragFraction = drag.dragPosition
                    dragging = true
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
                        val slot = drag.onMove(change.position.x)
                        dragFraction = drag.dragPosition
                        if (slot != previousSlot) {
                            previousSlot = slot
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        change.consume()
                    }
                    val committed = drag.onRelease()
                    settled = committed
                    dragging = false
                    dragFraction = Float.NaN
                    onSelected(committed)
                }
            },
    ) {
        val reduceMotion = com.rvc.app.LocalGlassReduceMotion.current
        val itemWidth = maxWidth / count
        // No animation is applied to pointer updates: the water-drop follows 1:1 in the active drag.
        val targetX = itemWidth * settled + 3.dp
        val animatedX by animateDpAsState(
            targetValue = targetX,
            animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else spring(dampingRatio = .78f, stiffness = 680f),
            label = "whale-liquid-snap",
        )
        val x = if (dragging && !dragFraction.isNaN()) maxWidth * (dragFraction / count) + 3.dp else animatedX
        val scaleX = if (dragging && !reduceMotion) 1.08f else 1f
        val scaleY = if (dragging && !reduceMotion) 1.14f else 1f
        Box(
            Modifier.align(Alignment.CenterStart)
                .offset(x = x)
                .width(itemWidth - 6.dp)
                .padding(vertical = 5.dp)
                .fillMaxSize()
                .graphicsLayer { this.scaleX = scaleX; this.scaleY = scaleY }
                .clip(RoundedCornerShape(28.dp))
                .background(GlassPalette.primarySoft())
                .border(1.dp, GlassPalette.primaryRim(), RoundedCornerShape(28.dp)),
        )
        val visualSelected = LiquidGlassPolicies.visualSelectedIndex(dragging, dragFraction, selectedIndex, count)
        Row(Modifier.fillMaxSize()) {
            repeat(count) { index ->
                Box(Modifier.weight(1f).fillMaxSize(), contentAlignment = Alignment.Center) {
                    content(index, index == visualSelected)
                }
            }
        }
    }
}
