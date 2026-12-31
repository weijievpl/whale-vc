/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.rvc.app.ui.design.WhaleHaptic
import com.rvc.app.ui.design.WhaleHapticPolicy
import com.rvc.app.ui.design.rememberWhaleHaptics
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * T-120：全站唯一的滑杆——细槽、主色填充、浅底主色环的圆钮，颜色跟随当前强调色，不再混进系统默认的粗蓝条。
 * 量程跨过 0（均衡、音调）时从 0 往两边填色。手势、读屏与触感都在 [SlideBar]。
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
    val origin = RackSliderMath.origin(valueRange.start, valueRange.endInclusive)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val groove = GlassPalette.sliderGroove()
    val mark = if (enabled) GlassPalette.Primary else GlassPalette.Ink3
    val knob = GlassPalette.sliderThumb()
    val shade = GlassPalette.rackSliderThumbShadow()
    val density = LocalDensity.current
    val ring = remember(density) { Stroke(with(density) { 2.dp.toPx() }) }
    SlideBar(label, value, valueText, valueRange, onValueChange, modifier, step, enabled, onDragState = onDragState) { at, grow ->
        val pad = RackGeometry.SLIDER_THUMB_PAD_DP.dp.toPx()
        val line = 4.dp.toPx()
        val to = slideSpot(at, pad, rtl)
        drawLine(groove, slideSpot(0f, pad, rtl), slideSpot(1f, pad, rtl), line, StrokeCap.Round)
        drawLine(mark, slideSpot(origin, pad, rtl), to, line, StrokeCap.Round)
        val radius = pad * grow
        drawCircle(shade, radius + 1.dp.toPx(), to + Offset(0f, 1.dp.toPx()))
        drawCircle(knob, radius, to)
        drawCircle(mark, radius - ring.width / 2f, to, style = ring)
    }
}

/**
 * T-129：滑杆的骨架。左右拖、点一下、圆钮跟手、刻度触感与读屏都在这里，长什么样由 [paint] 决定；
 * [WhaleSlider] 与设置页的强调色渐变条（[AccentBar]）共用，手感完全一样。
 *
 * - 整条都是触控区（[height] 矮于 48dp 时由 Compose 往上下补足）。只认左右拖动，竖着滑仍是滚动页面；点一下直接跳到那个位置。
 * - [step] 大于 0 时先吸附再回写，同一格不重复写；圆钮自己始终跟手（T-121），一格一格的只有数值。
 * - 圆钮的位置与缩放只在绘制阶段读，整条自成一层：拖动时每帧只重画这一小条。[paint] 收到的就是这两个数，里面同样不新建对象。
 * - 读屏把它念成一根可调的进度条：名称、当前值、量程、步进都来自同一份参数。
 * - 给了 [glide]，点一下就按它滑过去，数值从别处改了（比如恢复默认）也滑过去；不给就是干脆的一小段。
 */
@Composable
internal fun SlideBar(
    label: String,
    value: Float,
    valueText: String,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    step: Float = 0f,
    enabled: Boolean = true,
    height: Dp = RackGeometry.SLIDER_HEIGHT_DP.dp,
    pad: Dp = RackGeometry.SLIDER_THUMB_PAD_DP.dp,
    heldScale: Float = 1.18f,
    glide: AnimationSpec<Float>? = null,
    onDragState: (Boolean) -> Unit = {},
    paint: DrawScope.(at: Float, grow: Float) -> Unit,
) {
    val min = valueRange.start
    val max = valueRange.endInclusive
    val shown = if (value.isNaN()) min else value.coerceIn(min, max)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val held by rememberUpdatedState(value)
    val send by rememberUpdatedState(onValueChange)
    val notifyDrag by rememberUpdatedState(onDragState)
    val calm by rememberUpdatedState(LocalGlassReduceMotion.current)
    val travel by rememberUpdatedState(glide)
    val haptics = rememberWhaleHaptics()
    val scope = rememberCoroutineScope()
    val thumb = remember(scope) { SliderThumb(scope) }
    SideEffect { thumb.tell(RackSliderMath.fraction(shown, min, max), glide.takeUnless { calm }) }
    var dragging by remember { mutableStateOf(false) }
    val grow = animateFloatAsState(
        targetValue = if (dragging) heldScale else 1f,
        animationSpec = GlassMotion.press(LocalGlassReduceMotion.current),
        label = "slider-knob",
    )
    Canvas(
        modifier
            .fillMaxWidth()
            .height(height)
            .holdsSwipe()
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
                        detectTapGestures { at ->
                            val next = RackSliderMath.snap(sliderValueAt(at.x, pad.toPx(), min, max, rtl) ?: return@detectTapGestures, min, max, step)
                            if (next == held) return@detectTapGestures
                            haptics.perform(WhaleHaptic.PICK)
                            thumb.settle(resting = RackSliderMath.fraction(held, min, max), to = RackSliderMath.fraction(next, min, max), calm = calm, glide = travel)
                            send(next)
                        }
                    }
                    .pointerInput(min, max, step, rtl) {
                        // 本次拖动里最后写出去的值：设置要等下一次重组才回到 held，不靠它去重会把同一格写很多遍。
                        var sent = Float.NaN
                        fun write(x: Float) {
                            val under = sliderValueAt(x, pad.toPx(), min, max, rtl) ?: return
                            thumb.follow(RackSliderMath.fraction(under, min, max))
                            val next = RackSliderMath.snap(under, min, max, step)
                            if (next == sent) return
                            WhaleHapticPolicy.whileSliding(sent, next, min, max, step)?.let(haptics::perform)
                            sent = next
                            send(next)
                        }
                        fun lift() {
                            dragging = false
                            notifyDrag(false)
                            val at = RackSliderMath.fraction(sent, min, max)
                            thumb.settle(resting = at, to = at, calm = calm)
                        }
                        try {
                            detectHorizontalDragGestures(
                                onDragStart = { at ->
                                    dragging = true
                                    notifyDrag(true)
                                    sent = held
                                    write(at.x)
                                },
                                onDragEnd = { lift() },
                                onDragCancel = { lift() },
                            ) { change, _ ->
                                change.consume()
                                write(change.position.x)
                            }
                        } finally {
                            // 拖到一半被收走（滑杆停用、换了量程、离开页面）时系统不会报「松手」，自己收尾，免得圆钮一直是按住的样子。
                            if (dragging) {
                                dragging = false
                                notifyDrag(false)
                                thumb.release()
                            }
                        }
                    },
            )
            .isolateRedraw(),
    ) {
        paint(thumb.position(resting = RackSliderMath.fraction(shown, min, max)), grow.value)
    }
}

