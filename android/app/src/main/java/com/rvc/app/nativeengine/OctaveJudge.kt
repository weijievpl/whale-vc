/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 【T-140 #6】八度裁决：音高曲线突然高 / 低一个八度时，回到原声里听一听，再决定折不折。
 *
 * 只看曲线分不清「追踪器报错了」和「人真的跳了八度」：按邻帧多数票折，报错超过 80 ms 时多数就站在错的那一边，
 * 而真的短促跳高会被折掉。原声分得清。设真实周期是 L：
 * - 报高一个八度（报成 L/2）：位移翻倍以后明显更像；
 * - 报低一个八度（报成 2L）：位移减半以后还是一样像；
 * - 报对了：两头都不沾。
 *
 * 做法：
 * 1. 还没播出的帧切成连贯的小段。只有接缝处跳了大半个八度、或整段离平时音高很远的段才起疑，平常说话到这里就结束；
 * 2. 起疑的段听至多 [SPOTS] 处，每处比较 20 ms 波形错开一个周期 / 两个周期 / 半个周期后的相似度，取中位数当证据；
 * 3. 对所有段做一遍动态规划，每段选「降一个八度 / 不动 / 升一个八度」：改动有代价，原声反对时代价很高，接缝处剩下的
 *    跳变也有代价。原声里根本没有周期时不算反对，让曲线连贯说了算；曲线里没有跳变时，要铁证才动。
 *
 * 句尾气泡音的周期会真的加倍，原声也支持「低八度」：正好低一个八度、比平时低很多、同一口气里有正常音高时，仍跟着正常音高走。
 *
 * 由 [F0Refiner] 在特征线程上调用：单写者，稳态零分配，每块最多听 [BUDGET] 处，耗时有上限。
 */
internal class OctaveJudge(frames: Int) {
    // 每段一格：起止帧、是否接着上一段、接缝处的跳变（log2）、平均音高（log2）……
    private val from = IntArray(frames)
    private val until = IntArray(frames)
    private val linked = BooleanArray(frames)
    private val step = FloatArray(frames)
    private val after = FloatArray(frames)
    private val level = FloatArray(frames)
    private val away = FloatArray(frames)
    private val jumpy = BooleanArray(frames)
    private val doubtful = BooleanArray(frames)

    // 证据，0..1：报高了、报低了、原声里有没有周期。
    private val tooHigh = FloatArray(frames)
    private val tooLow = FloatArray(frames)
    private val clear = FloatArray(frames)
    private val here = FloatArray(SPOTS)
    private val twice = FloatArray(SPOTS)
    private val half = FloatArray(SPOTS)
    private var bestLag = 0

    // 动态规划：下标 0 / 1 / 2 = 降 / 不动 / 升。
    private var cost = FloatArray(3)
    private var next = FloatArray(3)
    private val own = FloatArray(3)
    private val cameFrom = IntArray(frames * 3)

    private var before = 0f
    private var usual = 0f
    private var heard = 0L

    /** 起过疑、去听了原声的块数。 */
    @Volatile var asked = 0L
        private set
    /** 听过原声后认定真的跳了、原样保留的跳变（一上一下算两处）。 */
    @Volatile var kept = 0L
        private set

    /**
     * 原地修正 [logF]（log2 Hz，≤ 0 = 清音）的 [anchor] 之后各帧，返回改了多少帧。
     * [pcm] 是同一个窗口的 16 kHz 原声，第 i 帧的中心在第 (i + 1) × 160 个样本。
     */
    fun settle(logF: FloatArray, touched: BooleanArray, anchor: Int, n: Int, pcm: FloatArray): Int {
        val count = cut(logF, anchor, n)
        if (!suspect(count)) return 0
        asked++
        listen(logF, pcm, count)
        return decide(logF, touched, count)
    }

    /** 记住这个人平时的音高：只看真正播出的帧。 */
    fun remember(logF: FloatArray, start: Int, end: Int) {
        for (i in start until end) {
            val v = logF[i]
            if (v <= 0f) continue
            heard++
            usual += (v - usual) * maxOf(SLOWEST, 1f / heard)
        }
    }

    private fun cut(logF: FloatArray, anchor: Int, n: Int): Int {
        var last = anchor - 1
        while (last >= 0 && logF[last] <= 0f) last--
        before = if (last >= 0) logF[last] else 0f
        var count = 0
        for (i in anchor until n) {
            val v = logF[i]
            if (v <= 0f) continue
            val joined = last >= 0 && i - last - 1 <= F0Refiner.MAX_GAP
            val leap = if (joined) v - logF[last] else 0f
            if (count == 0 || i - last > 1 || abs(leap) >= BREAK) {
                from[count] = i
                linked[count] = joined
                step[count] = leap
                level[count] = 0f
                count++
            }
            until[count - 1] = i + 1
            level[count - 1] += v
            last = i
        }
        for (k in 0 until count) {
            level[k] /= (until[k] - from[k]).toFloat()
            after[k] = if (k + 1 < count && linked[k + 1]) step[k + 1] else 0f
        }
        return count
    }

