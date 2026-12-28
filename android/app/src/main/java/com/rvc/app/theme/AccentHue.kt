/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.theme

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * T-129 强调色渐变条上的颜色（纯 JVM，可单测）：位置 0..1 从左到右走一圈色相，从 0° 的红到 350° 的玫瑰。
 *
 * 「拖到哪里都看得清」不靠事后修正：每个位置的相对亮度都锁在 .244～.292 这条窄带里，白色大字压在上面 ≥ 3:1、
 * 深色小字 ≥ 4.5:1，所以既拖不出看不清字的浅灰，也拖不出刺眼的荧光色。强调色自己写成小字时另走字色推导，同样 ≥ 4.5:1。
 * 浓度按各个色相在屏幕上真正能显示的上限取：同样的亮度下黄绿和青天生没有红、紫那么浓，那两段看起来就更沉稳。
 */
object AccentHue {
    /** 色带分成这么多格，一格约 2°。圆钮跟手，取色按格：选中的颜色一定能原样找回自己的位置。 */
    const val SLOTS = 180
    const val STEP = 1f / SLOTS

    /** [hue]、[chroma] 是 OKLCH 的色相（度，走过一圈继续往上数）与浓度，[luminance] 是 WCAG 相对亮度。 */
    private class Stop(val at: Float, val hue: Float, val chroma: Float, val luminance: Float)

    /** 锚点之间直线过渡。间距按颜色变化的快慢排过：拖过同样的距离，颜色走得差不多远，没有哪一段一闪而过。 */
    private val STOPS = listOf(
        Stop(0f, 24f, .185f, .254f),
        Stop(.033f, 34f, .185f, .262f),
        Stop(.086f, 50f, .170f, .280f),
        Stop(.148f, 70f, .140f, .290f),
        Stop(.216f, 98f, .132f, .288f),
        Stop(.289f, 126f, .148f, .278f),
        Stop(.350f, 148f, .156f, .268f),
        Stop(.416f, 170f, .119f, .258f),
        Stop(.476f, 200f, .102f, .252f),
        Stop(.537f, 230f, .119f, .248f),
        Stop(.626f, 258f, .170f, .250f),
        Stop(.695f, 280f, .180f, .246f),
        Stop(.766f, 302f, .185f, .246f),
        Stop(.857f, 330f, .185f, .246f),
        Stop(.935f, 354f, .185f, .246f),
        Stop(1f, 374f, .185f, .248f),
    )

    /** 从这个 OKLCH 色相起叫这个名字。上一版六颗圆点的颜色都还叫原来的名字。 */
    private val NAMES = listOf(
        0f to "玫瑰", 10f to "绯红", 28f to "朱橙", 34f to "珊瑚", 42f to "暖橙", 56f to "琥珀",
        82f to "芥黄", 112f to "青苔", 135f to "翠绿", 158f to "薄荷", 184f to "湖青", 208f to "天青",
        240f to "海蓝", 270f to "靛蓝", 288f to "紫藤", 318f to "兰紫", 338f to "品红", 350f to "玫瑰",
    )

    /** 灰没有色相；这个浓度以下都算灰。 */
    private const val GREY_CHROMA = .02
    private const val CORAL_HUE = 35f

    private val table: IntArray by lazy { IntArray(SLOTS + 1) { solve(it / SLOTS.toFloat()) } }

    /** 色带上 [position]（0..1）那一格的颜色。 */
    fun argbAt(position: Float): Int = table[slotOf(position)]

    fun slotOf(position: Float): Int = if (position.isNaN()) 0 else (position.coerceIn(0f, 1f) * SLOTS).roundToInt()

    /**
     * 任意一个颜色在色带上的位置，只看色相：旧版本存下的六种颜色、照片取的色、默认珊瑚都有地方停。
     * 没有色相的灰停在珊瑚那里。
     */
    fun positionOf(argb: Int): Float {
        val first = STOPS.first().hue
        val last = STOPS.last().hue
        var hue = hueOf(argb).let { if (it.isNaN()) CORAL_HUE else it }
        if (hue < first) hue += 360f
        // 一圈的首尾之间留着一道窄缝（350°～360°）：落在缝里就停到更近的那一头。
        if (hue > last) return if (hue - last <= first + 360f - hue) 1f else 0f
        val next = STOPS.indexOfFirst { hue <= it.hue }.coerceAtLeast(1)
        val from = STOPS[next - 1]
        val to = STOPS[next]
        val at = from.at + (to.at - from.at) * (hue - from.hue) / (to.hue - from.hue)
        return (slotOf(at) * STEP).coerceAtMost(1f)
    }

