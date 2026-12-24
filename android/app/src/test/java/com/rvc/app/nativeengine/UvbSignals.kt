/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * T-134 ①：一句带标签的合成语音，以及「像声码器的」模型输出。
 *
 * 模型输出是照着 RVC 的毛病造的：清音的包络被 43 ms 的分析窗抹开，噪声里混着每 10 ms 重复一次的成分（金属感），
 * 浊音换了音高。它不是真模型，只用来量算法本身做得对不对。
 */
internal object UvbSignals {
    const val RATE = 48_000

    enum class Kind { SILENCE, VOWEL, FRICATIVE, BURST, BREATH, VOICED_FRICATIVE }

    /** [voice] 麦克风声，[model] 模型输出，[kinds] 逐样本标签，[burstAt] 爆破音的起点。 */
    class Sentence(val voice: FloatArray, val model: FloatArray, val kinds: Array<Kind>, val burstAt: Int)

    private class Part(val kind: Kind, val ms: Int, val low: Double = 0.0, val high: Double = 0.0, val level: Double = 0.0)

    /** 浊音的 low / high 是前两个共振峰，清音的是频带。总长 1.8 秒，正好 6 块 300 ms。 */
    private val parts = listOf(
        Part(Kind.SILENCE, 100),
        Part(Kind.FRICATIVE, 110, 4_500.0, 11_000.0, 0.055),
        Part(Kind.VOWEL, 200, 730.0, 1_090.0),
        Part(Kind.SILENCE, 60),
        Part(Kind.BURST, 48, 2_500.0, 9_000.0, 0.25),
        Part(Kind.VOWEL, 180, 300.0, 870.0),
        Part(Kind.SILENCE, 50),
        Part(Kind.BREATH, 320, 700.0, 12_000.0, 0.0045),
        Part(Kind.SILENCE, 60),
        Part(Kind.FRICATIVE, 90, 2_500.0, 8_000.0, 0.05),
        Part(Kind.VOWEL, 200, 530.0, 1_840.0),
        Part(Kind.VOICED_FRICATIVE, 90, 4_500.0, 10_000.0, 0.03),
        Part(Kind.VOWEL, 150, 570.0, 840.0),
        Part(Kind.SILENCE, 142),
    )

    fun noise(n: Int, seed: Long): DoubleArray {
        var x = seed
        return DoubleArray(n) {
            x = x * 6364136223846793005L + 1442695040888963407L
            ((x ushr 40).toInt() and 0xFFFFFF) / 8388608.0 - 1.0
        }
    }

    /** Hann 窗带通，两端按零补：和内核的 Kaiser 分频是两份互不相干的实现。 */
    fun bandPass(x: DoubleArray, low: Double, high: Double, half: Int = 255): DoubleArray {
        fun sinc(f: Double, k: Int) = if (k == 0) 2 * f / RATE else sin(2 * PI * f * k / RATE) / (PI * k)
        return filter(x, DoubleArray(2 * half + 1) { i ->
            val k = i - half
            (sinc(high, k) - sinc(low, k)) * (0.5 + 0.5 * cos(PI * k / (half + 1)))
        })
    }

    private fun filter(x: DoubleArray, taps: DoubleArray): DoubleArray {
        val half = taps.size / 2
        return DoubleArray(x.size) { i ->
            var sum = 0.0
            for (j in max(0, i - half)..minOf(x.size - 1, i + half)) sum += x[j] * taps[i - j + half]
            sum
        }
    }

