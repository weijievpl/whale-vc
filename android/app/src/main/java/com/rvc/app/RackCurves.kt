/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/** 机架四条曲线的算法（纯 JVM，可单测）：横轴、纵轴一律换算成 0..1 的位置或分贝，像素由画法自己乘。 */
internal object RackCurveMath {
    const val HPF_FLOOR_HZ = 20f
    const val HPF_CEIL_HZ = 2000f
    const val HPF_STEPS = 48
    /** 高通曲线画到多深为止。 */
    const val HPF_DEPTH_DB = 30f
    const val EQ_BANDS = 5

    /** 频率在对数横轴上的位置；曲线、网格线与下方刻度字共用。 */
    fun hpfAt(hz: Float): Float = (ln(hz / HPF_FLOOR_HZ) / ln(HPF_CEIL_HZ / HPF_FLOOR_HZ)).coerceIn(0f, 1f)

    /** 二阶高通在横轴 [at] 处压低多少分贝（0..[HPF_DEPTH_DB]）；正好落在切频上是 3 dB。 */
    fun hpfCut(cutoffHz: Float, at: Float): Float {
        val hz = HPF_FLOOR_HZ * (HPF_CEIL_HZ / HPF_FLOOR_HZ).pow(at)
        val gain = 1f / sqrt(1f + (cutoffHz / hz).pow(4))
        return (-20f * log10(gain.coerceAtLeast(.01f))).coerceIn(0f, HPF_DEPTH_DB)
    }

    /** 电平（-60..0 dB）在格子里的位置。 */
    fun level(db: Float): Float = ((db + 60f) / 60f).coerceIn(0f, 1f)

    /** 噪声门的拐点位置；两端各留一点，拖到头也看得见那颗圆点。 */
    fun gateKnee(thresholdDb: Float): Float = ((thresholdDb + 60f) / 60f).coerceIn(.05f, .95f)

    /** 第 [band] 段的圆点在横轴上的位置：五等分格的正中，与下方五个刻度字同心。 */
    fun eqAt(band: Int): Float = (band + .5f) / EQ_BANDS

    /** 压缩器：输入 [inDb] 时输出多少分贝。 */
    fun compOut(inDb: Float, thresholdDb: Float, ratio: Float, makeupDb: Float): Float {
        val held = if (inDb <= thresholdDb) inDb else thresholdDb + (inDb - thresholdDb) / ratio.coerceAtLeast(1f)
        return (held + makeupDb).coerceIn(-60f, 0f)
    }
}

/**
 * 四条响应曲线共用的三种颜色。
 * T-121：路径、画笔、渐变、虚线在建缓存时备好一次；参数以函数传进来、只在绘制阶段读——
 * 拖滑杆时每走一格，把同一条路径倒空重描、重画这一小块，不重组，也不新建对象。
 */
private data class CurveInk(val accent: Color, val grid: Color, val knot: Color)

private fun curveInk() = CurveInk(GlassPalette.Primary, GlassPalette.Line, GlassPalette.rackCurveKnot())

private fun Density.curveLine() = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)

private fun Density.dashes(length: Dp): PathEffect = PathEffect.dashPathEffect(floatArrayOf(length.toPx(), length.toPx()))

/** 当前参数落在曲线上的那一点：主色圆点，中间一粒浅芯。 */
private fun DrawScope.drawKnot(ink: CurveInk, at: Offset, radius: Dp = 3.5.dp, core: Dp = 1.6.dp) {
    drawCircle(ink.accent, radius.toPx(), at)
    drawCircle(ink.knot, core.toPx(), at)
}

private data class HpfCurve(val ink: CurveInk, val cutoffHz: () -> Float)

private val HpfCurveDraw: CacheDrawScope.(HpfCurve) -> DrawResult = { curve ->
    val ink = curve.ink
    val w = size.width
    val h = size.height
    val top = h * .20f
    val foot = h * .92f
    // 对数网格线与下方刻度字一一对齐。
    val grid = floatArrayOf(RackCurveMath.hpfAt(100f) * w, RackCurveMath.hpfAt(300f) * w, RackCurveMath.hpfAt(1000f) * w)
    val hair = .8.dp.toPx()
    val line = Path()
    val area = Path()
    val stroke = curveLine()
    val wash = Brush.verticalGradient(listOf(ink.accent.copy(alpha = .28f), ink.accent.copy(alpha = .02f)))
    val drop = dashes(3.dp)
    val guide = ink.accent.copy(alpha = .55f)
    var traced = Float.NaN
    onDrawBehind {
        val cutoff = curve.cutoffHz()
        if (cutoff != traced) {
            traced = cutoff
            line.rewind()
            area.rewind()
            area.moveTo(0f, h)
            for (i in 0..RackCurveMath.HPF_STEPS) {
                val at = i / RackCurveMath.HPF_STEPS.toFloat()
                val y = top + RackCurveMath.hpfCut(cutoff, at) / RackCurveMath.HPF_DEPTH_DB * (foot - top)
                if (i == 0) line.moveTo(0f, y) else line.lineTo(at * w, y)
                area.lineTo(at * w, y)
            }
            area.lineTo(w, h)
            area.close()
        }
        for (x in grid) drawLine(ink.grid, Offset(x, 0f), Offset(x, h), hair)
        drawLine(ink.grid, Offset(0f, top), Offset(w, top), hair)
        drawPath(area, wash)
        drawPath(line, ink.accent, style = stroke)
        val knee = Offset(RackCurveMath.hpfAt(cutoff) * w, top + 3f / RackCurveMath.HPF_DEPTH_DB * (foot - top))
        drawLine(guide, knee, Offset(knee.x, h), 1.dp.toPx(), pathEffect = drop)
        drawKnot(ink, knee)
    }
}

