/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.withFrameNanos
import com.rvc.app.theme.AccentHue
import com.rvc.app.ui.design.WhaleDynamicPalettePolicy
import kotlin.math.abs
import kotlin.math.exp

/**
 * 强调色一点点流到新的颜色（T-173，纯 JVM）：拖着色带时全站跟着手指变，点一下时从旧颜色过渡过去，中途改主意就从眼前的颜色接着走。
 *
 * 不盖旧画面（[LookFader] 那样会把圆钮的旧位置也盖上来，看着像往回跳了一下），也不进外壳的组合：
 * [paint] 只改色板里跟强调色有关的那几个颜色，哪里用到哪里重排。[painted] 是现在真正画着的。只在主线程用。
 */
internal class AccentTide(
    private val painted: () -> ThemeAccentTokens?,
    private val paint: (ThemeAccentTokens) -> Unit,
) {
    /** 混到一半的颜色按光的多少记着，不取整，走得再慢也不会停在半路。 */
    private val mix = DoubleArray(3)
    private var mixed = 0
    private val pace = AccentPace()

    /** 流到 [to] 为止，随时可以取消。[calm] 时不过渡，但换得同样不会太密。 */
    suspend fun flow(to: ThemeAccentTokens, calm: Boolean) {
        if (painted() == to) return
        while (painted() != to) {
            val seconds = pace.turn(withFrameNanos { it }) ?: continue
            paint(if (calm) to else toward(to, painted() ?: to, seconds))
        }
        // 再看一帧：最后这一下慢不慢，下次换得勤不勤要用。
        pace.look(withFrameNanos { it })
        pace.rest()
    }

    private fun toward(to: ThemeAccentTokens, now: ThemeAccentTokens, seconds: Float): ThemeAccentTokens {
        if (now.primary != mixed) for (i in mix.indices) mix[i] = AccentHue.linear(now.primary ushr (16 - 8 * i))
        val share = 1.0 - exp(-seconds.toDouble() * CATCH_UP)
        var argb = 0xFF
        var apart = 0
        for (i in mix.indices) {
            val goal = (to.primary ushr (16 - 8 * i)) and 0xFF
            // 按光的多少混，亮度就从这头直着走到那头，途中不会忽明忽暗，压在上面的字也一直看得清。
            mix[i] += (AccentHue.linear(goal) - mix[i]) * share
            val here = AccentHue.channel(mix[i])
            apart = maxOf(apart, abs(here - goal))
            argb = (argb shl 8) or here
        }
        if (apart <= CLOSE) return to
        mixed = argb
        return ThemeAccentTokens(argb, WhaleDynamicPalettePolicy.bestOnColorArgb(argb), to.source)
    }

    private companion object {
        /** 每秒追上多少倍的差距：大约五分之一秒走完九成五。 */
        const val CATCH_UP = 16.0

        /** 每个通道都只差这么多，看不出来了，直接到位。 */
        const val CLOSE = 2
    }
}

/**
 * 多久换一次颜色（纯 JVM）。换一次，用到强调色的地方都要重排；圆钮跟不跟手比颜色细不细腻要紧。
 * 换完那一帧没有变慢，就一秒换六十次；变慢了，慢出来多少就歇几倍的时间，再慢的手机上圆钮也是顺的。
 */
internal class AccentPace {
    private var last = NEVER
    private var turned = NEVER
    private var counted = 0L
    private var beat = BEAT_NANOS
    private var pause = 0L

    /** [at] 是这一帧的时刻。该换就返回该往前走几秒，还不到时候返回 null。 */
    fun turn(at: Long): Float? {
        // 刚开始走，前面空着的时间不算。
        if (!look(at)) counted = at - beat
        if (turned != NEVER && at - turned in 0L until maxOf(APART_NANOS, pause)) return null
        val seconds = (at - counted) / 1e9f
        turned = at
        counted = at
        return seconds
    }

    /** 记下这一帧；上一帧换过颜色的话，顺便看它慢了多少。和上一帧接不上时返回 false。 */
    fun look(at: Long): Boolean {
        val gap = at - last
        val following = last != NEVER && gap in 0L..STALE_NANOS
        if (following) {
            if (gap >= SHORTEST_BEAT_NANOS) beat = minOf(beat, gap)
            if (turned == last) pause = ((gap - beat) * REST).coerceIn(0L, LONGEST_PAUSE_NANOS)
        }
        last = at
        return following
    }

    /** 到位了。下次再开始时，中间空着的时间不算这一帧慢。 */
    fun rest() {
        last = NEVER
    }

    private companion object {
        const val NEVER = Long.MIN_VALUE

        /** 还不知道屏幕多快时按 60Hz 算；比 240Hz 还短的间隔不当真。 */
        const val BEAT_NANOS = 16_700_000L
        const val SHORTEST_BEAT_NANOS = 4_000_000L

        /** 两次至少隔这么久，120Hz 的屏幕上就是隔一帧换一次。 */
        const val APART_NANOS = 14_000_000L

        /** 慢出来的时间歇几倍，最多歇多久。 */
        const val REST = 4
        const val LONGEST_PAUSE_NANOS = 120_000_000L

        /** 这么久没有新的一帧，就当重新开始。 */
        const val STALE_NANOS = 250_000_000L
    }
}
