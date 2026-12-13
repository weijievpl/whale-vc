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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.rvc.app.GlassPalette

@Composable
fun WhaleSlidingBottomBar(
    selectedIndex: Int,
    onSelected: (Int) -> Unit,
    tabsCount: Int,
    backdrop: Backdrop,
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
            .drawBackdrop(
                backdrop = backdrop,
                shape = { RoundedCornerShape(32.dp) },
                effects = { vibrancy(); blur(8.dp.toPx()); lens(24.dp.toPx(), 24.dp.toPx()) },
                highlight = { Highlight.Default.copy(alpha = .65f) },
                onDrawSurface = { drawRect(GlassPalette.Surface.copy(alpha = .42f)) },
            )
            .then(if (GlassPalette.themeMode == "light") Modifier.border(1.dp, Color.Black.copy(alpha = .08f), RoundedCornerShape(32.dp)) else Modifier)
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
                .then(if (GlassPalette.themeMode == "light") Modifier.shadow(2.dp, RoundedCornerShape(28.dp), ambientColor = Color.Black.copy(alpha = .12f), spotColor = Color.Black.copy(alpha = .20f)) else Modifier)
                .clip(RoundedCornerShape(28.dp))
                .then(if (GlassPalette.themeMode == "light") Modifier
                    .border(1.dp, Color.Black.copy(alpha = .07f), RoundedCornerShape(28.dp))
                    .border(.7.dp, Color.White.copy(alpha = .82f), RoundedCornerShape(28.dp)) else Modifier)
                .drawBackdrop(
                    backdrop = backdrop,
                    shape = { RoundedCornerShape(32.dp) },
                    effects = { lens(20.dp.toPx(), 28.dp.toPx(), chromaticAberration = true) },
                    highlight = { Highlight.Default.copy(alpha = if (dragging) 1f else .8f) },
                    onDrawSurface = { drawRect(GlassPalette.bottomNavIndicatorSurface().copy(alpha = if (dragging) .08f else .16f)) },
                ),
        )
        val visualSelected = LiquidGlassPolicies.visualSelectedIndex(dragging, dragFraction, selectedIndex, count)
        Row(Modifier.fillMaxSize()) {
            repeat(count) { index ->
                Box(Modifier.weight(1f).fillMaxSize(), contentAlignment = Alignment.Center) {
                    content(index, index == visualSelected)
                }
            }
        }
        if (GlassPalette.themeMode == "light") {
            Box(
                Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = 26.dp).height(1.dp)
                    .background(
                        Brush.horizontalGradient(
                            0f to Color.Transparent,
                            .18f to Color.White.copy(alpha = .28f),
                            .5f to Color.White.copy(alpha = .92f),
                            .82f to Color.White.copy(alpha = .28f),
                            1f to Color.Transparent,
                        ),
                        RoundedCornerShape(2.dp),
                    ),
            )
        }
    }
}
