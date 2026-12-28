/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ui.design.WhaleDynamicPalettePolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 背景照片只磨柔一次：算法本身对不对，以及照片要往页面底色淡多少，字才看得清。 */
class BackdropPolicyTest {

    private fun grey(level: Int) = (0xFF shl 24) or (level shl 16) or (level shl 8) or level
    private fun level(pixel: Int) = pixel and 0xFF

    @Test fun aFlatPictureStaysExactlyTheSame() {
        val sky = IntArray(20 * 9) { (0xFF shl 24) or 0x3A7BC4 }
        assertArrayEquals("没有起伏的地方磨不出别的颜色，边上也不发黑", sky, BackdropPolicy.soften(sky, 20, 9))
    }

    /** 一刀切的黑白边变成一段平顺的过渡，离边远的地方不受影响；横着竖着一样。 */
    @Test fun aHardEdgeBecomesASmoothRamp() {
        val side = 24
        val upright = IntArray(side * side) { grey(if (it % side < side / 2) 0 else 255) }
        val lying = IntArray(side * side) { grey(if (it / side < side / 2) 0 else 255) }
        val across = BackdropPolicy.soften(upright, side, side).let { soft -> List(side) { level(soft[7 * side + it]) } }
        val down = BackdropPolicy.soften(lying, side, side).let { soft -> List(side) { level(soft[it * side + 7]) } }
        assertEquals("横竖两个方向一样柔", across, down)
        assertEquals("一路变亮，没有来回", across.sorted(), across)
        assertTrue("中间真的有过渡：$across", across.count { it in 1..254 } in 6..10)
        val reach = BackdropPolicy.RADIUS * BackdropPolicy.PASSES
        assertTrue("远处原样", across.take(side / 2 - reach).all { it == 0 } && across.takeLast(side / 2 - reach).all { it == 255 })
        assertEquals("原图没有被改动", 255, level(upright[side - 1]))
    }

    /** 细密的花纹磨平成它的平均色，磨完不会整体变亮或变暗。 */
    @Test fun fineTextureMeltsIntoItsAverage() {
        val side = 32
        val checks = IntArray(side * side) { grey(if ((it % side + it / side) % 2 == 0) 40 else 200) }
        val soft = BackdropPolicy.soften(checks, side, side)
        val inside = soft.filterIndexed { i, _ -> i % side in 4 until side - 4 && i / side in 4 until side - 4 }.map(::level)
        assertTrue("剩下的起伏不到十级：${inside.max() - inside.min()}", inside.max() - inside.min() < 10)
        assertEquals(checks.map(::level).average(), soft.map(::level).average(), 1.5)
    }

    @Test fun oddShapesDoNotCrash() {
        for ((w, h) in listOf(1 to 1, 1 to 7, 7 to 1, 2 to 3)) assertEquals(w * h, BackdropPolicy.soften(IntArray(w * h) { grey(it * 9) }, w, h).size)
    }

    @Test fun picturesAreShrunkButNeverEnlarged() {
        assertEquals("竖屏照片短边到 160", 160 to 347, BackdropPolicy.softSize(1080, 2340))
        assertEquals("横图也按短边", 284 to 160, BackdropPolicy.softSize(320, 180))
        assertEquals("本来就小的不放大", 90 to 60, BackdropPolicy.softSize(90, 60))
        assertEquals("再扁也至少一个像素", 1 to 1, BackdropPolicy.softSize(0, 0))
        assertEquals(listOf(1, 1, 2, 4), listOf(1080, 1600, 1601, 4000).map { BackdropPolicy.sharpSample(it, 900) })
    }

    @Test fun theDarkestAndLightestAreFound() {
        val sea = intArrayOf(0x2060A0, 0xF0E8D0, 0x080C14, 0x90A0B0)
        assertEquals("补满不透明度", PhotoTones((0xFF shl 24) or 0x080C14, (0xFF shl 24) or 0xF0E8D0), BackdropPolicy.tones(sea))
        assertEquals("人眼看绿比蓝亮", PhotoTones((0xFF shl 24) or 0x0000FF, (0xFF shl 24) or 0x00FF00), BackdropPolicy.tones(intArrayOf(0x00FF00, 0x0000FF)))
    }

    /** 淡化的下限刚好够用：在这个浓度上字读得清，再少 1% 就不行；本来就合适的照片一点都不淡。 */
    @Test fun thePhotoFadesNoMoreThanTheTextNeeds() {
        val day = 0xFF111521.toInt() to 0xFFF6F2EE.toInt()
        val night = 0xFFF3F5FA.toInt() to 0xFF0A0D16.toInt()
        fun worst(theme: Pair<Int, Int>, tones: PhotoTones, veil: Float) = listOf(tones.darkest, tones.lightest).minOf {
            WhaleDynamicPalettePolicy.contrastRatio(theme.first, WhaleDynamicPalettePolicy.blendArgb(it, theme.second, veil))
        }
        for (theme in listOf(day, night)) for (tones in listOf(PhotoTones(grey(0), grey(255)), PhotoTones(grey(30), grey(90)), PhotoTones(grey(120), grey(235)))) {
            val floor = BackdropPolicy.veilFloor(theme.first, theme.second, tones)
            assertTrue("$tones 淡到 $floor 时还是看不清", worst(theme, tones, floor) >= WhaleDynamicPalettePolicy.TEXT_CONTRAST)
            assertTrue("照片还看得见：$floor", floor <= .62f)
            if (floor > 0f) assertTrue("$tones 淡多了", worst(theme, tones, floor - .01f) < WhaleDynamicPalettePolicy.TEXT_CONTRAST + .06)
        }
        assertEquals("亮照片配浅色主题", 0f, BackdropPolicy.veilFloor(day.first, day.second, PhotoTones(grey(170), grey(250))), 0f)
        assertEquals("暗照片配深色主题", 0f, BackdropPolicy.veilFloor(night.first, night.second, PhotoTones(grey(5), grey(80))), 0f)
    }
}
