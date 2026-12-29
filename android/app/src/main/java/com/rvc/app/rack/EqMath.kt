/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** T-205：均衡画布的坐标（纯 JVM）。横轴 20 Hz–20 kHz 按对数走，纵轴 ±12 dB；从右往左的语言里也是左低右高。 */
internal object EqAxis {
    const val LOW_HZ = 20f
    const val HIGH_HZ = 20_000f
    const val TOP_DB = 12f
    val MARKS_HZ = floatArrayOf(50f, 100f, 200f, 500f, 1_000f, 2_000f, 5_000f, 10_000f, 16_000f)

    fun x(hz: Float, width: Float): Float = width * ln(hz / LOW_HZ) / ln(HIGH_HZ / LOW_HZ)

    fun hz(x: Float, width: Float): Float = LOW_HZ * (HIGH_HZ / LOW_HZ).pow(x / width)

    fun y(db: Float, height: Float): Float = height * (TOP_DB - db) / (2f * TOP_DB)

    fun db(y: Float, height: Float): Float = TOP_DB - 2f * TOP_DB * y / height

    /** 刻度上写的字。 */
    fun mark(hz: Float): String = if (hz >= 1_000f) "${(hz / 1_000f).toInt()}k" else "${hz.toInt()}"
}

/** 每一段能调到哪里。 */
internal object EqLimits {
    val HZ = listOf(50f..220f, 180f..650f, 600f..1_800f, 1_600f..5_000f, 4_500f..14_000f)
    const val GAIN_DB = 6f
    const val GAIN_STEP = 0.1f
    const val Q_MIN = 0.4f
    const val Q_MAX = 3f
    const val Q_STEP = 0.05f

    /** 相邻两段的频率至少差这么多倍：点不会叠在一起，也不会换了次序。 */
    const val APART = 1.12f

    /** 第 [band] 段想去 [wanted]，实际能去哪里。 */
    fun hzFor(p: EchidnaRack.Params, band: Int, wanted: Float): Float {
        val low = maxOf(HZ[band].start, if (band > 0) p.eqHz[band - 1] * APART else 0f)
        val high = minOf(HZ[band].endInclusive, if (band < p.eqHz.lastIndex) p.eqHz[band + 1] / APART else Float.MAX_VALUE)
        if (!wanted.isFinite() || low > high) return p.eqHz[band]
        return round(wanted.coerceIn(low, high), hzStep(wanted)).coerceIn(low, high)
    }

    /** 旧的自定义参数最多有 ±12 dB：不因为横着挪了一下就悄悄收回来。 */
    fun gainFor(p: EchidnaRack.Params, band: Int, wanted: Float): Float {
        val now = p.eqGains[band]
        if (!wanted.isFinite()) return now
        return round(wanted, GAIN_STEP).coerceIn(minOf(-GAIN_DB, now), maxOf(GAIN_DB, now))
    }

    fun qFor(wanted: Float): Float = round(wanted, Q_STEP).coerceIn(Q_MIN, Q_MAX)

    fun hzStep(hz: Float): Float = when {
        hz < 200f -> 1f
        hz < 1_000f -> 5f
        hz < 5_000f -> 10f
        else -> 50f
    }

    /** 改第 [band] 段；没给的那几样原样留着。 */
    fun set(p: EchidnaRack.Params, band: Int, hz: Float? = null, gainDb: Float? = null, q: Float? = null): EchidnaRack.Params = p.copy(
        eqHz = if (hz == null) p.eqHz else p.eqHz.with(band, hzFor(p, band, hz)),
        eqGains = if (gainDb == null) p.eqGains else p.eqGains.with(band, gainFor(p, band, gainDb)),
        eqQ = if (q == null) p.eqQ else p.eqQ.with(band, qFor(q)),
    )

    /** 这一段回到什么都不做。 */
    fun reset(p: EchidnaRack.Params, band: Int): EchidnaRack.Params =
        set(p, band, hz = EchidnaRack.EQ_HZ[band], gainDb = 0f, q = EchidnaRack.EQ_Q[band])