    private fun suspect(count: Int): Boolean {
        val known = heard >= ENOUGH
        var any = false
        for (k in 0 until count) {
            jumpy[k] = abs(step[k]) >= HARD || abs(after[k]) >= HARD
            away[k] = if (known) level[k] - usual else 0f
            doubtful[k] = jumpy[k] || abs(away[k]) > FAR
            any = any || doubtful[k]
        }
        return any
    }

    private fun listen(logF: FloatArray, pcm: FloatArray, count: Int) {
        var left = BUDGET
        for (k in 0 until count) {
            tooHigh[k] = 0f
            tooLow[k] = 0f
            clear[k] = 1f
            if (!doubtful[k]) continue
            val size = until[k] - from[k]
            val spots = minOf(SPOTS, size)
            if (spots > left) {
                doubtful[k] = false
                continue
            }
            left -= spots
            for (j in 0 until spots) {
                val i = from[k] + (2 * j + 1) * size / (2 * spots)
                val center = (i + 1) * HOP
                val period = RATE * 2f.pow(-logF[i])
                val lag = (period + 0.5f).toInt()
                val reach = maxOf(1, (period * WIDE + 0.5f).toInt())
                val same = alike(pcm, center, lag - reach, lag + reach)
                val best = bestLag
                here[j] = same
                twice[j] = alike(pcm, center, 2 * best - 1, 2 * best + 1) - same
                half[j] = same - alike(pcm, center, best / 2, best / 2 + 1)
            }
            val same = middle(here, spots)
            val gain = middle(twice, spots)
            val loss = middle(half, spots)
            clear[k] = ramp(same, 0.35f, 0.6f)
            if (jumpy[k]) {
                tooHigh[k] = ramp(gain, 0.04f, 0.12f)
                tooLow[k] = 1f - ramp(loss, 0.04f, 0.12f)
            } else {
                // 曲线里没有跳变，只是离平时音高远：很可能就是换了个音高说话，要铁证。
                tooHigh[k] = ramp(gain, 0.15f, 0.3f) * ramp(same + gain, 0.45f, 0.7f)
                tooLow[k] = (1f - ramp(loss, 0.03f, 0.09f)) * ramp(same - loss, 0.45f, 0.7f)
            }
        }
    }

    /**
     * 两小段 20 ms 波形错开 [first]..[last] 个样本时最像有多像（归一化互相关），位移记在 [bestLag]。
     * 前一段固定，后一段逐点后移，能量递推；窗口末尾不够长时整体往前挪。
     */
    private fun alike(pcm: FloatArray, center: Int, first: Int, last: Int): Float {
        val mid = (first + last) / 2
        bestLag = mid
        var a = center - WINDOW / 2 - mid / 2
        a -= maxOf(0, a + last + WINDOW - pcm.size)
        if (a < 0) return 0f
        val front = dot(pcm, a, a)
        var rear = dot(pcm, a + first, a + first)
        var best = NOTHING
        for (lag in first..last) {
            val b = a + lag
            if (lag > first) rear += pcm[b + WINDOW - 1] * pcm[b + WINDOW - 1] - pcm[b - 1] * pcm[b - 1]
            val r = dot(pcm, a, b) / sqrt(front * maxOf(rear, 0f) + 1e-12f)
            if (r > best) {
                best = r
                bestLag = lag
            }
        }
        return if (best > NOTHING) best else 0f
    }

    /** 四路并行累加：加法不必等上一次的结果，ART 与 JVM 上都快得多。 */
    private fun dot(x: FloatArray, a: Int, b: Int): Float {
        var s0 = 0f
        var s1 = 0f
        var s2 = 0f
        var s3 = 0f
        var i = 0
        while (i < WINDOW) {
            s0 += x[a + i] * x[b + i]
            s1 += x[a + i + 1] * x[b + i + 1]
            s2 += x[a + i + 2] * x[b + i + 2]
            s3 += x[a + i + 3] * x[b + i + 3]
            i += 4
        }
        return (s0 + s1) + (s2 + s3)
    }

