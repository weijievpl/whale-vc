/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * T-197 三席横排的几何与落点（纯 JVM，可单测）。
 *
 * 位置 p：0 是第一席，1 是第二席，走在两席之间就是小数。在页面上横滑时，页面、底栏胶囊、图标的亮暗都按同一个 p 画，
 * 所以怎么拖、怎么甩，胶囊都不会比页面慢半拍。手在底栏上时只有胶囊和图标跟着走，页面不动，见 [SeatFlow]。
 */
internal object SeatMath {
    /** 屏幕两边留给系统的返回手势：手机报多少就让多少，再少也让这么宽。 */
    const val EDGE_DP = 16f

    /** 横着走的要比竖着走的多出这么多，才算在翻页；斜着走的归上下滚动。 */
    const val SIDEWAYS = 1.3f

    /** 松手时每秒快过这么多页，就算甩了一下。 */
    const val FLICK = 1f

    /** 离开半页以上才翻过去，正好半页就回来。 */
    private const val HALF = .5f

    /** 拖着胶囊过了两席正中间再多走这么一点，才算换到下一席：手在中间抖，不会一直震。 */
    private const val PAST = .06f

    fun place(page: Int, offset: Float, count: Int): Float = (page + offset).coerceIn(0f, (count - 1).coerceAtLeast(0).toFloat())

    /** 胶囊的中心离底栏左边多远。从右往左排版时第一席在最右边。 */
    fun center(p: Float, width: Float, count: Int, rtl: Boolean): Float = ((if (rtl) count - 1 - p else p) + HALF) * width / count

    /** 第 [seat] 席亮几成：胶囊正压着它是 1，离开一整席是 0。 */
    fun lit(seat: Int, p: Float): Float = (1f - abs(seat - p)).coerceIn(0f, 1f)

    /** 手指正下方是第几席。 */
    fun seatUnder(x: Float, width: Float, count: Int, rtl: Boolean): Int {
        if (width <= 0f || count <= 1) return 0
        val slot = floor(x / width * count).toInt().coerceIn(0, count - 1)
        return if (rtl) count - 1 - slot else slot
    }

    /** 在页面上横着拖了 [dx]：手往左走，后一页进来。 */
    fun pageTravel(dx: Float, width: Float, rtl: Boolean): Float = if (width <= 0f) 0f else (if (rtl) dx else -dx) / width

    /** 在底栏上拖了 [dx]：胶囊跟着手走，一比一。 */
    fun barTravel(dx: Float, width: Float, count: Int, rtl: Boolean): Float = if (width <= 0f) 0f else (if (rtl) -dx else dx) * count / width

    /** 底栏上的手指动够了没有：越过门槛、而且主要是横着走，才算拖；不然还是点一下。 */
    fun dragsBar(dx: Float, dy: Float, slop: Float): Boolean = abs(dx) > slop && abs(dx) >= abs(dy)

    /**
     * 在页面上松手，落到哪一席。[anchor] 是动手时所在的那一席，一次最多翻一页。
     * 甩了就顺着甩的方向走；已经拖过去一截又往回甩的，是不想翻了，回到原处。
     */
    fun afterPage(p: Float, anchor: Int, velocity: Float, count: Int): Int {
        val seat = when {
            velocity >= FLICK -> if (p < anchor) anchor else anchor + 1
            velocity <= -FLICK -> if (p > anchor) anchor else anchor - 1
            p - anchor > HALF -> anchor + 1
            anchor - p > HALF -> anchor - 1
            else -> anchor
        }
        return seat.coerceIn(0, count - 1)
    }

    /** 在底栏上松手：落到最近的一席；正好在两席中间，靠回 [home] 那边。 */
    fun afterBar(p: Float, home: Int, count: Int): Int {
        val low = floor(p).toInt()
        val past = p - low
        val seat = when {
            past > HALF -> low + 1
            past < HALF -> low
            home <= low -> low
            else -> low + 1
        }
        return seat.coerceIn(0, count - 1)
    }

    /** 拖着的胶囊眼下算压在第几席上，[over] 是刚才那一席。 */
    fun passed(p: Float, over: Int): Int = if (abs(p - over) > HALF + PAST) p.roundToInt() else over

    /** 越过门槛的那一刻从哪里开始算位移：扣掉门槛那一小段，页面和胶囊不会先跳一下。 */
    fun grabbedAt(down: Float, now: Float, slop: Float): Float = down + sign(now - down) * slop
}

/** 一根手指从按下到抬起归谁。定了就不再换人：横滑的胶囊滑到头，剩下的也不会变成翻页。 */
internal enum class SwipeOwner { WATCHING, PAGE, OTHERS }

/**
 * 页面上的一次触摸归谁（纯 JVM，可单测）。优先级从高到低：屏幕两边的系统返回手势、滑杆和横滑的胶囊这些自己要左右动的控件、
 * 上下滚动，最后才是翻页。底栏自己另管，手指按在底栏上时不会走到这里。
 */
internal class SwipeReferee(private val slop: Float) {
    var owner: SwipeOwner = SwipeOwner.OTHERS
        private set

    /** 翻页的位移从哪里算起。 */
    var from = 0f
        private set
    private var downX = 0f
    private var downY = 0f

    /** 手指按在 [x]、[y]。[left]、[right] 是两边让给系统的宽度；[held] 是按在了自己要左右动的控件上，一开始就归它。 */
    fun down(x: Float, y: Float, width: Float, left: Float, right: Float, held: Boolean): SwipeOwner {
        downX = x
        downY = y
        from = x
        owner = if (held || x < left || x > width - right) SwipeOwner.OTHERS else SwipeOwner.WATCHING
        return owner
    }

    /** 手指走到 [x]、[y]。[taken] 是页面里已经有控件认领了这一步（多半是列表开始上下滚）。 */
    fun move(x: Float, y: Float, taken: Boolean): SwipeOwner {
        if (owner != SwipeOwner.WATCHING) return owner
        val dx = abs(x - downX)
        val dy = abs(y - downY)
        when {
            taken -> owner = SwipeOwner.OTHERS
            dx > slop && dx > SeatMath.SIDEWAYS * dy -> {
                from = SeatMath.grabbedAt(downX, x, slop)
                owner = SwipeOwner.PAGE
            }
            dy > slop -> owner = SwipeOwner.OTHERS
        }
        return owner
    }
}