/** 高通滤波响应曲线。 */
internal fun Modifier.hpfCurve(cutoffHz: () -> Float): Modifier = isolateRedraw().drawCached(HpfCurve(curveInk(), cutoffHz), HpfCurveDraw)

private data class GateCurve(val ink: CurveInk, val muted: Color, val thresholdDb: () -> Float)

private val GateCurveDraw: CacheDrawScope.(GateCurve) -> DrawResult = { curve ->
    val ink = curve.ink
    val w = size.width
    val h = size.height
    val line = Path()
    val stroke = curveLine()
    val diagonal = dashes(4.dp)
    val drop = dashes(3.dp)
    val guide = ink.accent.copy(alpha = .5f)
    var traced = Float.NaN
    onDrawBehind {
        val at = RackCurveMath.gateKnee(curve.thresholdDb())
        val knee = Offset(w * at, h * (1f - at))
        if (at != traced) {
            traced = at
            line.rewind()
            line.moveTo(0f, h * .96f)
            line.lineTo(knee.x * .92f, h * .94f)
            line.lineTo(knee.x, knee.y)
            line.lineTo(w, 0f)
        }
        drawLine(ink.grid, Offset(0f, h), Offset(w, 0f), 1.dp.toPx(), pathEffect = diagonal)
        drawRect(curve.muted, size = Size(knee.x, h))
        drawPath(line, ink.accent, style = stroke)
        drawLine(guide, Offset(knee.x, 0f), Offset(knee.x, h), 1.dp.toPx(), pathEffect = drop)
        drawKnot(ink, knee)
    }
}

/** 噪声门传输曲线：门限以左的一段是被压低的底噪。 */
internal fun Modifier.gateCurve(thresholdDb: () -> Float): Modifier =
    isolateRedraw().drawCached(GateCurve(curveInk(), GlassPalette.Ink3.copy(alpha = .08f), thresholdDb), GateCurveDraw)

private data class EqCurve(val ink: CurveInk, val gains: () -> List<Float>)

private val EqCurveDraw: CacheDrawScope.(EqCurve) -> DrawResult = { curve ->
    val ink = curve.ink
    val w = size.width
    val h = size.height
    val middle = h / 2f
    val xs = FloatArray(RackCurveMath.EQ_BANDS) { w * RackCurveMath.eqAt(it) }
    val ys = FloatArray(RackCurveMath.EQ_BANDS)
    val line = Path()
    val area = Path()
    val stroke = Stroke(2.dp.toPx(), cap = StrokeCap.Round)
    val wash = ink.accent.copy(alpha = .18f)
    val hair = .7.dp.toPx()
    var traced: List<Float>? = null
    fun Path.trace() {
        rewind()
        moveTo(0f, ys[0])
        lineTo(xs[0], ys[0])
        for (i in 1..xs.lastIndex) {
            val between = (xs[i - 1] + xs[i]) / 2f
            cubicTo(between, ys[i - 1], between, ys[i], xs[i], ys[i])
        }
        lineTo(w, ys[ys.lastIndex])
    }
    onDrawBehind {
        val gains = curve.gains()
        if (gains != traced) {
            traced = gains
            for (i in ys.indices) ys[i] = middle - gains.getOrElse(i) { 0f }.coerceIn(-12f, 12f) / 12f * (h * .44f)
            line.trace()
            area.trace()
            area.lineTo(w, middle)
            area.lineTo(0f, middle)
            area.close()
        }
        drawLine(ink.grid, Offset(0f, middle), Offset(w, middle), 1.dp.toPx())
        drawPath(area, wash)
        drawPath(line, ink.accent, style = stroke)
        for (i in xs.indices) {
            drawLine(ink.grid, Offset(xs[i], 0f), Offset(xs[i], h), hair)
            drawKnot(ink, Offset(xs[i], ys[i]), radius = 3.2.dp, core = 1.4.dp)
        }
    }
}

