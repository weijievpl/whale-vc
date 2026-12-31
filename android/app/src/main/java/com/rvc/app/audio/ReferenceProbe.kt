/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.RoleReferenceStore.Confidence
import com.rvc.app.RoleReferenceStore.Probe
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * T-219：一个音色在哪一段音高上唱得最顺。
 *
 * 拿两组合成的元音、十五个从 80 Hz 往上每格两个半音的音高去问它，看每一格合成得准不准、稳不稳，找出明显好过两边的那一段。
 * 只给它一个音高、量回来多少，是量不出来的：听话的模型给多少就回多少（所以也绝不拿健康检查用的那个固定音高当答案）。
 * 哪一段都一样顺、有两段都行、最顺的一段顶到了头，一律说「拿不准」，不编一个数出来。
 *
 * 全是算术：不碰文件，不发声，不联网。改了任何一个数，[PROBE_REV] 或 [METER_REV] 就要加一，旧结果作废重测。
 */
internal object ReferenceProbe {
    const val PROBE_REV = 1
    const val METER_REV = 1
    const val POINTS = 15
    const val FRAMES = 100

    /** 一组元音里依次是哪几个。 */
    val GROUPS: List<String> = listOf("aiu", "uea")
    const val RATE = 16_000

    /** 取合成结果正中间这么长来量。 */
    const val CENTRE_MS = 250

    /** 第 [j] 格问多少赫兹。 */
    fun hz(j: Int): Float = (80.0 * 2.0.pow(j / 6.0)).toFloat()

    // ---- 问的声音 ----

    /** 声带每秒合几次：男女之间，不偏向谁。 */
    private const val SOURCE_HZ = 160.0

    /** 四个共振峰的频率和带宽，成年男女的中间值。 */
    private val VOWELS: Map<Char, DoubleArray> = mapOf(
        'a' to doubleArrayOf(800.0, 1250.0, 2700.0, 3700.0),
        'i' to doubleArrayOf(300.0, 2500.0, 3150.0, 3800.0),
        'u' to doubleArrayOf(330.0, 900.0, 2500.0, 3600.0),
        'e' to doubleArrayOf(480.0, 2150.0, 2800.0, 3700.0),
    )
    private val WIDTHS = doubleArrayOf(80.0, 100.0, 140.0, 200.0)

    /** 一秒钟、三个元音各占三分之一，中间 40 毫秒滑过去。每次算出来都一样。 */
    fun vowels(group: String): FloatArray {
        val shapes = group.map { VOWELS.getValue(it) }
        val n = RATE
        val part = n / shapes.size
        val glide = RATE * 40 / 1000
        val x = DoubleArray(n)
        // 声门脉冲：开六成、合一成，剩下闭着；取一次差分当作嘴唇辐射。
        var phase = 0.0
        var last = 0.0
        for (i in 0 until n) {
            val pulse = when {
                phase < 0.6 -> 0.5 * (1 - cos(PI * phase / 0.6))
                phase < 0.7 -> cos(PI / 2 * (phase - 0.6) / 0.1)
                else -> 0.0
            }
            x[i] = pulse - last
            last = pulse
            phase += SOURCE_HZ / RATE
            if (phase >= 1.0) phase -= 1.0
        }
        for (f in WIDTHS.indices) {
            var y1 = 0.0
            var y2 = 0.0
            val r = exp(-PI * WIDTHS[f] / RATE)
            for (i in 0 until n) {
                val at = min(i / part, shapes.size - 1)
                val left = (at + 1) * part - i
                val into = if (at + 1 < shapes.size && left <= glide) 1.0 - left.toDouble() / glide else 0.0
                val hz = shapes[at][f] + (shapes[min(at + 1, shapes.size - 1)][f] - shapes[at][f]) * into
                val b1 = 2 * r * cos(2 * PI * hz / RATE)
                val y = (1 - b1 + r * r) * x[i] + b1 * y1 - r * r * y2
                y2 = y1
                y1 = y
                x[i] = y
            }
        }
        val scale = 0.1 / sqrt(x.sumOf { it * it } / n)
        return FloatArray(n) { (x[it] * scale).toFloat() }
    }

    // ---- 量回来的声音 ----

    /** 一格的结果。[score] = 0 且 [valid] = false：没声音、破音、大半不成调，这一格不算数。 */
    data class Point(val asked: Float, val heard: Float, val score: Float, val valid: Boolean, val voiced: Int = 0)

    private const val QUIET_DB = -50.0
    private const val CLIPPED = 0.999f

