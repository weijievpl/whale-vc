/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * T-239：调色轮盘的几何（纯 JVM）。圆心是 (0, 0)，半径是 1，y 朝下。
 *
 * 音色均匀地放在圆周上，第一个在正上方，顺时针排。焦点离谁近谁就多，按距离的平方反比算；停在圆心大家一样多。
 * 每个至少留 [LEAST]，不然贴到谁身上，别的就没了。
 */
internal object BlendWheel {
    data class Spot(val x: Float, val y: Float)

    const val LEAST = 0.01
    val CENTRE = Spot(0f, 0f)
    private const val CLOSE = 1e-6
    private val STEPS = listOf(1f to 0f, .7f to .7f, 0f to 1f, -.7f to .7f, -1f to 0f, -.7f to -.7f, 0f to -1f, .7f to -.7f)
    /** 离得比这还近，就算贴上了。 */
    private const val TOUCH = 1e-4

    fun rim(count: Int): List<Spot> = List(count) { i ->
        val angle = 2 * PI * i / count - PI / 2
        Spot(cos(angle).toFloat(), sin(angle).toFloat())
    }

    /** 拖到圆外的，收回到圆周上。 */
    fun inside(x: Float, y: Float): Spot {
        val away = hypot(x, y)
        return if (!away.isFinite()) CENTRE else if (away <= 1f) Spot(x, y) else Spot(x / away, y / away)
    }

    /** 焦点停在 [at] 时各占多少，加起来是 1。 */
    fun shares(at: Spot, count: Int): List<Double> {
        val rim = rim(count)
        val near = rim.map { hypot((it.x - at.x).toDouble(), (it.y - at.y).toDouble()) }
        val touched = near.indexOfFirst { it < TOUCH }
        val raw = if (touched >= 0) near.indices.map { if (it == touched) 1.0 else 0.0 } else near.map { 1 / (it * it) }
        return floored(raw)
    }

    /**
     * 比例是用滑杆定的时候，焦点该挪到哪：从 [from] 起找一个算出来最接近 [shares] 的位置。四个以上的音色，盘上不是每种比例都有，取最近的。
     * 本来就对得上就不动，免得碰一下滑杆焦点跳走。
     */
    fun follow(shares: List<Double>, from: Spot): Spot {
        val near = search(shares, from)
        if (off(shares, near) < CLOSE) return near
        val rim = rim(shares.size)
        val middle = inside(shares.indices.sumOf { shares[it] * rim[it].x }.toFloat(), shares.indices.sumOf { shares[it] * rim[it].y }.toFloat())
        return listOf(near, search(shares, middle)).minBy { off(shares, it) }
    }

    /** 八个方向试，有更近的就过去，没有就把步子减半。 */
    private fun search(shares: List<Double>, from: Spot): Spot {
        var at = from
        var miss = off(shares, at)
        var step = 0.25f
        while (step > 0.001f && miss >= CLOSE) {
            val next = STEPS.map { (x, y) -> inside(at.x + x * step, at.y + y * step) }.minBy { off(shares, it) }
            val now = off(shares, next)
            if (now < miss) {
                at = next
                miss = now
            } else {
                step /= 2
            }
        }
        return at
    }

    private fun off(shares: List<Double>, at: Spot): Double = shares(at, shares.size).zip(shares).sumOf { (a, b) -> (a - b) * (a - b) }

    /** 把第 [index] 个调到 [share]，别的按原来的比例分剩下的。 */
    fun set(shares: List<Double>, index: Int, share: Double): List<Double> {
        val most = 1 - LEAST * (shares.size - 1)
        val mine = share.coerceIn(LEAST, most)
        val others = shares.sum() - shares[index]
        return floored(shares.mapIndexed { i, it -> if (i == index) mine else if (others > 0) it / others * (1 - mine) else (1 - mine) / (shares.size - 1) }, keep = index)
    }

    /** 归一，再把不够 [LEAST] 的补到 [LEAST]，多出来的由别的按比例让；[keep] 那个不让。 */
    private fun floored(raw: List<Double>, keep: Int = -1): List<Double> {
        val sum = raw.sum()
        val even = raw.map { it / sum }
        val fixed = if (keep >= 0) even[keep] else 0.0
        val low = even.indices.filterTo(HashSet()) { it != keep && even[it] <= LEAST }
        var rest = emptyList<Int>()
        var times = 1.0
        // 补了几个，剩下的就得再让一点，可能又有新的不够。
        while (true) {
            rest = even.indices.filter { it !in low && it != keep }
            times = (1 - fixed - LEAST * low.size) / rest.sumOf { even[it] }
            if (!low.addAll(rest.filter { even[it] * times < LEAST })) break
        }
        return even.indices.map { i ->
            when {
                i == keep -> if (rest.isEmpty()) 1 - LEAST * low.size else fixed
                i in low -> LEAST
                else -> even[i] * times
            }
        }
    }
}
