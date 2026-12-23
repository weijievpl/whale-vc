/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

/** 进度为 0 时的样子：控制台缩成胶囊，胶囊缩成挖孔上的一个圆。[centerX] 是它在窗口里的横向中心，null = 窗口正中。 */
internal data class IslandSeed(val width: Float, val height: Float, val centerX: Float? = null)

/** 某一刻看得见的那一块（窗口内坐标，像素）：上边始终贴着窗口上边。 */
internal data class IslandFrame(val left: Float, val right: Float, val bottom: Float, val radius: Float) {
    val width: Float get() = right - left
    val centerX: Float get() = (left + right) / 2f
}

/**
 * 灵动岛外形的变化（纯 JVM，可单测；T-120）。
 *
 * 窗口大小在动画里从不改变，看得见的外形、内容的透明度都由同一个进度推出来，只在图层和绘制阶段使用：
 * 0 时与胶囊逐像素重合，1 时铺满窗口，中途任何一刻都能掉头。
 */
internal object IslandMorph {
    /** 胶囊上的字在展开的头 1/4 里淡掉；控制台的内容等外形撑开一些才出现，不会挤成一团。 */
    private const val SEED_GONE_AT = .25f
    private const val CONTENT_FROM = .28f
    private const val CONTENT_SPAN = .42f
    private const val VANISH_SPAN = .35f

    /** 弹簧冲过头的那一点折回来：窗口就这么大，画到外面也看不见，看起来是碰到边轻轻弹了一下。 */
    fun settle(progress: Float): Float = (if (progress > 1f) 2f - progress else progress).coerceIn(0f, 1f)

    fun lerp(from: Float, to: Float, fraction: Float): Float = from + (to - from) * fraction

    /** 外形的横向中心：从胶囊中心滑到窗口正中。 */
    fun centerX(progress: Float, width: Float, seed: IslandSeed): Float =
        lerp(seed.centerX ?: (width / 2f), width / 2f, settle(progress))

    fun frame(progress: Float, width: Float, height: Float, seed: IslandSeed, radius: Float): IslandFrame {
        val p = settle(progress)
        val w = lerp(minOf(seed.width, width), width, p)
        val h = lerp(minOf(seed.height, height), height, p)
        val left = (centerX(progress, width, seed) - w / 2f).coerceIn(0f, (width - w).coerceAtLeast(0f))
        val corner = minOf(lerp(seed.height / 2f, radius, p), minOf(w, h) / 2f).coerceAtLeast(0f)
        return IslandFrame(left, left + w, h, corner)
    }

    fun seedAlpha(progress: Float): Float = (1f - settle(progress) / SEED_GONE_AT).coerceIn(0f, 1f)

    fun contentAlpha(progress: Float): Float = ((settle(progress) - CONTENT_FROM) / CONTENT_SPAN).coerceIn(0f, 1f)

    /**
     * 控制台的玻璃比胶囊透一点（T-129）。展开到一半时两层叠着，垫在下面的胶囊底要画多浓，
     * 合起来的不透明度才会从 [capsule] 直直走到 [panel]，中途不会忽然透一下。
     */
    fun underlay(progress: Float, capsule: Float, panel: Float): Float {
        val p = settle(progress)
        val seenThrough = 1f - panel * p
        if (seenThrough <= 0f) return 0f
        return (1f - (1f - lerp(capsule, panel, p)) / seenThrough).coerceIn(0f, 1f)
    }

    /** 缩回去什么也不留（自动隐藏）时，靠近挖孔的那一段顺便淡出。 */
    fun vanishAlpha(progress: Float): Float = (settle(progress) / VANISH_SPAN).coerceIn(0f, 1f)
}