    /** 量一格。[audio] 是合成出来的整段，[rate] 是它的采样率。 */
    fun point(asked: Float, audio: FloatArray, rate: Int): Point {
        val nothing = Point(asked, 0f, 0f, false)
        val want = rate / 1000 * CENTRE_MS
        if (audio.size < want || audio.any { !it.isFinite() }) return nothing
        val from = (audio.size - want) / 2
        var power = 0.0
        var clipped = 0
        for (i in from until from + want) {
            power += audio[i].toDouble() * audio[i]
            if (abs(audio[i]) >= CLIPPED) clipped++
        }
        val db = 10 * log10(max(power / want, 1e-20))
        val pitches = pitches(to16k(audio, from, want, rate))
        val voiced = pitches.filter { it > 0f }
        val v = if (pitches.isEmpty()) 0f else voiced.size.toFloat() / pitches.size
        if (db < QUIET_DB || clipped > want * 0.005 || v < 0.7f) return nothing.copy(voiced = voiced.size)
        val heard = median(voiced)
        val off = median(voiced.map { abs(cents(it, asked)) })
        val shake = median(voiced.map { abs(cents(it, heard)) })
        val score = 0.45f * v + 0.30f * max(0f, 1 - off / 100f) + 0.25f * max(0f, 1 - shake / 75f)
        return Point(asked, heard, score, true, voiced.size)
    }

    /** 取 [count] 个点降到 16 kHz，滤掉 7.2 kHz 以上。 */
    internal fun to16k(x: FloatArray, from: Int, count: Int, rate: Int): FloatArray {
        val step = rate.toDouble() / RATE
        val cut = 7_200.0 / rate
        val half = (24 * step).toInt()
        return FloatArray((count / step).toInt()) { i ->
            val at = from + i * step
            var sum = 0.0
            var norm = 0.0
            for (k in at.toInt() - half..at.toInt() + half + 1) {
                val d = k - at
                if (abs(d) > half) continue
                val sinc = if (abs(d) < 1e-9) 2 * cut else sin(2 * PI * cut * d) / (PI * d)
                val w = sinc * (0.5 + 0.5 * cos(PI * d / half))
                norm += w
                if (k in x.indices) sum += w * x[k]
            }
            (sum / norm).toFloat()
        }
    }

    private const val HOP = 160
    private const val SPAN = 512
    private const val SHORTEST = 16
    private const val LONGEST = 320
    private const val PERIODIC = 0.15

    /**
     * 每 10 毫秒一个音高，0 = 这一格不成调。YIN（de Cheveigné & Kawahara 2002），50～1000 Hz，两点之间按抛物线插值。
     * 只看声音本身，不知道问的是多少。
     */
    internal fun pitches(x: FloatArray): List<Float> {
        val frames = if (x.size < SPAN + LONGEST + 1) 0 else (x.size - SPAN - LONGEST - 1) / HOP + 1
        val d = DoubleArray(LONGEST + 2)
        return List(frames) { f ->
            val from = f * HOP
            var sum = 0.0
            d[0] = 1.0
            for (lag in 1..LONGEST + 1) {
                var diff = 0.0
                for (i in from until from + SPAN) {
                    val e = (x[i] - x[i + lag]).toDouble()
                    diff += e * e
                }
                sum += diff
                d[lag] = if (sum > 1e-12) diff * lag / sum else 1.0
            }
            var lag = SHORTEST
            while (lag <= LONGEST && d[lag] >= PERIODIC) lag++
            if (lag > LONGEST) return@List 0f
            while (lag < LONGEST && d[lag + 1] < d[lag]) lag++
            val bend = d[lag - 1] - 2 * d[lag] + d[lag + 1]
            val shift = if (bend > 1e-12) (0.5 * (d[lag - 1] - d[lag + 1]) / bend).coerceIn(-0.5, 0.5) else 0.0
            (RATE / (lag + shift)).toFloat()
        }
    }

    // ---- 下结论 ----

    enum class Doubt(val say: String) {
        SILENT("合成不出能用的声音"),
        WEAK("哪一段都合成得不够稳"),
        EDGE("高低都一样顺，看不出哪一段最合适"),
        SPLIT("有不止一段都合适，定不下来"),
        FLIP("音高会翻八度，量不准"),
        NARROW("合适的那一段太窄"),
        SHALLOW("合适的那一段和两边差别不大"),
        APART("两组声音量出来差得太多"),
    }

    /** [hz] = 0：没有能给用户看的数。[doubt] = null：有把握。 */
    data class Verdict(val hz: Float, val confidence: Confidence, val voiced: Int, val spreadSt: Float, val doubt: Doubt?) {
        /** 存档的样子。[digest] = 测的是哪个模型。 */
        fun toProbe(digest: String) = Probe(hz, confidence, digest, PROBE_REV, METER_REV, voiced, spreadSt, doubt?.say)
    }

    private class Stretch(val hz: Float, val doubt: Doubt?)

    /** 这几种连一段都找不出来；其余的只是不够好，那个数还能拿给用户参考。 */
    private val HOPELESS = setOf(Doubt.SILENT, Doubt.WEAK, Doubt.EDGE, Doubt.SPLIT, Doubt.FLIP)

