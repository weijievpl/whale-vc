/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.rvc.app.rack.Band
import com.rvc.app.rack.BandShape
import com.rvc.app.rack.EqAxis
import com.rvc.app.rack.EqLimits
import com.rvc.app.rack.EqResponse
import com.rvc.app.rack.EqTouch
import com.rvc.app.rack.RackHand
import com.rvc.app.rack.RackSpot
import com.rvc.app.rack.RackView
import com.rvc.app.ui.design.WhaleHaptic
import com.rvc.app.ui.design.rememberWhaleHaptics
import kotlin.math.roundToInt

/** 五段均衡在屏幕上和读屏里怎么说（纯 JVM）。 */
internal object EqWords {
    /** 选中的那一段：「第 2 段　400 Hz　-2.5 dB　Q 0.90」。 */
    fun reading(band: Int, p: EchidnaRack.Params): String = "第 ${band + 1} 段　${p.eqHz[band].roundToInt()} Hz　${gain(p.eqGains[band])} dB　Q ${q(p.eqQ[band])}"

    fun spoken(band: Int, p: EchidnaRack.Params): String =
        "第 ${band + 1} 段，${p.eqHz[band].roundToInt()} 赫兹，${level(p.eqGains[band])}，Q ${q(p.eqQ[band])}"

    /** AI 换上的那几段：没有圆点可以一个个选，一口气念完。 */
    fun spoken(bands: List<Band>): String = bands.withIndex().joinToString("；", "AI 调的 ${bands.size} 段，只能看。") { (i, b) ->
        val shape = when (b.shape) {
            BandShape.PEAK -> ""
            BandShape.LOW_SHELF -> "以下整片"
            BandShape.HIGH_SHELF -> "以上整片"
        }
        "第 ${i + 1} 段，${b.hz.roundToInt()} 赫兹$shape，${level(b.gainDb)}，Q ${q(b.q)}"
    }

    private fun level(db: Float): String {
        val size = "%.1f".format(java.util.Locale.US, kotlin.math.abs(db))
        return if (size == "0.0") "0 分贝" else if (db < 0f) "负 $size 分贝" else "正 $size 分贝"
    }

    private fun gain(db: Float): String = RackSliderMath.format(db, 1, "", showPlus = true)

    private fun q(q: Float): String = "%.2f".format(java.util.Locale.US, q)
}

private data class EqGrid(val hair: Color, val zero: Color, val ink: Color, val levels: List<TextLayoutResult>)

/** 底下的格子和刻度字：拖点的时候这一层一笔都不重画。 */
private val EqGridDraw: CacheDrawScope.(EqGrid) -> DrawResult = { grid ->
    val thin = .7.dp.toPx()
    val firm = 1.2.dp.toPx()
    val inset = 4.dp.toPx()
    onDrawBehind {
        for (hz in EqAxis.MARKS_HZ) EqAxis.x(hz, size.width).let { drawLine(grid.hair, Offset(it, 0f), Offset(it, size.height), thin) }
        for (i in LEVELS_DB.indices) {
            val y = EqAxis.y(LEVELS_DB[i], size.height)
            if (LEVELS_DB[i] == 0f) drawLine(grid.zero, Offset(0f, y), Offset(size.width, y), firm) else drawLine(grid.hair, Offset(0f, y), Offset(size.width, y), thin)
            drawText(grid.levels[i], grid.ink, Offset(inset, y - grid.levels[i].size.height))
        }
    }
}

private val LEVELS_DB = floatArrayOf(6f, 0f, -6f)

private data class EqMarks(val ink: Color, val marks: List<TextLayoutResult>)

/** 频率刻度字；字号调大后挤在一起的跳过。 */
private val EqMarksDraw: CacheDrawScope.(EqMarks) -> DrawResult = { row ->
    onDrawBehind {
        var end = Float.NEGATIVE_INFINITY
        for (i in row.marks.indices) {
            val word = row.marks[i]
            val x = (EqAxis.x(EqAxis.MARKS_HZ[i], size.width) - word.size.width / 2f).coerceAtMost(size.width - word.size.width)
            if (x < end) continue
            drawText(word, row.ink, Offset(x, 0f))
            end = x + word.size.width + 4.dp.toPx()
        }
    }
}

private data class EqCurve(
    val accent: Color,
    val core: Color,
    val ink: Color,
    val numbers: List<TextLayoutResult>,
    val rack: () -> EchidnaRack.Params,
    val selected: () -> Int,
)

