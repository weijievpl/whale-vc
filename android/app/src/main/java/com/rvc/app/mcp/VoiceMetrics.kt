/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.audio.ReferenceProbe
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 一段声音的客观数字（纯 JVM）：全是算术，同一段声音每次算出来都一样。
 * 只说得出响不响、哪一段多、音高在哪，说不出像不像、好不好听。
 */
internal object VoiceMetrics {
    /** 按原词写进回答：闷不闷、人声主体、清不清楚、齿音和空气感。 */
    val BANDS: List<Pair<String, IntRange>> = listOf("low" to 100..350, "body" to 350..2_000, "presence" to 2_000..5_000, "air" to 5_000..10_000)

    /** 没有声音时写这个数，不写负无穷。 */
    const val FLOOR_DB = -120.0
    private const val SIZE = 4_096
    private const val QUIET_DB = -50.0

    /** 16 位里顶到头的那两格。 */
    private const val FULL = 32_766.5f / 32_768f

    fun of(pcm: FloatArray, rate: Int): Map<String, Any?> {
        var power = 0.0
        var peak = 0f
        var full = 0
        for (x in pcm) {
            power += x.toDouble() * x
            peak = max(peak, abs(x))
            if (abs(x) >= FULL) full++
        }
        val rms = db(power / max(1, pcm.size))
        val top = db(peak.toDouble() * peak)
        return linkedMapOf(
            "rmsDbfs" to round(rms), "peakDbfs" to round(top), "crestFactorDb" to (if (power > 0) round(top - rms) else null), "clippingSamples" to full,
            "bandsDb" to bands(pcm, rate),
        ) + pitch(pcm, rate)
    }

    /** 几段各量各的，再求平均：每段一样重，和先后次序无关。没量出来的那几段不算进去，都没有就是 null。 */
    fun mean(all: List<Map<String, Any?>>): Map<String, Any?> = all.flatMap { it.keys }.distinct().associateWithTo(LinkedHashMap()) { name ->
        val said = all.mapNotNull { it[name] }
        val tables = said.filterIsInstance<Map<*, *>>()
        // 先排好再加：加的次序不一样，末位会差一点。
        val numbers = said.filterIsInstance<Number>().map { it.toDouble() }.sorted()
        when {
            tables.isNotEmpty() -> mean(tables.map { table -> table.entries.associate { it.key.toString() to it.value } })
            numbers.isNotEmpty() -> round(numbers.sum() / numbers.size)
            else -> null
        }
    }

    /** 每一段占 100–10000 Hz 总能量的多少（dB，0 是全部）。采样率太低、够不着的那几段是 null。 */
    fun bands(pcm: FloatArray, rate: Int): Map<String, Double?> {
        val sums = DoubleArray(BANDS.size)
        val window = DoubleArray(SIZE) { 0.5 - 0.5 * cos(2 * PI * it / SIZE) }
        val re = DoubleArray(SIZE)
        val im = DoubleArray(SIZE)
        var from = 0
        while (from == 0 || from + SIZE <= pcm.size) {
            for (i in 0 until SIZE) {
                re[i] = if (from + i < pcm.size) pcm[from + i] * window[i] else 0.0
                im[i] = 0.0
            }
            fft(re, im)
            for (k in 1 until SIZE / 2) {
                val hz = k * rate.toDouble() / SIZE
                val band = BANDS.indexOfFirst { (_, range) -> hz >= range.first && hz < range.last }
                if (band >= 0) sums[band] += re[k] * re[k] + im[k] * im[k]
            }
            from += SIZE / 2
        }
        val all = sums.sum()
        return BANDS.withIndex().associateTo(LinkedHashMap<String, Double?>()) { (i, band) ->
            band.first to if (band.second.first >= rate / 2) null else round(if (all > 0) max(FLOOR_DB, db(sums[i] / all)) else FLOOR_DB)
        }
    }

    /** 音高走势的统计：每 10 毫秒量一次。一格都不成调时，音高那几项是 null。 */
    fun pitch(pcm: FloatArray, rate: Int): Map<String, Any?> {
        val low = to16k(pcm, rate)
        val track = ReferenceProbe.pitches(low)
        val hop = ReferenceProbe.RATE / 100
        val loud = track.filterIndexed { i, hz -> hz > 0f && level(low, i * hop) >= QUIET_DB }.sorted()
        fun at(share: Double): Float = loud[((loud.size - 1) * share + 0.5).toInt()]
        val none = loud.isEmpty()
        return linkedMapOf(
            "voicedRatio" to (if (track.isEmpty()) 0.0 else Math.round(loud.size * 1000.0 / track.size) / 1000.0),
            "f0MedianHz" to (if (none) null else tenth(at(0.5))), "f0P10Hz" to (if (none) null else tenth(at(0.1))), "f0P90Hz" to (if (none) null else tenth(at(0.9))),
            "f0IqrSemitones" to (if (none) null else round(12.0 * log2(at(0.75).toDouble() / at(0.25)))),
        )
    }

    private fun level(x: FloatArray, from: Int): Double {
        val to = minOf(x.size, from + 512)
        var sum = 0.0
        for (i in from until to) sum += x[i].toDouble() * x[i]
        return db(sum / max(1, to - from))
    }

    /** 换成 16 kHz，够不着的高频先滤掉。系数按相位算好一张表，一分钟的声音也不慢。 */
    internal fun to16k(x: FloatArray, rate: Int): FloatArray {
        if (rate == ReferenceProbe.RATE) return x
        val common = gcd(rate, ReferenceProbe.RATE)
        val up = ReferenceProbe.RATE / common
        val down = rate / common
        val cut = minOf(7_200.0, rate * 0.45) / rate
        val half = (24 * max(1.0, rate.toDouble() / ReferenceProbe.RATE)).toInt()
        val table = Array(up) { phase ->
            val raw = DoubleArray(2 * half + 2) { i ->
                val d = i - half - phase.toDouble() / up
                if (abs(d) > half) 0.0 else (if (abs(d) < 1e-9) 2 * cut else sin(2 * PI * cut * d) / (PI * d)) * (0.5 + 0.5 * cos(PI * d / half))
            }
            val sum = raw.sum()
            DoubleArray(raw.size) { raw[it] / sum }
        }
        return FloatArray((x.size.toLong() * up / down).toInt()) { i ->
            val at = i.toLong() * down
            val from = (at / up).toInt() - half
            val taps = table[(at % up).toInt()]
            var sum = 0.0
            for (k in maxOf(0, -from) until minOf(taps.size, x.size - from)) sum += taps[k] * x[from + k]
            sum.toFloat()
        }
    }

    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

    /** 原地做，长度是 2 的幂。 */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                re[i] = re[j].also { re[j] = re[i] }
                im[i] = im[j].also { im[j] = im[i] }
            }
        }
        var size = 2
        while (size <= n) {
            val half = size / 2
            for (k in 0 until half) {
                val wr = cos(2 * PI * k / size)
                val wi = -sin(2 * PI * k / size)
                var a = k
                while (a < n) {
                    val b = a + half
                    val tr = re[b] * wr - im[b] * wi
                    val ti = re[b] * wi + im[b] * wr
                    re[b] = re[a] - tr
                    im[b] = im[a] - ti
                    re[a] += tr
                    im[a] += ti
                    a += size
                }
            }
            size *= 2
        }
    }

    private fun db(power: Double): Double = if (power <= 1e-12) FLOOR_DB else 10 * log10(power)
    private fun round(v: Double): Double = Math.round(v * 100) / 100.0
    private fun tenth(v: Float): Double = Math.round(v * 10.0) / 10.0
}
