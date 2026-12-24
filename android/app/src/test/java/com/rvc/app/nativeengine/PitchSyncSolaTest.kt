/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.nativeengine.UvbSignals.toFloats
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-134 ④：基频同步的 SOLA（只在 ±0.55 个基音周期里找位移）和标准 SOLA（±8.5 ms 全找）比谁接得好。
 *
 * 两边走的是出货的同一份 C++ 内核，差别只有搜索范围。合成信号模仿没有相位锁定的模型：每块从随机相位起算，
 * 音高与共振峰连续，噪声每块重掷。它不是真模型，只用来比拼接算法本身。
 *
 * 结论是不采用。音高完全准确时，本块挪得少一些，接缝处的瞬时音高因此少偏几音分、相位差也小一些，但尖峰和谐波凹陷分不出高下；
 * 音高错一个八度，谐波就被抵消掉一大半，得退回全搜兜底。33 ms 里的几音分换不来这份复杂和风险。
 * 这里锁住得出结论的那几个数字，哪天它们变了，就该重新判断。
 */
class PitchSyncSolaTest {
    private enum class Method(val label: String) {
        OLD("修正前"),
        STANDARD("标准"),
        PERIOD("基频同步"),
        OCTAVE_UP("基频同步，音高错高八度"),
        RESCUED("同上，相关度低于 0.8 时退回全搜"),
    }

    private enum class Sweep(val semitones: (Double) -> Double) {
        STEADY({ 0.0 }),
        GLIDE({ triangle(12 * it) }),
        FAST_GLIDE({ triangle(36 * it) }),
        VIBRATO_50({ 0.5 * sin(2 * PI * 5.5 * it) }),
        VIBRATO_100({ sin(2 * PI * 5.5 * it) }),
        VIBRATO_200({ 2 * sin(2 * PI * 6 * it) }),

        /** 每 10 ms 随机偏一点，最多 ±0.6 半音。 */
        JITTER({ 0.0 }),
    }

    /** 一种接法在所有接缝上的成绩。 */
    private class Score {
        val likeness = ArrayList<Double>()
        val spikes = ArrayList<Double>()
        val dips = ArrayList<Double>()
        val bends = ArrayList<Double>()
        val turns = ArrayList<Double>()
        val moves = ArrayList<Double>()
        val micros = ArrayList<Double>()
    }

    @Test fun movingABlockBackwardsNoLongerClicks() {
        val before = quiet.getValue(Method.OLD)
        val after = quiet.getValue(Method.STANDARD)
        assertTrue("修正前接缝上有尖峰：${before.spikes.max()}", before.spikes.max() > 3)
        assertTrue("修正后没有：${after.spikes.max()}", after.spikes.max() < 1.5)
        for (scores in listOf(quiet, breathy)) {
            assertTrue("两段也对得更齐", at(scores.getValue(Method.STANDARD).likeness, 0.05) > at(scores.getValue(Method.OLD).likeness, 0.05) + 0.01)
        }
    }

    @Test fun knowingThePitchExactlyBringsNoGainWorthHaving() {
        for (scores in listOf(quiet, breathy)) {
            val standard = scores.getValue(Method.STANDARD)
            val period = scores.getValue(Method.PERIOD)
            assertTrue("瞬时音高少偏不到 10 音分", at(standard.bends, 0.95) - at(period.bends, 0.95) < 10)
            assertTrue("谐波凹陷一样", abs(at(standard.dips, 0.05) - at(period.dips, 0.05)) < 0.5)
            assertTrue("尖峰一样", abs(at(standard.spikes, 0.95) - at(period.spikes, 0.95)) < 0.1)
            assertTrue("两段反而没有全搜对得齐", at(period.likeness, 0.05) < at(standard.likeness, 0.05))
        }
    }

    @Test fun anOctaveErrorWouldCancelTheHarmonics() {
        for (scores in listOf(quiet, breathy)) {
            val wrong = scores.getValue(Method.OCTAVE_UP)
            assertTrue("谐波凹陷 ${at(wrong.dips, 0.05)} dB", at(wrong.dips, 0.05) < -8)
            assertTrue("瞬时音高偏 ${at(wrong.bends, 0.95)} 音分", at(wrong.bends, 0.95) > 150)
            val rescued = scores.getValue(Method.RESCUED)
            assertTrue("退回全搜能救回来，但那就是标准 SOLA 了", at(rescued.dips, 0.05) > -4.5 && at(rescued.bends, 0.95) < 60)
        }
    }