/** 会动的那一层：合成频响、选中那一段的虚线、五个点（AI 换掉过的没有这五个点）。最新的位置只在这里读，拖的时候不重组。 */
private val EqCurveDraw: CacheDrawScope.(EqCurve) -> DrawResult = { curve ->
    val w = size.width
    val h = size.height
    val response = EqResponse()
    val line = Path()
    val area = Path()
    val alone = Path()
    val stroke = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val dashed = Stroke(1.2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())))
    val ring = Stroke(1.6.dp.toPx())
    val wash = curve.accent.copy(alpha = .16f)
    val faint = curve.accent.copy(alpha = .7f)
    val dot = 6.dp.toPx()
    val halo = 10.dp.toPx()
    val arm = 4.dp.toPx()
    val floor = EqAxis.y(0f, h)
    var shown = EqTouch.NONE
    // 低频掉到 -12 dB 以下的那一截到第几个点为止。
    var sunk = -1
    fun Path.trace(db: FloatArray) {
        rewind()
        for (i in db.indices) {
            // 出了画布的部分只多画一点点，剩下的由裁切管。
            val y = EqAxis.y(db[i].coerceIn(-EqAxis.TOP_DB - 1f, EqAxis.TOP_DB + 1f), h)
            val x = w * i / (EqResponse.POINTS - 1)
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
    }
    onDrawBehind {
        val p = curve.rack()
        val band = curve.selected()
        val changed = response.update(p)
        if (changed) {
            line.trace(response.total)
            area.trace(response.total)
            area.lineTo(w, floor)
            area.lineTo(0f, floor)
            area.close()
            sunk = -1
            while (sunk + 1 < EqResponse.POINTS && response.total[sunk + 1] < -EqAxis.TOP_DB) sunk++
        }
        if (changed || shown != band) {
            shown = band
            alone.trace(response.single(band))
        }
        val lit = p.masterEnabled && p.eqOn
        val pro = p.proBands
        clipRect {
            drawPath(area, wash)
            if (lit && pro == null && p.eqGains[band] != 0f) drawPath(alone, faint, style = dashed)
            drawPath(line, curve.accent, style = stroke)
        }
        if (sunk >= 0) {
            val x = maxOf(w * sunk / (EqResponse.POINTS - 1), arm)
            drawLine(curve.accent, Offset(x, h - 4 * arm), Offset(x, h - arm), ring.width, StrokeCap.Round)
            drawLine(curve.accent, Offset(x - arm, h - 2 * arm), Offset(x, h - arm), ring.width, StrokeCap.Round)
            drawLine(curve.accent, Offset(x + arm, h - 2 * arm), Offset(x, h - arm), ring.width, StrokeCap.Round)
        }
        // 换掉了五段的那几段只标个位置，没有编号，也拖不动。
        if (pro != null) {
            for (i in pro.indices) drawCircle(curve.accent, dot / 2f, Offset(EqAxis.x(pro[i].hz, w), EqTouch.pointY(pro[i].gainDb, h)))
            return@onDrawBehind
        }
        for (i in 0 until p.eqHz.size) {
            val at = Offset(EqAxis.x(p.eqHz[i], w), EqTouch.pointY(p.eqGains[i], h))
            if (lit) drawCircle(curve.accent, dot, at) else drawCircle(curve.core, dot, at)
            if (!lit) drawCircle(curve.accent, dot - ring.width / 2f, at, style = ring)
            if (i == band) drawCircle(curve.accent, halo, at, style = ring)
            val word = curve.numbers[i]
            val above = at.y - halo - word.size.height
            drawText(word, curve.ink, Offset(at.x - word.size.width / 2f, if (above >= 0f) above else at.y + halo))
        }
    }
}

/**
 * T-205：可以直接拖的五段均衡。实线是五段加高通合起来的真实频响，照出货的滤波器公式算，不拿曲线去凑点；
 * 点标在各段自己的增益上，所以点不一定落在线上。
 *
 * 按在点上：左右是频率，上下是增益，整个动作归画布，页面不滚也不翻；按在空白处照常上下滚页面。双击一个点复位这一段。
 */
