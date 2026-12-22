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

/** 镂空悬浮底栏：页面贯通到底、无 BottomScrim、五页末尾留白与浮条避让统一。 */
class FloatingBarPassThroughTest {

    private val root = File("src/main/java/com/rvc/app")
    private fun source(rel: String) = File(root, rel).readText().replace("\r\n", "\n")
    private val g = FloatingBarGeometry

    @Test
    fun lastItemAndFloatingBarsAlwaysClearTheCapsule() {
        for (nav in listOf(0f, 16f, 24f, 48f)) {
            val barTop = g.barTopDp(nav)
            assertEquals(nav + g.BAR_BOTTOM_GAP_DP + g.BAR_HEIGHT_DP, barTop, 0f)
            val content = g.contentBottomDp(nav)
            assertTrue("最后一项落在胶囊上方并留安全余量", content >= barTop + 16f)
            val floating = g.floatingBottomDp(content)
            assertTrue("浮条底边在胶囊顶边之上", floating > barTop)
            assertEquals(barTop + g.FLOATING_GAP_DP, floating, 1e-4f)
            val grid = ModelLibraryGeometry.gridBottomPaddingDp(miniBarVisible = true, baseBottomDp = content)
            assertTrue("迷你条可见时网格末尾越过迷你条顶边", grid >= floating + ModelLibraryGeometry.MINI_BAR_HEIGHT_DP)
        }
        assertEquals("异常 inset 按 0 处理", g.barTopDp(0f), g.barTopDp(Float.NaN), 0f)
        assertEquals(g.barTopDp(0f), g.barTopDp(-5f), 0f)
    }

    @Test
    fun keyboardLiftsOnlyTheExcessOverTheNavigationBar() {
        assertEquals("无键盘时页面贯通到底", 0f, g.imeLiftDp(0f, 24f), 0f)
        assertEquals("键盘低于手势条时不抬高", 0f, g.imeLiftDp(10f, 24f), 0f)
        assertEquals(276f, g.imeLiftDp(300f, 24f), 0f)
        assertEquals(0f, g.imeLiftDp(Float.NaN, 24f), 0f)
        assertTrue("胶囊底色足够不透明，内容穿过时压得住图标", g.CAPSULE_SURFACE_ALPHA >= 0.9f)
    }

    @Test
    fun shellPassesPagesThroughWithoutScrim() {
        val shell = source("GlassAppShell.kt")
        assertFalse("不再铺底部渐变洗白挡板", shell.contains("BottomScrim"))
        assertFalse("GlassBackdrop 里也不再保留定义", source("GlassBackdrop.kt").contains("BottomScrim"))
        assertFalse("页面容器不再在底栏上方提前裁切", shell.contains(".padding(bottom = GlassBottomNavGeometry.BarHeight"))
        assertTrue(shell.contains(".padding(bottom = FloatingBarGeometry.imeLiftDp(imeBottom.value, navBottom.value).dp)"))
        assertTrue(shell.contains("PaddingValues(top = safeTop + 6.dp, bottom = FloatingBarGeometry.contentBottomDp(navBottom.value).dp)"))
        assertTrue("底栏高度与间距同源", shell.contains("val BarHeight: Dp = FloatingBarGeometry.BAR_HEIGHT_DP.dp") &&
            shell.contains("bottom = FloatingBarGeometry.BAR_BOTTOM_GAP_DP.dp)"))
        for (banned in listOf("RenderEffect", ".blur(", "Haze", "layerBackdrop", ".fadeVerticalEdges(")) {
            assertFalse("Shell 禁止 $banned", shell.contains(banned))
        }
    }

    @Test
    fun allFivePagesReserveTheSameEndPadding() {
        // 总线（含横屏双栏）/ 机架（两段同一滚动列）/ 设置：滚动列整体套用 Shell 的 contentPadding。
        for (file in listOf("GlassBusScreen.kt", "GlassRackScreen.kt", "GlassSettingsScreen.kt")) {
            val src = source(file)
            val scroll = if (file == "GlassBusScreen.kt") {
                assertTrue(src.contains("val pageScroll = rememberScrollState()"))
                assertTrue("启动失败要能看见恢复卡", src.contains("if (startFailure != null) pageScroll.scrollTo(0)"))
                src.indexOf(".verticalScroll(pageScroll)")
            } else {
                src.indexOf(".verticalScroll(rememberScrollState())")
            }
            assertTrue("$file 有滚动列", scroll >= 0)
            assertTrue("$file 滚动列末尾套用统一留白", src.indexOf(".padding(contentPadding)", scroll) in scroll..scroll + 120)
        }
        val workshop = source("GlassOfflineConvert.kt").substringAfter("internal fun GlassOfflineWorkshop(")
        val frame = workshop.indexOf("Modifier.fillMaxSize().padding(contentPadding)")
        val body = workshop.indexOf(".weight(1f).verticalScroll(rememberScrollState())")
        val cta = workshop.indexOf("// 底部主按钮（选文件 / 取消）")
        assertTrue("工坊按钮固定在滚动区域外、悬浮栏安全区内", frame >= 0 && body > frame && cta > body)
        val shell = source("GlassAppShell.kt")
        assertEquals("五页统一接收安全区", 5, Regex(Regex.escape("contentPadding = pagePadding,")).findAll(shell).count())
        val library = source("GlassRealModelScreen.kt")
        assertTrue(library.contains("val barClearanceDp = contentPadding.calculateBottomPadding().value"))
        assertTrue(library.contains("bottom = ModelLibraryGeometry.gridBottomPaddingDp(miniBarVisible, barClearanceDp).dp"))
        assertFalse("浮条不再贴着页面底边（会钻到胶囊下面）", library.contains(".padding(bottom = ModelLibraryGeometry.MINI_BAR_GAP_DP.dp)"))
        val bar = File(root, "ui/liquid/WhaleSlidingBottomBar.kt").readText()
        val shadow = bar.indexOf(".shadow(14.dp, RoundedCornerShape(32.dp)")
        assertTrue("轻阴影画在裁切之外", shadow >= 0 && shadow < bar.indexOf(".clip(RoundedCornerShape(32.dp))", shadow))
        val palette = source("GlassPalette.kt").substringAfter("fun liquidCapsuleBaseBrush(): Brush").substringBefore("fun floatingBarShadow()")
        assertEquals("浅 / 深色两端都用统一的不透明度", 4, Regex(Regex.escape("alpha = FloatingBarGeometry.CAPSULE_SURFACE_ALPHA")).findAll(palette).count())
        assertFalse(palette.contains("Color(0x"))
    }
}
