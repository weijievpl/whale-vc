/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * 一次切页（纯 JVM）：[active] 正在进来，[from] 是动手那一刻各页的到场程度，没写的是 0。
 *
 * 到场过半才看得见（[PageFadePolicy.alpha]）。一进一退的两页加起来始终是 1，所以最多一页看得见，旧页刚淡完新页就接上。
 * 以前每页各走各的动画，头一次打开的页一搭好就是全亮的，旧页还在淡出，两页的字叠在一起。
 */
internal class PageStage private constructor(val active: Int, private val from: Map<Int, Float>) {

    /** [page] 在切到 [progress]（0 到 1）时的到场程度。 */
    fun presence(page: Int, progress: Float): Float {
        val start = from[page] ?: 0f
        val end = if (page == active) 1f else 0f
        // 走完了就是整整的 1：差一点点，这一页就会一直当成半透明的来画。
        return if (progress >= 1f) end else start + (end - start) * progress
    }

    /** 正在进来的这页动手时已经到了几成。 */
    val headStart: Float get() = from[active] ?: 0f

    /** 有没有别的页还看得见。没有的话，新页就不用等谁淡完。 */
    val leaving: Boolean get() = from.any { (page, share) -> page != active && share > PageFadePolicy.HALF }

    /**
     * 切到 [progress] 时又要去 [next]：看得见的那页从眼下的样子接着走，不跳；已经看不见的页直接退场，不留着占份额，
     * 免得新页要等它们都让完才露面，中间空着一段。刚好点在两页交接的时候，屏上几乎是空的，新页马上露面。
     */
    fun turn(next: Int, progress: Float): PageStage {
        val seen = (from.keys + active).firstOrNull { presence(it, progress) > PageFadePolicy.FIRST_SIGHT }
            ?: return PageStage(next, mapOf(next to PageFadePolicy.FIRST_SIGHT))
        val share = presence(seen, progress)
        return PageStage(next, if (seen == next) mapOf(next to share) else mapOf(seen to share, next to 1f - share))
    }

    companion object {
        fun resting(page: Int) = PageStage(page, mapOf(page to 1f))
    }
}

/** 外壳切页只有这一份进度，几页都按它画。[presence] 只在绘制阶段读，切页时外壳不逐帧重组。 */
@Stable
internal class PageTurn(first: Int) {
    var stage: PageStage by mutableStateOf(PageStage.resting(first))
        private set
    private var progress by mutableFloatStateOf(1f)

    /** 这一页是头一次打开，正要现搭。 */
    private var fresh = false

    fun presence(page: Int): Float = stage.presence(page, progress)

    /** 去 [page]。[fresh] 是头一次打开。还有旧页看得见时，新页从看不见开始，由 [run] 推着走。 */
    fun to(page: Int, fresh: Boolean) {
        if (page == stage.active) return
        stage = stage.turn(page, progress)
        progress = 0f
        this.fresh = fresh
    }

    /** 把眼下这次切页走完。[snap] 是减弱动效：直接换过去。 */
    suspend fun run(snap: Boolean) {
        val mine = stage
        if (progress >= 1f) return
        if (snap) {
            progress = 1f
            return
        }
        // 旧页还看得见才有得等；屏上已经空了，等一帧就多空一帧。
        if (fresh && mine.leaving) settle()
        val easing = if (mine.leaving) FastOutSlowInEasing else LinearOutSlowInEasing
        animate(progress, 1f, animationSpec = tween(PageFadePolicy.durationMs(mine.headStart), easing = easing)) { value, _ ->
            // 刚又切去别的页：这一次的余波不能推着新的那次往前跳。
            if (stage === mine) progress = value
        }
    }

    /** 等到没有在切页。 */
    suspend fun settled() {
        snapshotFlow { progress }.first { it >= 1f }
    }

    /** 头一次打开的页，搭它的那几帧最慢。先留着旧页，等到一帧顺了再动，免得淡入淡出一下跳完；最多等 [MAX_SETTLE_FRAMES] 帧。 */
    private suspend fun settle() {
        var last = withFrameNanos { it }
        repeat(MAX_SETTLE_FRAMES) {
            val now = withFrameNanos { it }
            if (now - last <= SMOOTH_FRAME_NANOS) return
            last = now
        }
    }

    companion object {
        const val MAX_SETTLE_FRAMES = 6

        /** 60Hz 一帧约 17ms，比这快就算顺。 */
        const val SMOOTH_FRAME_NANOS = 20_000_000L
    }
}

/** 首页出来以后等这么久再动手：第一屏的入场和读盘这时都过去了。 */
internal const val PREPARE_AFTER_MS = 1_500L

/** 备好一页，隔这么久再备下一页：别连着占住主线程，首页要一直跟手。 */
internal const val PREPARE_GAP_MS = 700L

/**
 * 把还没打开过的 [pages] 挨个在后台搭好，头一次点过去就不用现搭。每一页都等到 [quiet]（没在切页、主线程空着）才动手；
 * 等的时候人自己点开了的，就不用再搭。
 */
internal suspend fun prepareInTurn(
    pages: List<Int>,
    ready: (Int) -> Boolean,
    prepare: (Int) -> Unit,
    quiet: suspend () -> Unit,
    pause: suspend (Long) -> Unit = { delay(it) },
) {
    var wait = PREPARE_AFTER_MS
    for (page in pages) {
        if (ready(page)) continue
        pause(wait)
        quiet()
        if (!ready(page)) prepare(page)
        wait = PREPARE_GAP_MS
    }
}