    fun sentence(seed: Long, f0: Double, shift: Double): Sentence {
        val n = parts.sumOf { it.ms } * 48
        val voice = noise(n, seed).also { for (i in it.indices) it[i] *= 2e-4 }
        val model = noise(n, seed + 1).also { for (i in it.indices) it[i] *= 2e-4 }
        val kinds = Array(n) { Kind.SILENCE }
        var burstAt = 0
        var at = 0
        for ((index, part) in parts.withIndex()) {
            val m = part.ms * 48
            kinds.fill(part.kind, at, at + m)
            when (part.kind) {
                Kind.SILENCE -> Unit
                Kind.VOWEL -> {
                    val shape = ramps(m, 576, 960)
                    val mine = vowel(m, part.low, part.high, f0, at)
                    val theirs = vowel(m, part.low, part.high, f0 * shift, at)
                    for (i in 0 until m) {
                        voice[at + i] += mine[i] * shape[i]
                        model[at + i] += theirs[i] * shape[i]
                    }
                }
                else -> {
                    if (part.kind == Kind.BURST) burstAt = at
                    val shape = when (part.kind) {
                        Kind.BURST -> DoubleArray(m) { (if (it < 72) exp(-it / 36.0) else 0.0) + 0.35 * exp(-it / 1_080.0) }
                        Kind.BREATH -> ramps(m, 2_880, 4_800)
                        else -> ramps(m, 384, 384)
                    }
                    val real = unit(bandPass(noise(m + 1_024, seed * 31 + index), part.low, part.high), 512, m)
                    for (i in 0 until m) voice[at + i] += real[i] * shape[i] * part.level
                    val made = smeared(m, shape, part, seed, index)
                    for (i in made.indices) if (at - SMEAR + i in 0 until n) model[at - SMEAR + i] += made[i]
                    if (part.kind == Kind.VOICED_FRICATIVE) {
                        val mine = vowel(m, 300.0, 1_500.0, f0, at)
                        val theirs = vowel(m, 300.0, 1_500.0, f0 * shift, at)
                        for (i in 0 until m) {
                            voice[at + i] += mine[i] * 0.35
                            model[at + i] += theirs[i] * 0.35
                        }
                    }
                }
            }
            at += m
        }
        return Sentence(voice.toFloats(), model.toFloats(), kinds, burstAt)
    }

    private const val SMEAR = 1_100
    private val smearing = DoubleArray(2 * 1_031 + 1) { 0.5 + 0.5 * cos(PI * (it - 1_031) / 1_032) }
        .also { w -> val sum = w.sum(); for (i in w.indices) w[i] /= sum }

    /** 模型造出来的清音：另一份噪声，包络抹开 43 ms，带每 10 ms 重复的金属成分。两头各多 [SMEAR] 个样本。 */
    private fun smeared(m: Int, shape: DoubleArray, part: Part, seed: Long, index: Int): DoubleArray {
        val length = m + 2 * SMEAR
        val power = DoubleArray(length)
        for (i in 0 until m) power[SMEAR + i] = (shape[i] * part.level) * (shape[i] * part.level)
        val spread = filter(power, smearing)
        val ring = noise(480, seed * 77 + index)
        val raw = noise(length + 1_024, seed * 53 + index)
        for (i in raw.indices) raw[i] = 0.85 * raw[i] + 0.53 * ring[i % 480]
        val made = unit(bandPass(raw, part.low, part.high), 512, length)
        return DoubleArray(length) { made[it] * sqrt(max(spread[it], 0.0)) }
    }

    fun ramps(n: Int, rise: Int, fall: Int): DoubleArray = DoubleArray(n) { i ->
        fun part(x: Double, length: Int) = if (x >= length) 1.0 else sin(0.5 * PI * x / length).let { it * it }
        part(i + 0.5, rise) * part(n - i - 0.5, fall)
    }

    /** 相位按整句的时间算（[from] = 这一段的起点）：换元音时声带不会从头开始振。 */
    private fun vowel(n: Int, f1: Double, f2: Double, f0: Double, from: Int): DoubleArray {
        val y = DoubleArray(n)
        var h = 1
        while (h * f0 < 9_000) {
            val f = h * f0
            val level = (1 / hypot(1.0, (f - f1) / 90) + 0.55 / hypot(1.0, (f - f2) / 130) +
                0.3 / hypot(1.0, (f - 2_700) / 180) + 0.18 / hypot(1.0, (f - 3_700) / 250)) / sqrt(h.toDouble())
            for (i in 0 until n) y[i] += level * cos(2 * PI * f * (from + i) / RATE + h * h * 0.37)
            h++
        }
        val rms = sqrt(y.sumOf { it * it } / n)
        for (i in y.indices) y[i] *= 0.1 / rms
        return y
    }

