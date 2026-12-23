/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.rvc.app.GlassPalette

/** 拖动窗口的三个时机。位移由宿主按手指的屏幕坐标算，界面层不传坐标。 */
internal interface IslandGrip {
    /** 手指按在了能拖的地方，认准这根手指。 */
    fun press()

    /** 从现在的位置开始跟手。 */
    fun drag()

    fun release()

    object None : IslandGrip {
        override fun press() = Unit
        override fun drag() = Unit
        override fun release() = Unit
    }
}

/** 按值比较：外形没变时图层不会重建轮廓。圆角矩形由硬件直接裁切，不走离屏缓冲。 */
private data class IslandOutline(val frame: IslandFrame) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(frame.left, 0f, frame.right, frame.bottom, CornerRadius(frame.radius)))
}

/**
 * 胶囊和控制台共用的外壳：外形、底色、描边都跟着同一个进度走，只在图层与绘制阶段读它，动画期间不重组、不重排。
 * 进度为 0 的控制台与胶囊同底同边，两扇窗口才能换手而看不出来；撑开的途中底色由胶囊的近黑渐渐换成微透的玻璃，
 * 描边换成上沿迎光的 1dp 内缘高光（T-129）。画笔都在缓存里建好，每帧只改透明度。
 */
internal fun Modifier.islandShell(
    motion: IslandMotion,
    seed: () -> IslandSeed,
    radiusDp: Float,
    panel: Boolean,
    restingAlpha: () -> Float = { 1f },
): Modifier = graphicsLayer {
    shape = IslandOutline(IslandMorph.frame(motion.form, size.width, size.height, seed(), radiusDp.dp.toPx()))
    clip = true
    alpha = motion.alpha * restingAlpha()
    compositingStrategy = CompositingStrategy.ModulateAlpha
}.drawWithCache {
    val capsule = GlassPalette.IslandCollapsedBg
    val under = capsule.copy(alpha = 1f)
    val glass = Brush.verticalGradient(listOf(GlassPalette.IslandDarkTop, GlassPalette.IslandDarkMid, GlassPalette.IslandDarkBottom))
    val lit = Brush.verticalGradient(0f to GlassPalette.IslandEdgeLit, .5f to GlassPalette.IslandEdgeDim, 1f to GlassPalette.IslandEdgeDim)
    val radius = radiusDp.dp.toPx()
    val line = 1.dp.toPx()
    val rim = Stroke(line)
    onDrawWithContent {
        val open = if (panel) IslandMorph.settle(motion.form) else 0f
        drawRect(under, alpha = IslandMorph.underlay(open, capsule.alpha, GlassPalette.IslandDarkMid.alpha))
        if (open > 0f) drawRect(glass, alpha = open)
        drawContent()
        val frame = IslandMorph.frame(motion.form, size.width, size.height, seed(), radius)
        val at = Offset(frame.left + line / 2f, line / 2f)
        val box = Size((frame.width - line).coerceAtLeast(0f), (frame.bottom - line).coerceAtLeast(0f))
        val corner = CornerRadius((frame.radius - line / 2f).coerceAtLeast(0f))
        if (open < 1f) drawRoundRect(GlassPalette.IslandRim, at, box, corner, rim, alpha = 1f - open)
        if (open > 0f) drawRoundRect(lit, at, box, corner, alpha = open, style = rim)
    }
}

/**
 * 控制台顶部正中的三个圆点：按住就能把整个控制台拖到屏幕任何一个角落（T-129）。
 * 热区只占标题行中间没有按钮的那一段，不抢两侧的启停与收起；读屏用户改用「移到顶部 / 中间 / 底部」。
 */
@Composable
internal fun IslandHandle(grip: IslandGrip, onMoveTo: (IslandPlacementPolicy.Spot) -> Unit, modifier: Modifier = Modifier) {
    val haptics = LocalHapticFeedback.current
    val currentGrip by rememberUpdatedState(grip)
    var held by remember { mutableStateOf(false) }
    Box(
        modifier
            .width(IslandConsoleLayout.HANDLE_WIDTH_DP.dp)
            .height(IslandConsoleLayout.MIN_TOUCH_DP.dp)
            .semantics {
                contentDescription = "移动控制台"
                customActions = IslandPlacementPolicy.Spot.entries.map { spot ->
                    CustomAccessibilityAction(spot.label) {
                        onMoveTo(spot)
                        true
                    }
                }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    val active = currentGrip
                    held = true
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    active.press()
                    active.drag()
                    try {
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            change.consume()
                        }
                    } finally {
                        held = false
                        active.release()
                    }
                }
            },
        contentAlignment = Alignment.TopCenter,
    ) {
        val ink = if (held) GlassPalette.IslandHandleHeld else GlassPalette.IslandHandle
        Row(
            Modifier.padding(top = IslandConsoleLayout.HANDLE_TOP_DP.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            repeat(IslandConsoleLayout.HANDLE_DOTS) {
                Box(Modifier.size(IslandConsoleLayout.HANDLE_DOT_DP.dp).clip(CircleShape).background(ink))
            }
        }
    }
}