    /** 界面上给人看的一句话，例如「海蓝 · 色相 218°」；没有色相的旧颜色只写「自选」。 */
    fun describe(argb: Int): String = nameOf(argb)?.let { "$it · 色相 ${degreesOf(argb)}°" } ?: "自选"

    /** 色名；灰没有名字。 */
    fun nameOf(argb: Int): String? {
        val hue = hueOf(argb)
        return if (hue.isNaN()) null else NAMES.last { hue >= it.first }.second
    }

    /** 常见的色相角：0 红、120 绿、240 蓝。 */
    fun degreesOf(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        val top = maxOf(r, g, b)
        val span = (top - minOf(r, g, b)).toFloat()
        if (span == 0f) return 0
        val turn = when (top) {
            r -> (g - b) / span
            g -> 2f + (b - r) / span
            else -> 4f + (r - g) / span
        }
        return ((turn * 60f).roundToInt() + 360) % 360
    }

    /** 给定色相与浓度，解出正好达到目标亮度的那个颜色。亮度是三个立方项之和，牛顿法几步就到。 */
    private fun solve(position: Float): Int {
        val next = STOPS.indexOfFirst { position <= it.at }.coerceAtLeast(1)
        val from = STOPS[next - 1]
        val to = STOPS[next]
        val t = (position - from.at) / (to.at - from.at)
        val angle = (from.hue + (to.hue - from.hue) * t) * PI / 180.0
        val chroma = from.chroma + (to.chroma - from.chroma) * t
        val aimed = (from.luminance + (to.luminance - from.luminance) * t).toDouble()
        val a = chroma * cos(angle)
        val b = chroma * sin(angle)
        val dl = .3963377774 * a + .2158037573 * b
        val dm = -.1055613458 * a - .0638541728 * b
        val ds = -.0894841775 * a - 1.2914855480 * b
        var light = cbrt(aimed)
        repeat(6) {
            val l = light + dl
            val m = light + dm
            val s = light + ds
            light -= (Y_L * l * l * l + Y_M * m * m * m + Y_S * s * s * s - aimed) / (3.0 * (Y_L * l * l + Y_M * m * m + Y_S * s * s))
        }
        val l = (light + dl).pow(3)
        val m = (light + dm).pow(3)
        val s = (light + ds).pow(3)
        val red = channel(4.0767416621 * l - 3.3077115913 * m + .2309699292 * s)
        val green = channel(-1.2684380046 * l + 2.6097574011 * m - .3413193965 * s)
        val blue = channel(-.0041960863 * l - .7034186147 * m + 1.7076147010 * s)
        return (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
    }

    /** OKLCH 色相（0..360）；灰返回 NaN。 */
    private fun hueOf(argb: Int): Float {
        val r = linear(argb ushr 16)
        val g = linear(argb ushr 8)
        val b = linear(argb)
        val l = cbrt(.4122214708 * r + .5363325363 * g + .0514459929 * b)
        val m = cbrt(.2119034982 * r + .6806995451 * g + .1073969566 * b)
        val s = cbrt(.0883024619 * r + .2817188376 * g + .6299787005 * b)
        val x = 1.9779984951 * l - 2.4285922050 * m + .4505937099 * s
        val y = .0259040371 * l + .7827717662 * m - .8086757660 * s
        if (hypot(x, y) < GREY_CHROMA) return Float.NaN
        return ((atan2(y, x) * 180.0 / PI + 360.0) % 360.0).toFloat()
    }

    /** 屏幕上的一个通道（0..255，多出来的高位不看）→ 光的多少（0..1）。 */
    internal fun linear(channel: Int): Double {
        val c = (channel and 0xFF) / 255.0
        return if (c <= .04045) c / 12.92 else ((c + .055) / 1.055).pow(2.4)
    }

    internal fun channel(linear: Double): Int {
        val c = linear.coerceIn(0.0, 1.0)
        return ((if (c <= .0031308) 12.92 * c else 1.055 * c.pow(1 / 2.4) - .055) * 255.0).roundToInt()
    }

    // 相对亮度写成 OKLab 三个立方项的系数：.2126 / .7152 / .0722 乘上换算矩阵的三行。
    private const val Y_L = .2126 * 4.0767416621 - .7152 * 1.2684380046 - .0722 * .0041960863
    private const val Y_M = -.2126 * 3.3077115913 + .7152 * 2.6097574011 - .0722 * .7034186147
    private const val Y_S = .2126 * .2309699292 - .7152 * .3413193965 + .0722 * 1.7076147010
}