/** 圆钮（或槽的两端）此刻的圆心：两端各让出 [padPx]，弹过头也不越出去；从右往左排版时镜像。 */
internal fun DrawScope.slideSpot(fraction: Float, padPx: Float, rtl: Boolean): Offset {
    val x = padPx + (size.width - 2f * padPx).coerceAtLeast(0f) * fraction.coerceIn(0f, 1f)
    return Offset(if (rtl) size.width - x else x, center.y)
}

/** 手指横坐标 → 正下方的数值（还没吸附）；从右往左排版时镜像。宽度未知时返回 null，不写回。 */
private fun PointerInputScope.sliderValueAt(x: Float, padPx: Float, min: Float, max: Float, rtl: Boolean): Float? {
    val width = size.width.toFloat()
    return RackSliderMath.valueAt(if (rtl) width - x else x, width, padPx, min, max)
}

/**
 * 圆钮此刻画在槽的哪里（0..1）。没人碰时跟着数值走；按着时跟手，格与格之间也不跳；
 * 松手或点一下，从眼前的位置滑到吸附好的那一格，等新数值真的到了再交还给它，中途不会退回旧位置。
 */
internal class SliderThumb(private val scope: CoroutineScope) {
    /** NaN 表示没人碰，跟着数值走。 */
    private val live = mutableFloatStateOf(Float.NaN)
    private var sliding: Job? = null

    /** 数值最近一次报上来的位置；还没报过是 NaN。 */
    private var told = Float.NaN

    fun position(resting: Float): Float = live.floatValue.let { if (it.isNaN()) resting else it }

    fun follow(finger: Float) {
        sliding?.cancel()
        live.floatValue = finger
    }

    /** 数值报一声自己在哪，每次重组完都会来。给了 [glide]，没人碰的时候变了也滑过去，不跳。 */
    fun tell(resting: Float, glide: AnimationSpec<Float>? = null) {
        val before = told
        told = resting
        if (glide != null && live.floatValue.isNaN() && !before.isNaN() && before != resting) settle(before, resting, calm = false, glide)
    }

    /**
     * [resting] 是数值原来的位置，[to] 是刚写出去的那一格。新数值要晚几帧才回来，这段时间由这里占着位置，不会往回闪；[calm] 时直接到位。
     * 等了 [HOLD_MS] 还没来，就是没收下（比如引擎把它改小了），也从这里滑回数值真正的位置。
     */
    fun settle(resting: Float, to: Float, calm: Boolean, glide: AnimationSpec<Float>? = null) {
        val from = if (calm) to else position(resting)
        sliding?.cancel()
        if (from.isNaN() || to.isNaN()) return release()
        live.floatValue = from
        val before = told
        val how: AnimationSpec<Float> = if (calm || glide == null) tween(SETTLE_MS) else glide
        sliding = scope.launch {
            animate(from, to, animationSpec = how) { now, _ -> live.floatValue = now }
            var since = Long.MIN_VALUE
            while (told == before && astray(to)) {
                val at = withFrameNanos { it }
                if (since == Long.MIN_VALUE) since = at
                if (at - since >= HOLD_MS * 1_000_000L) break
            }
            if (!calm && astray(to)) animate(to, told, animationSpec = how) { now, _ -> live.floatValue = now }
            live.floatValue = Float.NaN
        }
    }

    /** 数值还不在 [at]。 */
    private fun astray(at: Float): Boolean = !told.isNaN() && abs(told - at) > CLOSE

    fun release() {
        sliding?.cancel()
        live.floatValue = Float.NaN
    }

    companion object {
        const val SETTLE_MS = 120

        /** 最多等新数值这么久。 */
        const val HOLD_MS = 400L

        /** 差得比这还小，肉眼看不出来。 */
        private const val CLOSE = .002f
    }
}