@Composable
internal fun EqCanvas(view: State<RackView>, settled: State<EchidnaRack.Params>, hand: RackHand, selected: Int, onSelect: (Int) -> Unit) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val micro = remember { TextStyle(fontSize = WhaleType.Micro).merge(WhaleType.Tabular) }
    val chosen = rememberUpdatedState(selected)
    val choose by rememberUpdatedState(onSelect)
    val haptics = rememberWhaleHaptics()
    val rack: () -> EchidnaRack.Params = remember(view) { { view.value.rack } }
    val pick: () -> Int = remember { { chosen.value } }
    // 频率轴在哪种语言里都是左低右高。
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(Modifier.fillMaxWidth()) {
            BoxWithConstraints(Modifier.fillMaxWidth().height(CANVAS_HEIGHT_DP.dp).semantics { isTraversalGroup = true }) {
                val grid = EqGrid(
                    GlassPalette.Line, GlassPalette.Ink3, GlassPalette.Ink2,
                    remember(measurer, density) { LEVELS_DB.map { measurer.measure(RackSliderMath.format(it, 0, "", showPlus = true), micro) } },
                )
                val curve = EqCurve(
                    GlassPalette.Primary, GlassPalette.rackCurveKnot(), GlassPalette.Ink,
                    remember(measurer, density) { List(EchidnaRack.EQ_HZ.size) { measurer.measure("${it + 1}", micro) } }, rack, pick,
                )
                Spacer(Modifier.fillMaxSize().drawCached(grid, EqGridDraw))
                Spacer(
                    Modifier
                        .fillMaxSize()
                        .holdsSwipe()
                        .pointerInput(hand) {
                            val touch = EqTouch(viewConfiguration.touchSlop, REACH_DP.dp.toPx(), viewConfiguration.doubleTapTimeoutMillis)
                            try {
                                awaitEachGesture {
                                    val down = awaitFirstDown()
                                    val w = size.width.toFloat()
                                    val h = size.height.toFloat()
                                    val band = touch.down(down.position.x, down.position.y, w, h, rack(), pick())
                                    if (band == EqTouch.NONE) return@awaitEachGesture
                                    down.consume()
                                    if (band != pick()) {
                                        haptics.perform(WhaleHaptic.PICK)
                                        choose(band)
                                    }
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val finger = event.changes.firstOrNull { it.id == down.id }
                                        // 又按下一根手指，或者这根被别处抢走了：这一次不算。
                                        if (finger == null || finger.isConsumed || event.changes.count { it.pressed } > 1) {
                                            if (touch.cancel()) hand.cancel()
                                            break
                                        }
                                        if (finger.changedToUpIgnoreConsumed()) {
                                            finger.consume()
                                            when (touch.lift(finger.uptimeMillis)) {
                                                EqTouch.Lift.DROP -> hand.commit()
                                                EqTouch.Lift.DOUBLE_TAP -> {
                                                    haptics.perform(WhaleHaptic.PICK)
                                                    hand.resetBand(band)
                                                }
                                                EqTouch.Lift.TAP -> Unit
                                            }
                                            break
                                        }
                                        touch.move(finger.position.x, finger.position.y, w, h)?.let { next -> hand.preview { next } }
                                        finger.consume()
                                    }
                                }
                            } finally {
                                // 换音色、离开页面、窗口失去焦点：系统把手势收走，不会再有「松手」。
                                if (touch.cancel()) hand.cancel()
                            }
                        }
                        .isolateRedraw()
                        .drawCached(curve, EqCurveDraw),
                )
                val width = constraints.maxWidth.toFloat()
                val height = constraints.maxHeight.toFloat()
                val drawn by remember(settled) { derivedStateOf { settled.value.proBands } }
                val fixed = drawn
                if (fixed != null) Box(Modifier.fillMaxSize().semantics { contentDescription = EqWords.spoken(fixed) })
                else for (band in EchidnaRack.EQ_HZ.indices) EqPoint(band, settled, hand, band == selected, width, height) { choose(band) }
            }
            val row = EqMarks(GlassPalette.Ink2, remember(measurer, density) { EqAxis.MARKS_HZ.map { measurer.measure(EqAxis.mark(it), micro) } })
            Spacer(Modifier.fillMaxWidth().height(with(density) { (WhaleType.Micro.toPx() * 1.6f).toDp() }).drawCached(row, EqMarksDraw))
        }
    }
}

/** 给读屏的五个点：不用二维拖动，音量键调增益，操作菜单里调频率和窄度。拖着的时候不跟着变，松手才报新的。 */
@Composable
private fun EqPoint(band: Int, settled: State<EchidnaRack.Params>, hand: RackHand, selected: Boolean, width: Float, height: Float, onSelect: () -> Unit) {
    val p = settled.value
    fun action(label: String, change: (EchidnaRack.Params) -> EchidnaRack.Params) = CustomAccessibilityAction(label) {
        hand.edit(change)
        true
    }
    Box(
        Modifier
            .absoluteOffset {
                val half = REACH_DP.dp.roundToPx()
                IntOffset(EqAxis.x(p.eqHz[band], width).roundToInt() - half, EqTouch.pointY(p.eqGains[band], height).roundToInt() - half)
            }
            .size((2 * REACH_DP).dp)
            .semantics {
                contentDescription = EqWords.spoken(band, p)
                // 照编号念，不按点画得高低。
                traversalIndex = band.toFloat()
                stateDescription = if (selected) "已选中" else "未选中"
                this.selected = selected
                progressBarRangeInfo = ProgressBarRangeInfo(p.eqGains[band].coerceIn(GAINS), GAINS, 0)
                onClick("选中这一段") {
                    onSelect()
                    true
                }
                setProgress { wanted ->
                    hand.edit { EqLimits.set(it, band, gainDb = wanted) }
                    true
                }
                customActions = listOf(
                    action("频率高一点") { EqLimits.set(it, band, hz = it.eqHz[band] * NUDGE) },
                    action("频率低一点") { EqLimits.set(it, band, hz = it.eqHz[band] / NUDGE) },
                    action("管得窄一点") { EqLimits.set(it, band, q = it.eqQ[band] + .1f) },
                    action("管得宽一点") { EqLimits.set(it, band, q = it.eqQ[band] - .1f) },
                    CustomAccessibilityAction("复位这一段") {
                        hand.resetBand(band)
                        true
                    },
                )
            },
    )
}

private fun RackHand.resetBand(band: Int) = editUndoable(RackSpot.TONE, "第 ${band + 1} 段已复位") { EqLimits.reset(it, band) }

private const val CANVAS_HEIGHT_DP = 176

/** 命中直径 48 dp。 */
private const val REACH_DP = 24
private const val NUDGE = 1.06f
private val GAINS = -EqLimits.GAIN_DB..EqLimits.GAIN_DB