    /** 截出 [from] 起的 [n] 个样本并把均方根调成 1。 */
    private fun unit(x: DoubleArray, from: Int, n: Int): DoubleArray {
        val cut = x.copyOfRange(from, from + n)
        val rms = sqrt(cut.sumOf { it * it } / n)
        for (i in cut.indices) cut[i] /= rms
        return cut
    }

    class Blended(val out: FloatArray, val consonants: Int, val breaths: Int, val limited: Int)

    /** 直接把整条信号一块一块喂给内核：前视取自下一段模型输出，麦克风声前后各多 50 ms。引擎接线的结果要和它一致。 */
    fun blend(voice: FloatArray, model: FloatArray, block: Int = 14_400, open: (Int) -> Boolean = { true }): Blended {
        val margin = UvbBlend.MARGIN
        val padded = FloatArray(margin + voice.size + margin + block).also { voice.copyInto(it, margin) }
        val ahead = model.copyOf(model.size + block)
        val memory = FloatArray(UvbKernel.nativeMemoryFloats(block))
        val out = FloatArray(model.size / block * block)
        var consonants = 0
        var breaths = 0
        var limited = 0
        for (b in 0 until model.size / block) {
            val samples = model.copyOfRange(b * block, (b + 1) * block)
            val result = UvbKernel.nativeBlend(
                samples, ahead, (b + 1) * block, padded.copyOfRange(b * block, (b + 1) * block + 2 * margin), memory, b == 0, open(b),
            )
            check(result >= 0) { "第 $b 块被拒" }
            consonants += result and 0xFF
            breaths += (result shr 8) and 0xFF
            limited += result shr 16
            samples.copyInto(out, b * block)
        }
        return Blended(out, consonants, breaths, limited)
    }

    fun DoubleArray.toFloats() = FloatArray(size) { this[it].toFloat() }
    fun FloatArray.toDoubles() = DoubleArray(size) { this[it].toDouble() }

    /** 内核换掉的那一段频带，用测试自己的滤波器取出来。 */
    fun high(x: FloatArray): DoubleArray = bandPass(x.toDoubles(), 4_000.0, 16_000.0)

    inline fun decibels(x: DoubleArray, keep: (Int) -> Boolean = { true }): Double {
        var sum = 0.0
        var count = 0
        for (i in x.indices) if (keep(i)) { sum += x[i] * x[i]; count++ }
        return 10 * log10(sum / count + 1e-14)
    }

    /** 高频包络（1 ms 均方根）从峰值的 10% 升到 90% 用了几毫秒。 */
    fun riseMs(high: DoubleArray, at: Int): Double {
        val cut = high.copyOfRange(at - 960, at + 1_920)
        val level = DoubleArray(cut.size / 12) { q ->
            var sum = 0.0
            for (j in 12 * q - 24 until 12 * q + 24) if (j in cut.indices) sum += cut[j] * cut[j]
            sqrt(sum / 48)
        }
        val top = level.max()
        val end = level.indexOfFirst { it >= 0.9 * top }
        var begin = end
        while (begin > 0 && level[begin] > 0.1 * top) begin--
        return (end - begin) / 4.0
    }

    /** 与 10 ms 前的自己有多像：真噪声接近 0，带帧率痕迹的合成噪声明显大于 0。 */
    inline fun ringing(high: DoubleArray, keep: (Int) -> Boolean): Double {
        var product = 0.0
        var now = 0.0
        var before = 0.0
        for (i in 480 until high.size) {
            if (!keep(i) || !keep(i - 480)) continue
            product += high[i] * high[i - 480]
            now += high[i] * high[i]
            before += high[i - 480] * high[i - 480]
        }
        return abs(product) / sqrt(now * before)
    }
}