/** 五段均衡的频谱曲线。 */
internal fun Modifier.eqCurve(gains: () -> List<Float>): Modifier = isolateRedraw().drawCached(EqCurve(curveInk(), gains), EqCurveDraw)

private data class CompCurve(val ink: CurveInk, val thresholdDb: () -> Float, val ratio: () -> Float, val makeupDb: () -> Float)

private val CompCurveDraw: CacheDrawScope.(CompCurve) -> DrawResult = { curve ->
    val ink = curve.ink
    val w = size.width
    val h = size.height
    val line = Path()
    val stroke = curveLine()
    val diagonal = dashes(4.dp)
    onDrawBehind {
        val threshold = curve.thresholdDb()
        val ratio = curve.ratio()
        val makeup = curve.makeupDb()
        val knee = Offset(w * RackCurveMath.level(threshold), h * (1f - RackCurveMath.level(RackCurveMath.compOut(threshold, threshold, ratio, makeup))))
        line.rewind()
        line.moveTo(0f, h * (1f - RackCurveMath.level(RackCurveMath.compOut(-60f, threshold, ratio, makeup))))
        line.lineTo(knee.x, knee.y)
        line.lineTo(w, h * (1f - RackCurveMath.level(RackCurveMath.compOut(0f, threshold, ratio, makeup))))
        // 1:1 参考对角线
        drawLine(ink.grid, Offset(0f, h), Offset(w, 0f), 1.dp.toPx(), pathEffect = diagonal)
        drawPath(line, ink.accent, style = stroke)
        drawKnot(ink, knee)
    }
}

/** 压缩器传输曲线：拐点落在门限上，抬高多少看补偿。 */
internal fun Modifier.compCurve(thresholdDb: () -> Float, ratio: () -> Float, makeupDb: () -> Float): Modifier =
    isolateRedraw().drawCached(CompCurve(curveInk(), thresholdDb, ratio, makeupDb), CompCurveDraw)

private data class ModuleMark(val kind: String, val ink: Color)

private val ModuleMarkDraw: CacheDrawScope.(ModuleMark) -> DrawResult = { mark ->
    val w = size.width
    val h = size.height
    val line = Path()
    val knots = Path()
    fun trace(vararg xy: Float) {
        line.moveTo(w * xy[0], h * xy[1])
        for (i in 2 until xy.size step 2) line.lineTo(w * xy[i], h * xy[i + 1])
    }
    fun knot(x: Float, y: Float, radius: Dp) = knots.addOval(Rect(center = Offset(w * x, h * y), radius = radius.toPx()))
    when (mark.kind) {
        // 高通：低频一侧抬不起来
        "hpf" -> {
            trace(.10f, .82f, .38f, .28f, .90f, .28f)
            knot(.38f, .28f, 2.dp)
        }
        // 噪声门：过了门限才放行
        "gate" -> trace(.10f, .82f, .45f, .82f, .45f, .22f, .90f, .22f)
        // 均衡：三根推子
        "eq" -> {
            trace(.20f, .16f, .20f, .84f)
            trace(.50f, .16f, .50f, .84f)
            trace(.80f, .16f, .80f, .84f)
            knot(.20f, .64f, 2.4.dp)
            knot(.50f, .34f, 2.4.dp)
            knot(.80f, .54f, 2.4.dp)
        }
        // 去齿音：平直后在高频端下压
        "deess" -> {
            trace(.10f, .40f, .56f, .40f, .90f, .78f)
            knot(.56f, .40f, 2.2.dp)
        }
        // 压缩：过了拐点就变平缓
        "comp" -> {
            trace(.12f, .86f, .54f, .44f, .88f, .30f)
            knot(.54f, .44f, 2.2.dp)
        }
        // 总机架：两根横推子
        else -> {
            trace(.14f, .34f, .86f, .34f)
            trace(.14f, .68f, .86f, .68f)
            knot(.64f, .34f, 2.5.dp)
            knot(.36f, .68f, 2.5.dp)
        }
    }
    val stroke = Stroke(1.65.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val faint = mark.ink.copy(alpha = .45f)
    onDrawBehind {
        if (mark.kind == "gate") drawLine(faint, Offset(w * .10f, h * .55f), Offset(w * .90f, h * .55f), 1.dp.toPx())
        drawPath(line, mark.ink, style = stroke)
        drawPath(knots, mark.ink)
    }
}

/** DSP 模块的线性图标（高通 / 噪声门 / 均衡器 / 去齿音 / 压缩器 / 总机架）。 */
internal fun Modifier.moduleMark(kind: String, ink: Color): Modifier = drawCached(ModuleMark(kind, ink), ModuleMarkDraw)
