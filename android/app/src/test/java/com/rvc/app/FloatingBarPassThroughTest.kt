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

/** 镂空悬浮底栏：页面贯通到底、无 BottomScrim、各页末尾留白与浮条避让统一。 */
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
    }

    @Test fun theFloatingBarStepsAsideWhileTheKeyboardIsUp() {
        val g = FloatingBarGeometry
        assertTrue("没有键盘", g.dockVisible(0, 63))
        assertTrue("键盘完全收到手势条以下才算收起", g.dockVisible(63, 63))
        assertFalse("刚开始往上升就让开", g.dockVisible(64, 63))
        assertFalse(g.dockVisible(900, 63))
        assertFalse("没有手势条的手机", g.dockVisible(900, 0))
    }

    /** T-120 老板真机反馈：胶囊微透，能隐约看见背后穿过的卡片与背景色；胶囊以外什么底色都不画。 */
    @Test
    fun capsuleIsFaintlySeeThroughAndNothingIsPaintedAroundIt() {
        for (light in listOf(true, false)) assertTrue("微透：既不是实底，也不会让背后的字和标签打架", g.capsuleAlpha(light) in .85f..0.94f)
        val shell = source("GlassAppShell.kt")
        val holder = shell.substringAfter("// 【镂空悬浮底栏】这一层只负责把胶囊摆到位").substringBefore("WhaleSlidingBottomBar(\n").substringAfter("Box(\n")
        assertTrue(holder.contains(".align(Alignment.BottomCenter)") && holder.contains(".navigationBarsPadding()"))
        for (paint in listOf("background(", "drawWithCache", "drawCached", "drawBehind", "drawWithContent", "Brush", "border(", ".shadow(", "Shadow(", "Edge")) {
            assertFalse("胶囊外面不得再铺一块底色或收边带：$paint", holder.contains(paint))
        }
        for (gone in listOf("floatingBarEdge", "EDGE_FADE")) for (file in listOf("GlassAppShell.kt", "GlassPalette.kt", "FloatingBarGeometry.kt")) {
            assertFalse("$file 里不再留着收边带的代码：$gone", source(file).contains(gone))
        }
    }

    @Test
    fun shellPassesPagesThroughWithoutScrim() {
        val shell = source("GlassAppShell.kt")
        assertFalse("不再铺底部渐变洗白挡板", shell.contains("BottomScrim"))
        assertFalse("GlassBackdrop 里也不再保留定义", source("GlassBackdrop.kt").contains("BottomScrim"))
        assertFalse("页面容器不再在底栏上方提前裁切", shell.contains(".padding(bottom = GlassBottomNavGeometry.BarHeight"))
        // T-121：键盘升降时高度逐帧在变，所以抬高量放进 PaddingValues，在测量阶段才读；算法还是同一个 imeLiftDp。
        assertTrue(shell.contains("Modifier.fillMaxSize().clipToBounds()\n                .padding(imeLift),"))
        assertTrue(shell.substringAfter("private class ImeLiftPadding(").substringBefore("\n}\n").substringAfter("override fun calculateBottomPadding()")
            .contains("FloatingBarGeometry.imeLiftDp(ime.getBottom(this).toDp().value, navigation.getBottom(this).toDp().value).dp"))
        assertTrue(shell.contains("PaddingValues(top = safeTop + 6.dp, bottom = FloatingBarGeometry.contentBottomDp(navBottom.value).dp)"))
        assertTrue("底栏高度与间距同源", shell.contains("val BarHeight: Dp = FloatingBarGeometry.BAR_HEIGHT_DP.dp") &&
            shell.contains("bottom = FloatingBarGeometry.BAR_BOTTOM_GAP_DP.dp)"))
        for (banned in listOf("RenderEffect", ".blur(", "Haze", "layerBackdrop", ".fadeVerticalEdges(")) {
            assertFalse("Shell 禁止 $banned", shell.contains(banned))
        }
    }

    @Test
    fun allFourPagesReserveTheSameEndPadding() {
        // 总线（含横屏双栏）/ 机架（两段同一滚动列）/ 设置：滚动列整体套用 Shell 的 contentPadding。
        for (file in listOf("GlassBusScreen.kt", "GlassRackScreen.kt", "GlassSettingsScreen.kt")) {
            val src = source(file)
            // T-119：滚动状态提到了外面（总线页失败时回顶部，巡检时滚到底）；仍是同一条滚动列。
            val scroll = src.indexOf(".verticalScroll(pageScroll)")
            assertTrue("$file 有滚动列", scroll >= 0)
            assertTrue("$file 滚动列末尾套用统一留白", src.indexOf(".padding(contentPadding)", scroll) in scroll..scroll + 120)
        }
        val library = source("GlassRealModelScreen.kt")
        assertTrue(library.contains("val barClearanceDp = contentPadding.calculateBottomPadding().value"))
        assertTrue(library.contains("bottom = ModelLibraryGeometry.gridBottomPaddingDp(miniBarVisible, barClearanceDp).dp"))
        assertFalse("浮条不再贴着页面底边（会钻到胶囊下面）", library.contains(".padding(bottom = ModelLibraryGeometry.MINI_BAR_GAP_DP.dp)"))
        val bar = File(root, "ui/liquid/WhaleSlidingBottomBar.kt").readText()
        assertTrue(bar.contains("val barShape = RoundedCornerShape(32.dp)"))
        val shadow = bar.indexOf(".materialShadow(14.dp, barShape, ")
        assertTrue("轻阴影画在裁切之外", shadow >= 0 && shadow < bar.indexOf(".clip(barShape)", shadow))
        val fill = source("GlassPalette.kt").substringAfter("private fun capsuleTop(): Color").substringBefore("fun liquidCapsuleRimBrush()")
        assertTrue("上下两端都用同一个不透明度", fill.contains("listOf(capsuleTop().copy(alpha = alpha), Surface.copy(alpha = alpha))"))
        assertFalse(fill.contains("Color(0x"))
        assertTrue("三套材质共用同一层微透底与描边", bar.contains(".background(GlassPalette.liquidCapsuleBaseBrush())") && bar.contains(".border(1.dp, GlassPalette.liquidCapsuleRimBrush(),"))
    }
}