    /** 先算整格再乘回去，免得 0.1 一格加出 2.4999998。 */
    fun round(value: Float, step: Float): Float = (Math.round(value.toDouble() / step.toDouble()) * step.toString().toDouble()).toFloat()

    private fun List<Float>.with(at: Int, value: Float): List<Float> = List(size) { if (it == at) value else this[it] }
}

/**
 * 五段均衡加变声后高通的真实频响：256 个点按对数排开，照 C++ 那一份的公式算 |H(z)|。
 *
 * 每个点要用的正弦余弦开页面时算好一次；拖一个点只重算那一段，再把几段加起来。算的时候不建新对象，绘制里可以直接调。
 * 不含去齿音、压缩这些跟着声音走的，也不含自动让出来的余量。
 */
internal class EqResponse {
    val total = FloatArray(POINTS)

    /** 第 0 份是高通，后面五份是五段。 */
    private val parts = Array(1 + BANDS) { FloatArray(POINTS) }
    private val seen = FloatArray(1 + 3 * BANDS) { Float.NaN }
    private var bandsOn = false
    private var drawn = false

    /** 第 [band] 段单独的那条线，均衡关着也算得出来。 */
    fun single(band: Int): FloatArray = parts[1 + band]

    /** 照 [p] 重算。true = 有变化。 */
    fun update(p: EchidnaRack.Params): Boolean {
        var changed = !drawn || bandsOn != p.eqOn
        bandsOn = p.eqOn
        drawn = true
        val cut = p.postHz
        if (seen[0] != cut) {
            seen[0] = cut
            if (cut > 0f) highpass(cut.toDouble(), parts[0]) else parts[0].fill(0f)
            changed = true
        }
        for (band in 0 until BANDS) {
            val hz = p.eqHz[band]
            val gain = p.eqGains[band]
            val q = p.eqQ[band]
            val at = 1 + 3 * band
            if (seen[at] == hz && seen[at + 1] == gain && seen[at + 2] == q) continue
            seen[at] = hz
            seen[at + 1] = gain
            seen[at + 2] = q
            if (gain == 0f) parts[1 + band].fill(0f) else peaking(hz.toDouble(), gain.toDouble(), q.toDouble(), parts[1 + band])
            changed = true
        }
        if (changed) for (i in 0 until POINTS) {
            var sum = parts[0][i]
            if (bandsOn) for (band in 1..BANDS) sum += parts[band][i]
            total[i] = sum
        }
        return changed
    }

    private fun highpass(hz: Double, into: FloatArray) {
        val w = 2 * PI * hz / RATE
        val alpha = sin(w) / sqrt(2.0)
        val open = (1 + cos(w)) / 2
        trace(open, -2 * open, open, 1 + alpha, -2 * cos(w), 1 - alpha, into)
    }

    private fun peaking(hz: Double, gainDb: Double, q: Double, into: FloatArray) {
        val w = 2 * PI * hz / RATE
        val alpha = sin(w) / (2 * q)
        val level = 10.0.pow(gainDb / 40)
        val turn = -2 * cos(w)
        trace(1 + alpha * level, turn, 1 - alpha * level, 1 + alpha / level, turn, 1 - alpha / level, into)
    }

    private fun trace(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double, into: FloatArray) {
        for (i in 0 until POINTS) {
            val above = hypot(b0 + b1 * COS[i] + b2 * COS2[i], b1 * SIN[i] + b2 * SIN2[i])
            val below = hypot(a0 + a1 * COS[i] + a2 * COS2[i], a1 * SIN[i] + a2 * SIN2[i])
            into[i] = (20 * log10(maxOf(above / below, 1e-6))).toFloat()
        }
    }