    private fun decide(logF: FloatArray, touched: BooleanArray, count: Int): Int {
        val known = heard >= ENOUGH
        var breath = 0
        for (k in 0 until count) {
            if (!linked[k]) breath = k
            own[0] = NEVER
            own[1] = 0f
            own[2] = NEVER
            if (doubtful[k]) price(k, breath, count, known)
            for (t in 0..2) {
                var least = Float.MAX_VALUE
                var source = 1
                for (o in 0..2) {
                    val u = if (o == 0) 1 else if (o == 1) 0 else 2 // 打平时优先不动
                    val seam = if (linked[k]) LEAP * ramp(abs(step[k] + t - u), EASY, HARD) else 0f
                    val total = seam + if (k > 0) cost[u] else if (u == 1) 0f else NEVER
                    if (total < least) {
                        least = total
                        source = u
                    }
                }
                next[t] = least + own[t]
                cameFrom[3 * k + t] = source
            }
            val swap = cost
            cost = next
            next = swap
        }
        var t = 1
        if (cost[0] < cost[t]) t = 0
        if (cost[2] < cost[t]) t = 2
        var changed = 0
        for (k in count - 1 downTo 0) {
            if (t != 1) {
                for (i in from[k] until until[k]) {
                    logF[i] += (t - 1).toFloat()
                    touched[i] = true
                }
                changed += until[k] - from[k]
            }
            val source = cameFrom[3 * k + t]
            if (linked[k] && abs(step[k] + t - source) >= HARD) kept++
            t = source
        }
        return changed
    }

    /** 第 [k] 段降 / 不动 / 升各要付多少代价，写进 [own]。段越短，证据越轻。 */
    private fun price(k: Int, breath: Int, count: Int, known: Boolean) {
        val size = until[k] - from[k]
        val weight = minOf(size, FULL) / FULL.toFloat()
        val change = CHANGE + PER_FRAME * minOf(size, 30)
        val objection = OBJECTION * weight * clear[k]
        if (level[k] - 1f >= LOWEST) own[0] = change + objection * (1f - tooHigh[k])
        if (level[k] + 1f <= HIGHEST) {
            own[2] = change + objection * (1f - tooLow[k]) * (if (known && isCreak(k, breath, count)) SOFT else 1f)
        }
        own[1] = WRONG * weight * (if (away[k] > FAR) tooHigh[k] else if (away[k] < -FAR) tooLow[k] else 0f)
        if (jumpy[k] && known) for (t in 0..2) own[t] += PULL * abs(away[k] + t - 1)
    }

    /** 像不像气泡音：短、比平时低很多、跳得正好一个八度，而且同一口气（从第 [breath] 段起）里有高八度的正常音高。 */
    private fun isCreak(k: Int, breath: Int, count: Int): Boolean {
        if (until[k] - from[k] >= CREAK || away[k] >= -0.5f) return false
        if (abs(step[k] + 1f) >= EXACT && abs(after[k] - 1f) >= EXACT) return false
        if (breath == 0 && linked[0] && abs(before - level[k] - 1f) < FAR) return true
        var e = breath
        while (e < count && (e == breath || linked[e])) {
            if ((!doubtful[e] || tooHigh[e] < 0.5f) && abs(level[e] - level[k] - 1f) < FAR) return true
            e++
        }
        return false
    }

    /** 前 [count] 个数的中位数；偶数个时取中间两个的平均。 */
    private fun middle(values: FloatArray, count: Int): Float {
        val upper = F0Refiner.median(values, count) // 顺带把前 count 个排好
        return if (count % 2 == 1) upper else (values[count / 2 - 1] + upper) / 2f
    }

    private fun ramp(v: Float, lo: Float, hi: Float): Float = ((v - lo) / (hi - lo)).coerceIn(0f, 1f)

    companion object {
        private const val RATE = 16_000f
        private const val HOP = 160
        /** 每次比较的波形长度：20 ms。 */
        private const val WINDOW = 320
        const val SPOTS = 3
        const val BUDGET = 24
        /** 周期先在报的值 ±2 % 里找最像的。 */
        private const val WIDE = 0.02f

        // 以下跳变与音高差都是 log2（1 = 一个八度）。
        private const val BREAK = 0.25f
        private const val EASY = 0.3f
        const val HARD = 0.75f
        private const val FAR = 0.35f
        private const val EXACT = 0.12f

        private const val CHANGE = 0.3f
        private const val PER_FRAME = 0.03f
        private const val LEAP = 2.5f
        private const val WRONG = 2.5f
        private const val PULL = 0.4f
        private const val OBJECTION = 8f
        private const val SOFT = 0.15f
        private const val NEVER = 1e9f
        private const val NOTHING = -2f
        private const val FULL = 8
        private const val CREAK = 16

        /** 听够 0.2 秒说话才知道「平时音高」；之后按约 0.5 秒的时间常数慢慢跟。 */
        private const val ENOUGH = 20L
        private const val SLOWEST = 0.02f

        private val LOWEST = log2(F0Refiner.MIN_HZ)
        private val HIGHEST = log2(F0Refiner.MAX_HZ)
    }
}
