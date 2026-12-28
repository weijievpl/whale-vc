/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.liquid

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 一块玻璃是怎么磨的，长度都以 dp 计。
 * [band] 从边缘往里多宽是弧面，再往里是平的、不弯；[bend] 左右两边最边上那一圈看到的是往里多远的东西，[rise] 是上下两边的；
 * [split] 红蓝两色分开的程度；[glint] 边缘那道亮线多宽；[zoom] 小于 1 时，里面的东西整个放大一点。
 */
internal data class LensCut(val band: Float, val bend: Float, val split: Float, val glint: Float = 1.3f, val rise: Float = bend, val zoom: Float = 1f) {
    /** 往 [other] 变过去，[t] 从 0 到 1。 */
    fun toward(other: LensCut, t: Float): LensCut {
        fun mix(from: Float, to: Float) = from + (to - from) * t
        return LensCut(mix(band, other.band), mix(bend, other.bend), mix(split, other.split), mix(glint, other.glint), mix(rise, other.rise), mix(zoom, other.zoom))
    }
}

/** 底栏的真折射什么时候开、磨成什么样（纯 JVM）。只有底栏这一块胶囊和里面那枚水滴用它，卡片、弹层都不用。 */
internal object BarLensPolicy {
    /** 着色器折射要 Android 13。 */
    const val MIN_SDK = 33

    /** 图标和字离胶囊上下边只有 10dp 出头，底色到那里就得恢复原来的厚度，字才清楚。 */
    val BAR = LensCut(band = 12f, bend = 10f, split = .05f)

    /** 水滴停住时，图标和字离它的上下边有 7dp 多：弯折不能伸到那里，不然字会被拉到边上。 */
    val DROPLET = LensCut(band = 10f, bend = 7f, split = .14f)

    /** 按住、拖动时鼓起来的样子。上下比左右弯得少：图标和字就在中间，上下弯多了会被拉到边上去。 */
    val SWOLLEN = LensCut(band = 18f, bend = 16f, split = .08f, glint = 2.2f, rise = 7f, zoom = .9f)

    /** 涨到 [swell] 时水滴的磨法。弹过头时按 0 和 1 算。 */
    fun droplet(swell: Float): LensCut = DROPLET.toward(SWOLLEN, swell.coerceIn(0f, 1f))

    /** 按住时长宽各涨多少。 */
    const val SWELL_WIDE = .18f
    const val SWELL_TALL = .25f

    /** 按住时像是被提起来这么高，影子跟着出来。 */
    const val LIFT_DP = 10f

    /** 点一下松得太快时，也先涨到这么多再落回去，不然什么都看不见。 */
    const val TAP_SWELL = .7f

    /** 涨大时高度最多让出多少给「拉长变扁」：全让的话，一拖快就缩回胶囊里去了。 */
    private const val KEEP_TALL = .8f

    fun wide(swell: Float, stretch: Float): Float = (1f + SWELL_WIDE * swell) * DropletTail.wide(stretch)
    fun tall(swell: Float, stretch: Float): Float =
        (1f + SWELL_TALL * swell) * (1f - (1f - DropletTail.thin(stretch)) * (1f - KEEP_TALL * swell.coerceIn(0f, 1f)))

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

        /** 往前拉长的同时变扁，看上去还是那么多水。[stretch] 小于 0 是反过来：收窄、变高。 */
        fun wide(stretch: Float): Float = 1f + .18f * stretch
        fun thin(stretch: Float): Float = 1f / wide(stretch)
    }
}

/**
 * 水滴的果冻劲儿（T-173，纯 JVM）：[DropletTail] 说该拉多长，身子像挂在弹簧上跟过去。
 * 跑起来拉长，刹住时先挤一下再弹回来，晃一大一小两下就圆了；跑得越快，拉得越长，刹得也越重。
 * 弹簧按过了多久直接算到位，不一小步一小步地凑：掉几帧也不会越晃越大，60 和 120 帧看起来一样。
 */
internal class DropletJelly {
    private val tail = DropletTail()
    private var pull = 0f
    private var shape = 0f
    private var speed = 0f

    /** 已经圆了，不用再一帧帧地算。 */
    val still: Boolean get() = shape == 0f && speed == 0f && pull == 0f

    /** 过了 [seconds] 秒，水滴在 [head]。返回形变：大于 0 是拉长，小于 0 是挤高，0 是圆的。 */
    fun follow(head: Float, slotWidth: Float, seconds: Float): Float {
        val step = seconds.coerceIn(0f, LONGEST_STEP)
        val before = pull
        pull = tail.follow(head, slotWidth, step)
        if (step <= 0f) return shape.coerceIn(SQUASHED, STRETCHED)
        // 正在刹车时，不只是不拉了，还往回推一把：「duang」就是这一下。
        val goal = (pull + (pull - before) / step * BRAKE).coerceIn(-1f, 1.2f)
        val swing = STIFFNESS * sqrt(1f - DAMPING * DAMPING)
        val fade = exp(-DAMPING * STIFFNESS * step)
        val c = cos(swing * step)
        val s = sin(swing * step)
        val off = shape - goal
        val lean = (speed + DAMPING * STIFFNESS * off) / swing
        shape = goal + fade * (off * c + lean * s)
        speed = fade * ((lean * swing - DAMPING * STIFFNESS * off) * c - (off * swing + DAMPING * STIFFNESS * lean) * s)
        if (pull == 0f && before == 0f && abs(shape) < REST && abs(speed) < REST * STIFFNESS) {
            shape = 0f
            speed = 0f
        }
        return shape.coerceIn(SQUASHED, STRETCHED)
    }

    companion object {
        /** 晃两下就停；再小就成了抖个不停。 */
        const val DAMPING = .42f

        /** 每秒转多少弧度，约三分之一秒晃一个来回。 */
        const val STIFFNESS = 22.4f

        /** 刹车时往回推多重：拉伸每秒变化多少，就按这个倍数加进去。 */
        const val BRAKE = .07f

        /** 最扁和最长。挤高的时候不碰胶囊的上下边。 */
        const val SQUASHED = -.55f
        const val STRETCHED = 1.3f
        private const val REST = .004f
        private const val LONGEST_STEP = .1f
    }
}