    private companion object {
        const val RATE = 48_000
        const val BLOCK = 14_400
        const val BLOCKS = 6
        const val FADE = 1_584
        const val HALF = 408
        const val AHEAD = NativeRvcEngine.XF
        val gainIn = NativeSola.equalGainIn(FADE)
        val powerIn = NativeSola.equalPowerIn(FADE)
        val powerOut = NativeSola.equalPowerOut(FADE)

        val quiet by lazy { compare(withBreath = false) }
        val breathy by lazy { compare(withBreath = true) }

        /** 升 12 半音再降回来，每 24 一个来回。 */
        fun triangle(x: Double) = (x % 24).let { if (it > 12) 24 - it else it }

        fun at(values: List<Double>, share: Double) = values.sorted()[((values.size - 1) * share).toInt()]

        fun compare(withBreath: Boolean): Map<Method, Score> {
            HostNativeBuild.load()
            val scores = Method.entries.associateWith { Score() }
            var case = 0
            for (sweep in Sweep.entries) {
                for (base in listOf(75.0, 100.0, 130.0, 220.0, 440.0)) {
                    case++
                    val f0 = pitch(sweep, base, (BLOCKS + 1) * BLOCK + AHEAD, case)
                    val phase = DoubleArray(f0.size)
                    for (i in 1 until f0.size) phase[i] = phase[i - 1] + 2 * PI * f0[i - 1] / RATE
                    val blocks = speak(f0, phase, withBreath, case)
                    for ((method, score) in scores) measure(join(method, blocks, f0, score), f0, phase, score)
                }
            }
            val what = if (withBreath) "带气声、共振峰移动" else "纯谐波"
            for ((method, s) in scores) {
                val line = String.format(
                    Locale.US,
                    "相关度 p5 %.3f · 尖峰 p95 %.2f 最大 %.2f · 谐波凹陷 p5 %.2f dB · 瞬时音高偏离 中位 %.1f p95 %.1f 音分 · 相位差 中位 %.1f p95 %.1f° · 位移 %.2f ms",
                    at(s.likeness, 0.05), at(s.spikes, 0.95), s.spikes.max(), at(s.dips, 0.05), at(s.bends, 0.5), at(s.bends, 0.95),
                    at(s.turns, 0.5), at(s.turns, 0.95), s.moves.average(),
                )
                val cost = if (method == Method.OLD) "" else String.format(Locale.US, " · 每块中位 %.0f µs", at(s.micros, 0.5))
                HostNativeBuild.note("[T-134 SOLA] $what ${s.spikes.size} 个接缝，${method.label}：$line$cost")
            }
            return scores
        }

        fun pitch(sweep: Sweep, base: Double, n: Int, case: Int): DoubleArray {
            val wobble = UvbSignals.noise(n / 480 + 2, case.toLong())
            return DoubleArray(n) { i ->
                val semitones = if (sweep == Sweep.JITTER) {
                    val k = i / 480
                    0.6 * (wobble[k] + (wobble[k + 1] - wobble[k]) * (i % 480) / 480)
                } else {
                    sweep.semitones(i.toDouble() / RATE)
                }
                base * 2.0.pow(semitones / 12)
            }
        }

        /** 每块多给 50 ms 前视；音量按第一块定，整句不变。 */
        fun speak(f0: DoubleArray, phase: DoubleArray, withBreath: Boolean, case: Int): List<FloatArray> {
            val starts = UvbSignals.noise(BLOCKS, 1_000L + case)
            var scale = 0.0
            return List(BLOCKS) { b ->
                val y = harmonics(f0, phase, b * BLOCK, BLOCK + AHEAD, 2 * PI * starts[b], withBreath)
                if (b == 0) scale = 0.1 / sqrt(y.sumOf { it * it } / y.size)
                for (i in y.indices) y[i] *= scale
                if (withBreath) {
                    val breath = UvbSignals.noise(y.size + 1, case * 100L + b)
                    for (i in y.indices) y[i] += 0.0317 * (breath[i + 1] - 0.6 * breath[i])
                }
                y.toFloats()
            }
        }

        /** 四个共振峰、最多 60 个谐波。幅度每 1 ms 算一次，中间线性过渡。 */
        fun harmonics(f0: DoubleArray, phase: DoubleArray, start: Int, n: Int, turn: Double, moving: Boolean): DoubleArray {
            val grid = IntArray(n / 48 + 2) { min(start + it * 48, f0.size - 1) }
            val top = min(60, (8_000 / grid.minOf { f0[it] }).toInt())
            val levels = Array(grid.size) { g ->
                val t = (start + g * 48).toDouble() / RATE
                val first = 500 + if (moving) 250 * sin(2 * PI * 2.3 * t) else 0.0
                val second = 1_500 + if (moving) 600 * sin(2 * PI * 1.7 * t + 1) else 0.0
                DoubleArray(top + 1) { h ->
                    val f = h * f0[grid[g]]
                    fun peak(center: Double, width: Double, level: Double) = level / hypot(1.0, (f - center) / width)
                    val shape = peak(first, 90.0, 1.0) + peak(second, 120.0, 0.6) + peak(2_600.0, 170.0, 0.35) + peak(3_600.0, 220.0, 0.2)
                    if (h == 0) 0.0 else shape / sqrt(h.toDouble()) * ((8_000 - f) / 500).coerceIn(0.0, 1.0)
                }
            }
            val cosOf = DoubleArray(top + 1) { cos(it * it * 0.37) }
            val sinOf = DoubleArray(top + 1) { sin(it * it * 0.37) }
            return DoubleArray(n) { i ->
                val a = levels[i / 48]
                val b = levels[i / 48 + 1]
                val mix = (i % 48) / 48.0
                val angle = turn + phase[start + i] - phase[start]
                val c1 = cos(angle)
                val s1 = sin(angle)
                var c = 1.0
                var s = 0.0
                var sum = 0.0
                for (h in 1..top) {
                    val next = c * c1 - s * s1
                    s = s * c1 + c * s1
                    c = next
                    sum += (a[h] + (b[h] - a[h]) * mix) * (c * cosOf[h] - s * sinOf[h])
                }
                sum
            }
        }

        fun join(method: Method, blocks: List<FloatArray>, f0: DoubleArray, score: Score): FloatArray {
            val out = FloatArray(BLOCKS * BLOCK)
            blocks[0].copyInto(out, 0, 0, BLOCK)
            val made = FloatArray(BLOCK)
            var shift = 0
            for (b in 1 until BLOCKS) {
                val prior = blocks[b - 1]
                val y = blocks[b]
                val start = BLOCK + shift
                val period = RATE / f0[b * BLOCK + FADE / 2]
                fun search(half: Int) = WhaleHotPath.nativeSolaSplice(prior, start, y, made, gainIn, powerIn, powerOut, BLOCK, half, true)
                fun within(cycle: Double) = min(HALF, ceil(cycle * 0.55).toInt())
                var alike: Double? = null
                val from = System.nanoTime()
                shift = when (method) {
                    Method.OLD -> spliceTheOldWay(prior, start, y, made).let { (move, best) -> alike = best; move }
                    Method.STANDARD -> search(HALF)
                    Method.PERIOD -> search(within(period))
                    Method.OCTAVE_UP -> search(within(period / 2))
                    Method.RESCUED -> search(within(period / 2)).let { if (likeness(prior, start, y, it) < 0.8) search(HALF) else it }
                }
                score.micros += (System.nanoTime() - from) / 1e3
                check(shift in -HALF..HALF) { "C++ 拒绝了合法输入" }
                score.moves += abs(shift) / 48.0
                score.likeness += alike ?: likeness(prior, start, y, shift)
                made.copyInto(out, b * BLOCK)
            }
            return out
        }

        /** 真正叠在一起的那 33 ms 有多像。 */
        fun likeness(prior: FloatArray, start: Int, y: FloatArray, shift: Int): Double {
            val a = start + max(-shift, 0)
            val b = max(shift, 0)
            return NativeSola.correlation(prior.copyOfRange(a, a + FADE), y.copyOfRange(b, b + FADE), FADE)
        }

        /**
         * 修正前的取法：往回挪时，接缝前的样本取自上一块前视的末尾，比该取的位置晚约 50 ms。
         * 返回位移，以及它自己叠在一起的那两段有多像（和修正后叠的不是同一段，不能用 [likeness] 量）。
         */
        fun spliceTheOldWay(prior: FloatArray, start: Int, y: FloatArray, out: FloatArray): Pair<Int, Double> {
            fun now(k: Int) = if (k >= 0) y[k] else prior[BLOCK + AHEAD + k]
            var best = -2.0
            var shift = 0
            val before = DoubleArray(FADE) { prior[start + it].toDouble() }
            val window = DoubleArray(FADE + 2 * HALF) { now(it - HALF).toDouble() }
            val energy = before.sumOf { it * it }
            for (d in 0..2 * HALF) {
                var dot = 0.0
                var power = 0.0
                for (i in 0 until FADE) {
                    dot += before[i] * window[d + i]
                    power += window[d + i] * window[d + i]
                }
                val correlation = dot / sqrt(energy * power)
                if (correlation > best) {
                    best = correlation
                    shift = d - HALF
                }
            }
            val equalGain = NativeSola.adaptiveAlpha(best)
            for (i in 0 until BLOCK) {
                out[i] = now(i + shift)
                if (i >= FADE) continue
                val rise = equalGain * gainIn[i] + (1 - equalGain) * powerIn[i]
                val fall = equalGain * (1 - gainIn[i]) + (1 - equalGain) * powerOut[i]
                out[i] = prior[start + i] * fall + out[i] * rise
            }
            return shift to best
        }

        /**
         * 尖峰 = 接缝附近三阶差分的最大值 ÷ 两侧正常声音的 99.9 分位；凹陷 = 前三个谐波在接缝里的最低点比两侧低多少；
         * 瞬时音高偏离与相位差都对着真实的音高轨迹算。
         */
        fun measure(out: FloatArray, f0: DoubleArray, phase: DoubleArray, score: Score) {
            fun bend(i: Int) = abs(out[i + 3].toDouble() - 3 * out[i + 2].toDouble() + 3 * out[i + 1].toDouble() - out[i].toDouble())
            for (b in 1 until BLOCKS) {
                val j = b * BLOCK
                val usual = DoubleArray(11_000) { bend(if (it < 5_500) j - 6_000 + it else j + FADE + 900 + it - 5_500) }.apply { sort() }
                score.spikes += (j - 50 until j + FADE + HALF + 50).maxOf { bend(it) } / usual[(usual.size - 1) * 999 / 1_000]

                val half = (3 * RATE / f0[j]).toInt() / 2
                val weights = DoubleArray(2 * half + 1) { 0.5 + 0.5 * cos(PI * (it - half) / (half + 1)) }
                val sum = weights.sum()
                val spots = (j - 2_400..j + FADE + 2_400 step 48).toList()
                for (h in 1..3) {
                    val real = DoubleArray(spots.size)
                    val imag = DoubleArray(spots.size)
                    val first = spots.first() - half
                    val turned = DoubleArray(spots.last() + half + 1 - first) { out[first + it] * cos(h * phase[first + it]) }
                    val quarter = DoubleArray(turned.size) { -out[first + it] * sin(h * phase[first + it]) }
                    for ((k, spot) in spots.withIndex()) {
                        for (i in weights.indices) {
                            real[k] += weights[i] * turned[spot - half - first + i]
                            imag[k] += weights[i] * quarter[spot - half - first + i]
                        }
                    }
                    val level = DoubleArray(spots.size) { hypot(real[it], imag[it]) / sum }
                    val left = spots.indices.filter { spots[it] <= j - 600 }.map { level[it] }.average()
                    val right = spots.indices.filter { spots[it] >= j + FADE + 600 }.map { level[it] }.average()
                    if (min(left, right) < 1e-4) continue
                    val lowest = spots.indices.filter { spots[it] in j..j + FADE + HALF }.minOf { level[it] }
                    score.dips += 20 * log10(max(lowest, 1e-9) / (0.5 * (left + right)))
                    if (h > 1) continue
                    fun turn(from: Int, to: Int) =
                        atan2(imag[to] * real[from] - real[to] * imag[from], real[to] * real[from] + imag[to] * imag[from])
                    score.bends += (1 until spots.size).filter { spots[it - 1] >= j - 300 && spots[it] <= j + FADE + 700 }.maxOf { k ->
                        val hertz = turn(k - 1, k) / (2 * PI) * 1_000
                        abs(1_200 * log2(max(1 + hertz / f0[spots[k]], 0.1)))
                    }
                    val before = spots.indexOfLast { it <= j - 1_200 }
                    val after = spots.indexOfFirst { it >= j + FADE + 1_400 }
                    score.turns += abs(Math.toDegrees(turn(before, after)))
                }
            }
        }
    }
}
