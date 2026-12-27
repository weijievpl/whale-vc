/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.liquid

import kotlin.math.abs
import kotlin.math.exp

/**
 * 一块玻璃是怎么磨的，长度都以 dp 计。
 * [band] 从边缘往里多宽是弧面，再往里是平的、不弯；[bend] 最边上那一圈看到的是往里多远的东西；
 * [split] 红蓝两色分开的程度；[glint] 边缘那道亮线多宽。
 */
internal data class LensCut(val band: Float, val bend: Float, val split: Float, val glint: Float = 1.3f)

/** 底栏的真折射什么时候开、磨成什么样（纯 JVM）。只有底栏这一块胶囊和里面那枚水滴用它，卡片、弹层都不用。 */
internal object BarLensPolicy {
    /** 着色器折射要 Android 13。 */
    const val MIN_SDK = 33

    val BAR = LensCut(band = 16f, bend = 13f, split = .05f)

    /** 水滴停住时，图标和字离它的上下边都有 9dp：弯折不能伸到那里，不然字会被拉到边上。 */
    val DROPLET = LensCut(band = 12f, bend = 7f, split = .14f)

    /** 玻璃最边上还留多少底色。中间的厚度沿用胶囊本来的那个。 */
    const val RIM_VEIL = .12f

    /** 水滴里垫在字下面的主色有多浓。选中的字色是按不超过 [com.rvc.app.ui.design.WhaleDynamicPalettePolicy.INK_WASH_ALPHA] 推导的。 */
    const val DROPLET_WASH = .14f

    /**
     * 四样都满足才开：系统够新、正在用带层次的液态玻璃（哑光、工程、纯平档和省电模式都不是）、没开减弱动效、
     * 这台手机认得这段着色器。少一样就是原来那颗微透的胶囊。[works] 要真的去编译一次，放在最后问。
     */
    fun enabled(sdk: Int, layeredGlass: Boolean, reduceMotion: Boolean, works: () -> Boolean): Boolean =
        sdk >= MIN_SDK && layeredGlass && !reduceMotion && works()
}

/**
 * 水滴的尾巴：身子追着头走，落后多少就拉长多少，停下来就缩回去。
 * 只跟当前位置和过了多久有关，和屏幕是 60 还是 120 帧无关。
 */
internal class DropletTail {
    private var tail = Float.NaN

    /** 过了 [seconds] 秒，头在 [head]。返回拉长的程度，0 是圆的，1 是拉到头。 */
    fun follow(head: Float, slotWidth: Float, seconds: Float): Float {
        if (head.isNaN() || slotWidth <= 0f) return 0f
        val before = if (tail.isNaN()) head else tail
        tail = before + (head - before) * (1f - exp(-seconds.coerceIn(0f, .1f) * CATCH_UP))
        val lag = abs(head - tail)
        if (lag < REST_PX) {
            tail = head
            return 0f
        }
        return (lag / (slotWidth * FULL_LAG)).coerceAtMost(1f)
    }

    companion object {
        /** 每秒追上多少倍的差距。 */
        const val CATCH_UP = 18f

        /** 落后半格就算拉到头。 */
        const val FULL_LAG = .5f
        private const val REST_PX = .5f

        /** 往前拉长的同时变扁，看上去还是那么多水。 */
        fun wide(stretch: Float): Float = 1f + .16f * stretch
        fun thin(stretch: Float): Float = 1f / wide(stretch)
    }
}