    /** 两组都要；头一组已经没有结论了（[hopeless]），只给它也行。 */
    fun judge(groups: List<List<Point>>): Verdict {
        require(groups.all { it.size == POINTS } && (groups.size == GROUPS.size || groups.size == 1 && hopeless(groups[0]))) { "还没量完" }
        val voiced = groups.sumOf { g -> g.filter { it.valid }.sumOf { it.voiced } }
        val found = groups.map(::stretch)
        found.firstOrNull { it.doubt in HOPELESS }?.let {
            return Verdict(0f, if (it.doubt == Doubt.SILENT) Confidence.NONE else Confidence.REVIEW, voiced, 0f, it.doubt)
        }
        val (a, b) = found.map { it.hz }
        val spread = abs(cents(a, b)) / 100f
        val hz = (sqrt(a * b) * 10).roundToInt() / 10f
        val doubt = found.firstNotNullOfOrNull { it.doubt } ?: Doubt.APART.takeIf { spread > 1f }
        // 差出三个半音以上，取中间就是两头都不对。
        if (spread > 3f) return Verdict(0f, Confidence.REVIEW, voiced, spread, Doubt.APART)
        return Verdict(hz, if (doubt == null) Confidence.HIGH else Confidence.REVIEW, voiced, spread, doubt)
    }

    /** 这一组已经不可能有结论了，另一组不必再量。 */
    fun hopeless(group: List<Point>): Boolean = group.size == POINTS && stretch(group).doubt in HOPELESS

    private fun stretch(points: List<Point>): Stretch {
        val best = points.maxOf { it.score }
        if (points.none { it.valid }) return Stretch(0f, Doubt.SILENT)
        if (points.any { it.valid && flipped(it) }) return Stretch(0f, Doubt.FLIP)
        val bar = max(0.75f, best - 0.08f)
        if (best < bar) return Stretch(0f, Doubt.WEAK)
        val good = points.map { it.score >= bar }
        val first = good.indexOf(true)
        val last = good.lastIndexOf(true)
        if ((first..last).any { !good[it] }) return Stretch(0f, Doubt.SPLIT)
        if (first == 0 || last == POINTS - 1) return Stretch(0f, Doubt.EDGE)
        val hz = sqrt(points[first].heard * points[last].heard)
        fun lower(side: IntRange) = side.any { points[it].valid && points[it].score <= best - 0.12f }
        return Stretch(
            hz,
            when {
                last - first < 2 -> Doubt.NARROW
                !lower(0 until first) || !lower(last + 1 until POINTS) -> Doubt.SHALLOW
                else -> null
            },
        )
    }

    /** 量回来的和问的差出一个或几个八度。 */
    private fun flipped(p: Point): Boolean {
        val octaves = abs(cents(p.heard, p.asked)) / 1200f
        return octaves.roundToInt() >= 1 && abs(octaves - octaves.roundToInt()) < 0.1f
    }

    private fun cents(a: Float, b: Float): Float = (1200 * ln(a.toDouble() / b) / ln(2.0)).toFloat()

    private fun median(v: List<Float>): Float {
        val s = v.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }
}

/** 被测的音色。[speak] 按第 [group] 组元音、固定音高合成一段，返回整段声音。 */
internal interface ProbeVoice {
    val rate: Int
    fun speak(group: Int, hz: Float): FloatArray
}

/** 一个音色量到哪里了。中途让路，下次接着量，不从头来。 */
internal class ReferenceSweep {
    private val groups = List(ReferenceProbe.GROUPS.size) { ArrayList<ReferenceProbe.Point>() }
    val done: Int get() = groups.sumOf { it.size }

    sealed interface End {
        data class Told(val verdict: ReferenceProbe.Verdict) : End

        /** 时间到了，还没量完。 */
        data object Late : End

        /** 有别的事要忙，让开了。 */
        data object Yielded : End
    }

    /**
     * 一格一格地量；每格之前先看还要不要（[wanted]）、时间够不够（[late]）。
     * 打开模型就把时间用光的手机，每次也至少量 [LEAST] 格，点几下「接着测」总能量完。
     */
    fun go(voice: ProbeVoice, wanted: () -> Boolean, late: () -> Boolean): End {
        val from = done
        for ((g, points) in groups.withIndex()) {
            while (points.size < ReferenceProbe.POINTS) {
                if (!wanted()) return End.Yielded
                if (done - from >= LEAST && late()) return End.Late
                val hz = ReferenceProbe.hz(points.size)
                points += ReferenceProbe.point(hz, voice.speak(g, hz), voice.rate)
            }
            // 头一组就没有结论，两组合起来也不会有，不再费电。
            if (g == 0 && ReferenceProbe.hopeless(points)) return End.Told(ReferenceProbe.judge(listOf(points)))
        }
        return End.Told(ReferenceProbe.judge(groups))
    }

    private companion object {
        const val LEAST = 5
    }
}