    companion object {
        const val POINTS = 256
        private const val BANDS = 5
        private const val RATE = 48_000.0

        /** 第 [i] 个点是多少赫兹。 */
        fun hzAt(i: Int): Float = EqAxis.hz(i.toFloat(), (POINTS - 1).toFloat())

        private val ANGLE = DoubleArray(POINTS) { 2 * PI * EqAxis.LOW_HZ * (EqAxis.HIGH_HZ / EqAxis.LOW_HZ).toDouble().pow(it / (POINTS - 1.0)) / RATE }
        private val COS = DoubleArray(POINTS) { cos(ANGLE[it]) }
        private val SIN = DoubleArray(POINTS) { sin(ANGLE[it]) }
        private val COS2 = DoubleArray(POINTS) { cos(2 * ANGLE[it]) }
        private val SIN2 = DoubleArray(POINTS) { sin(2 * ANGLE[it]) }
    }
}

/**
 * 画布上的一根手指（纯 JVM）：按在点上才归画布，按在空白处一概不管，留给页面上下滚。
 *
 * 拖的是「从按下的地方挪了多少」，手指按偏了点也不会跳过来。左右是频率，上下是增益，两个方向都归它。
 */
internal class EqTouch(private val slopPx: Float, private val reachPx: Float, private val doubleTapMs: Long) {
    enum class Lift { TAP, DOUBLE_TAP, DROP }

    /** 正按着第几段；没按着是 [NONE]。 */
    var band = NONE
        private set

    /** 已经开始拖了。 */
    var moving = false
        private set
    private var from: EchidnaRack.Params? = null
    private var startX = 0f
    private var startY = 0f
    private var lastTap = NONE
    private var lastTapAt = 0L

    /** 按下。返回按中第几段；几个点挨着时取最近的，一样近取正选着的，再取靠前的。 */
    fun down(x: Float, y: Float, width: Float, height: Float, p: EchidnaRack.Params, selected: Int): Int {
        band = NONE
        moving = false
        var best = reachPx
        for (i in p.eqHz.indices) {
            val away = hypot(x - EqAxis.x(p.eqHz[i], width), y - pointY(p.eqGains[i], height))
            val closer = if (band == NONE) away <= best else away < best - TIE_PX || (i == selected && away <= best + TIE_PX)
            if (closer) {
                band = i
                best = away
            }
        }
        from = p
        startX = x
        startY = y
        return band
    }

    /** 挪到这里该是什么参数；还没挪过门槛、或者没按着点，返回 null。 */
    fun move(x: Float, y: Float, width: Float, height: Float): EchidnaRack.Params? {
        val start = from
        if (band == NONE || start == null) return null
        if (!moving && hypot(x - startX, y - startY) <= slopPx) return null
        moving = true
        val hz = EqAxis.hz(EqAxis.x(start.eqHz[band], width) + x - startX, width)
        val gain = start.eqGains[band] - 2f * EqAxis.TOP_DB * (y - startY) / height
        return EqLimits.set(start, band, hz = hz, gainDb = gain)
    }

    fun lift(atMs: Long): Lift {
        val tapped = band
        val twice = tapped == lastTap && atMs - lastTapAt <= doubleTapMs
        if (cancel()) return Lift.DROP
        lastTap = if (twice) NONE else tapped
        lastTapAt = atMs
        return if (twice) Lift.DOUBLE_TAP else Lift.TAP
    }

    /** 多了一根手指、手势被抢走、音色换了：这一次不算。true = 已经拖动过，要退回去。 */
    fun cancel(): Boolean {
        val undone = moving
        band = NONE
        moving = false
        lastTap = NONE
        from = null
        return undone
    }

    companion object {
        const val NONE = -1
        private const val TIE_PX = 0.5f

        /** 点画在它自己的增益上；超出上下边的贴着边画。 */
        fun pointY(gainDb: Float, height: Float): Float = EqAxis.y(gainDb.coerceIn(-EqAxis.TOP_DB, EqAxis.TOP_DB), height)
    }
}
