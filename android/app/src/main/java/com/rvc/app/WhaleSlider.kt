/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * T-120：全站唯一的滑杆——细槽、主色填充、浅底主色环的圆钮，颜色跟随当前强调色，不再混进系统默认的粗蓝条。
 *
 * - 画布本身就是 48dp 触控区。只认左右拖动，竖着滑仍是滚动页面；点一下直接跳到那个位置。
 * - 量程跨过 0（均衡、音调）时从 0 往两边填色。
 * - [step] 大于 0 时先吸附再回写，同一格不重复写；圆钮的缩放只在绘制阶段读，不逐帧重组。
 * - 读屏把它念成一根可调的进度条：名称、当前值、量程、步进都来自同一份参数。
 */
@Composable
internal fun WhaleSlider(
    label: String,
    value: Float,
    valueText: String,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    step: Float = 0f,
    enabled: Boolean = true,
    onDragState: (Boolean) -> Unit = {},
) {
    val min = valueRange.start
    val max = valueRange.endInclusive
    val shown = if (value.isNaN()) min else value.coerceIn(min, max)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val held by rememberUpdatedState(value)
    val send by rememberUpdatedState(onValueChange)
    val notifyDrag by rememberUpdatedState(onDragState)
    var dragging by remember { mutableStateOf(false) }
    val grow = animateFloatAsState(
        targetValue = if (dragging) 1.18f else 1f,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(180),
        label = "slider-knob",
    )
    val groove = GlassPalette.sliderGroove()
    val mark = if (enabled) GlassPalette.Primary else GlassPalette.Ink3
    val knob = GlassPalette.sliderThumb()
    val shade = GlassPalette.rackSliderThumbShadow()
    Canvas(
        modifier
            .fillMaxWidth()
            .height(RackGeometry.SLIDER_HEIGHT_DP.dp)
            .semantics {
                contentDescription = label
                stateDescription = valueText
                progressBarRangeInfo = ProgressBarRangeInfo(shown, min..max, RackSliderMath.spokenSteps(min, max, step))
                if (enabled) {
                    setProgress { target ->
                        send(RackSliderMath.snap(target, min, max, step))
                        true
                    }
                } else {
                    disabled()
                }
            }
            .then(
                if (!enabled) Modifier else Modifier
                    .pointerInput(min, max, step, rtl) {
                        detectTapGestures { at -> sliderValueAt(at.x, min, max, step, rtl)?.let { if (it != held) send(it) } }
                    }
                    .pointerInput(min, max, step, rtl) {
                        // 本次拖动里最后写出去的值：设置要等下一次重组才回到 held，不靠它去重会把同一格写很多遍。
                        var sent = Float.NaN
                        fun write(x: Float) {
                            val next = sliderValueAt(x, min, max, step, rtl) ?: return
                            if (next == sent) return
                            sent = next
                            send(next)
                        }
                        detectHorizontalDragGestures(
                            onDragStart = { at ->
                                dragging = true
                                notifyDrag(true)
                                sent = held
                                write(at.x)
                            },
                            onDragEnd = { dragging = false; notifyDrag(false) },
                            onDragCancel = { dragging = false; notifyDrag(false) },
                        ) { change, _ ->
                            change.consume()
                            write(change.position.x)
                        }
                    },
            ),
    ) {
        val pad = RackGeometry.SLIDER_THUMB_PAD_DP.dp.toPx()
        val line = 4.dp.toPx()
        fun at(fraction: Float): Offset {
            val x = pad + (size.width - 2f * pad).coerceAtLeast(0f) * fraction
            return Offset(if (rtl) size.width - x else x, center.y)
        }
        val from = at(RackSliderMath.origin(min, max))
        val to = at(RackSliderMath.fraction(shown, min, max))
        drawLine(groove, at(0f), at(1f), line, StrokeCap.Round)
        drawLine(mark, from, to, line, StrokeCap.Round)
        val radius = pad * grow.value
        val ring = 2.dp.toPx()
        drawCircle(shade, radius + 1.dp.toPx(), to + Offset(0f, 1.dp.toPx()))
        drawCircle(knob, radius, to)
        drawCircle(mark, radius - ring / 2f, to, style = Stroke(ring))
    }
}

/** 手指横坐标 → 吸附后的数值；从右往左排版时镜像。宽度未知时返回 null，不写回。 */
private fun PointerInputScope.sliderValueAt(x: Float, min: Float, max: Float, step: Float, rtl: Boolean): Float? {
    val width = size.width.toFloat()
    return RackSliderMath.valueAt(if (rtl) width - x else x, width, RackGeometry.SLIDER_THUMB_PAD_DP.dp.toPx(), min, max)
        ?.let { RackSliderMath.snap(it, min, max, step) }
}
