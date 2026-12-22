/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-120：全站只有一种滑杆——跟随强调色的细槽，不再混进系统默认的粗蓝条。 */
class WhaleSliderTest {

    private val root = File("src/main/java/com/rvc/app")
    private fun src(rel: String) = File(root, rel).readText().replace("\r\n", "\n")
    private fun String.occurrences(part: String): Int = split(part).size - 1
    private fun sources(): Map<String, String> = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText().replace("\r\n", "\n") }

    @Test fun oneSliderForTheWholeApp() {
        val all = sources()
        val foreign = all.filterValues { Regex("import [\\w.]+\\.Slider\\b").containsMatchIn(it) || Regex("(?<!\\w)Slider\\(").containsMatchIn(it) }.keys
        assertTrue("组件库自带的滑杆不跟随强调色：$foreign", foreign.isEmpty())
        val uses = all.mapValues { (_, text) -> text.occurrences("WhaleSlider(") }.filterValues { it > 0 }
        assertEquals(
            "环境音 / 伴奏音量、音色参数四根、机架模块、照片压暗都是同一根",
            mapOf("AudioExperiencePanel.kt" to 2, "GlassModelLibrary.kt" to 4, "GlassRackScreen.kt" to 1, "GlassSettingsScreen.kt" to 1, "WhaleSlider.kt" to 1),
            uses,
        )
        // 自己画的可拖控件只剩这一根与总线首页的三联滑杆。
        assertEquals(setOf("BusHomeCards.kt", "WhaleSlider.kt"), all.filterValues { it.contains("detectHorizontalDragGestures(") }.keys)
        assertEquals("两处的空槽同一个颜色", setOf("BusHomeCards.kt", "GlassPalette.kt", "GlassRackScreen.kt", "WhaleSlider.kt"), all.filterValues { it.contains("sliderGroove()") }.keys)
    }

    @Test fun sliderFollowsTheAccentAndNeverStealsTheScroll() {
        val slider = src("WhaleSlider.kt").substringAfter("internal fun WhaleSlider(").substringBefore("\n}\n")
        assertTrue("填充与圆钮的环都是当前强调色", slider.contains("val mark = if (enabled) GlassPalette.Primary else GlassPalette.Ink3"))
        assertFalse("不写死颜色", slider.contains("Color("))
        assertTrue("只认左右拖动，竖着滑仍是滚动页面", slider.contains("detectHorizontalDragGestures(") && !slider.contains("detectDragGestures("))
        assertTrue("同一格不重复写", slider.contains("if (next == sent) return"))
        assertTrue("量程或步进变了就换新的手势，不拿旧量程算数", slider.occurrences(".pointerInput(min, max, step, rtl)") == 2)
        val draw = slider.substring(slider.indexOf("RackGeometry.SLIDER_THUMB_PAD_DP.dp.toPx()"))
        assertTrue("圆钮的缩放只在绘制阶段读，拖动时不重组", slider.occurrences("grow.value") == 1 && draw.contains("grow.value"))
        assertTrue("减弱动效时不缩放动画", slider.contains("if (LocalGlassReduceMotion.current) snap() else tween("))
        assertTrue("4dp 圆头细槽", slider.contains("val line = 4.dp.toPx()") && slider.contains("StrokeCap.Round"))
    }

    @Test fun fillStartsAtZeroOnlyWhenTheRangeCrossesIt() {
        assertEquals("均衡 ±12 dB 从正中往两边", .5f, RackSliderMath.origin(-12f, 12f), 1e-6f)
        assertEquals(.25f, RackSliderMath.origin(-5f, 15f), 1e-6f)
        for ((min, max) in listOf(0f to 1f, 20f to 300f, -60f to 0f, -50f to -10f)) {
            assertEquals("$min..$max 从最左边画起", 0f, RackSliderMath.origin(min, max), 0f)
        }
    }

    @Test fun screenReaderCanCrossEveryRangeInAFewSwipes() {
        assertEquals("音调一次一个半音", 23, RackSliderMath.spokenSteps(-12f, 12f, 1f))
        assertEquals("压缩比一次 0.5", 17, RackSliderMath.spokenSteps(1f, 10f, .5f))
        assertEquals("环境音一次 1%", 24, RackSliderMath.spokenSteps(0f, .25f, .01f))
        assertEquals("音量 1% 一格要划一百次，改由系统按 5% 一档走", 0, RackSliderMath.spokenSteps(0f, 1f, .01f))
        assertEquals(0, RackSliderMath.spokenSteps(0f, 1f, 0f))
        // 圆钮滑到两头时边缘正好对齐卡片文字，中间每一格都能点到。
        val pad = RackGeometry.SLIDER_THUMB_PAD_DP
        assertEquals(0f, RackSliderMath.valueAt(pad, 296f, pad, 0f, 1f) ?: -1f, 1e-6f)
        assertEquals(1f, RackSliderMath.valueAt(296f - pad, 296f, pad, 0f, 1f) ?: -1f, 1e-6f)
        assertEquals(26, (0..296).map { RackSliderMath.snap(RackSliderMath.valueAt(it.toFloat(), 296f, pad, 0f, .25f) ?: -1f, 0f, .25f, .01f) }.toSet().size)
    }
}
