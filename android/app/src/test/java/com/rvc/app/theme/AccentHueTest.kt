/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.theme

import com.rvc.app.RackSliderMath
import com.rvc.app.ThemeAccentResolver
import com.rvc.app.ui.design.WhaleDynamicPalettePolicy as Policy
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-129：强调色渐变条。拖到任何位置都看得清字，选过的颜色找得回自己的位置，旧版本存下的颜色照常可用。 */
class AccentHueTest {

    private val band = (0..AccentHue.SLOTS).map { AccentHue.argbAt(it * AccentHue.STEP) }
    private fun channels(argb: Int) = listOf((argb ushr 16) and 0xFF, (argb ushr 8) and 0xFF, argb and 0xFF)

    /** 亮度窗口就是对比度的保证：白色大字 ≥ 3:1、深色小字 ≥ 4.5:1，每一格都算一遍。 */
    @Test fun everyPositionStaysInsideTheReadableWindow() {
        band.forEachIndexed { slot, argb ->
            val light = Policy.relativeLuminance(argb)
            assertTrue("第 $slot 格亮度 $light", light in 0.240..0.295)
            assertEquals("第 $slot 格不透明", 0xFF, argb ushr 24)
            assertTrue("第 $slot 格白色大字", Policy.contrastRatio(-1, argb) >= Policy.LARGE_TEXT_CONTRAST)
            assertTrue("第 $slot 格深色小字", Policy.contrastRatio(Policy.bestOnColorArgb(argb), argb) >= Policy.TEXT_CONTRAST)
        }
    }

    @Test fun neitherWashedOutNorNeon() {
        band.forEachIndexed { slot, argb ->
            val (top, low) = channels(argb).let { it.max() to it.min() }
            assertTrue("第 $slot 格偏灰：${channels(argb)}", (top - low) / top.toFloat() >= .5f)
            assertTrue("第 $slot 格刺眼：${channels(argb)}", top <= 248)
        }
    }

    /** 从左到右正好一圈色相，一路往前不回头；相邻两格接得上，没有色阶断层。 */
    @Test fun draggingGoesOnceAroundTheWheelWithoutSeams() {
        val degrees = band.map(AccentHue::degreesOf)
        assertEquals("左端是正红", 0, degrees.first())
        assertEquals("右端是玫红，和左端不重色，选了哪头就停在哪头", 350, degrees.last())
        assertTrue("$degrees", degrees.zipWithNext().all { (a, b) -> b >= a && b - a <= 8 })
        band.zipWithNext().forEachIndexed { slot, (a, b) ->
            val jump = channels(a).zip(channels(b)).maxOf { (x, y) -> abs(x - y) }
            assertTrue("第 $slot 格到下一格跳了 $jump", jump <= 16)
        }
        assertEquals("每一格都是不同的颜色", band.size, band.toSet().size)
    }

    /** 选中、存下、下次打开：圆钮回到原来那一格，和滑杆吸附出来的位置是同一个数。 */
    @Test fun aPickedColourFindsItsOwnPlaceAgain() {
        band.forEachIndexed { slot, argb ->
            val place = AccentHue.positionOf(argb)
            assertEquals("第 $slot 格", slot, AccentHue.slotOf(place))
            assertEquals(RackSliderMath.snap(slot * AccentHue.STEP, 0f, 1f, AccentHue.STEP), place, 0f)
        }
    }

    /** 老用户存的是六颗圆点的颜色：名字不变，圆钮停在同名的那一段上。 */
    @Test fun theSixOldColoursKeepTheirNames() {
        val old = mapOf(0xFFFF5A3C to "朱橙", 0xFF5B8CFF to "海蓝", 0xFF2FD3A6 to "薄荷", 0xFFD56BFF to "紫藤", 0xFFFFB020 to "琥珀", 0xFFE84C88 to "玫瑰")
        for ((value, name) in old) {
            val argb = value.toInt()
            assertEquals(name, AccentHue.nameOf(argb))
            assertEquals("圆钮正下方也叫$name", name, AccentHue.nameOf(AccentHue.argbAt(AccentHue.positionOf(argb))))
        }
        assertEquals("海蓝 · 色相 222°", AccentHue.describe(0xFF5B8CFF.toInt()))
        assertEquals("默认珊瑚也在色带上有位置", "珊瑚", AccentHue.nameOf(ThemeAccentResolver.DEFAULT_PRIMARY_ARGB))
        assertEquals("珊瑚", AccentHue.nameOf(AccentHue.argbAt(AccentHue.positionOf(ThemeAccentResolver.DEFAULT_PRIMARY_ARGB))))
    }

    @Test fun everyNameIsReachable() {
        val lengths = band.mapNotNull(AccentHue::nameOf).groupingBy { it }.eachCount()
        assertEquals("十七个色名都拖得到", 17, lengths.size)
        assertTrue("没有一闪而过的名字：$lengths", lengths.values.all { it >= 3 })
    }

    @Test fun oddInputsHaveASensiblePlace() {
        val coral = AccentHue.positionOf(ThemeAccentResolver.DEFAULT_PRIMARY_ARGB)
        for (grey in listOf(0xFF808080, 0xFFFFFFFF, 0xFF000000)) {
            assertNull("灰没有色名", AccentHue.nameOf(grey.toInt()))
            assertEquals("自选", AccentHue.describe(grey.toInt()))
            assertEquals("停在珊瑚那里", coral, AccentHue.positionOf(grey.toInt()), 2 * AccentHue.STEP)
        }
        assertEquals(band.first(), AccentHue.argbAt(-1f))
        assertEquals(band.last(), AccentHue.argbAt(2f))
        assertEquals(band.first(), AccentHue.argbAt(Float.NaN))
        // 350°～360° 的窄缝：停到更近的那一头，不会算出界外的位置。
        for (green in 0x00..0x60 step 4) for (blue in 0x00..0x90 step 4) {
            assertTrue(AccentHue.positionOf((0xFF shl 24) or (0xEB shl 16) or (green shl 8) or blue) in 0f..1f)
        }
    }
}
