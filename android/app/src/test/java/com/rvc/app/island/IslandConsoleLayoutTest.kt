/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第三波 6c：展开态主次层级、原声保命警示色、≥48dp 收起热区与读屏语义。 */
class IslandConsoleLayoutTest {

    private fun console() = File("src/main/java/com/rvc/app/island/IslandConsole.kt").readText().replace("\r\n", "\n")

    @Test
    fun labelsAndSizesFollowTheHierarchyContract() {
        assertEquals("启动变声", IslandConsoleLayout.mainButtonLabel(false))
        assertEquals("停止变声", IslandConsoleLayout.mainButtonLabel(true))
        assertEquals("原声保命", IslandConsoleLayout.bypassLabel(false))
        assertEquals("恢复变声", IslandConsoleLayout.bypassLabel(true))
        assertTrue(IslandConsoleLayout.bypassStateDescription(true).contains("原声"))
        assertEquals("耳返 开", IslandConsoleLayout.earbackLabel(true))
        assertTrue("主按钮明显大于普通胶囊", IslandConsoleLayout.MAIN_BUTTON_DP >= 56f)
        assertTrue(IslandConsoleLayout.MIN_TOUCH_DP >= 48f)
        for (short in listOf(IslandConsoleLayout.BYPASS_SHORT, IslandConsoleLayout.EARBACK_SHORT)) assertEquals(2, short.length)
    }

    /** T-129：横屏游戏里少挡画面。小米 15 Pro 横屏约 388dp 高，改版前控制台占去六成多。 */
    @Test
    fun theHudIsCompactEnoughForLandscapeGames() {
        val L = IslandConsoleLayout
        assertEquals(132f, L.heightDp(pads = false), 0f)
        assertEquals("装了音效只多一行", L.MIN_TOUCH_DP + L.ROW_GAP_DP, L.heightDp(pads = true) - L.heightDp(pads = false), 0f)
        assertTrue("没有音效时约占横屏高度的三分之一", L.heightDp(pads = false) / 388f <= .35f)
        assertTrue("装了音效也不到一半", L.heightDp(pads = true) / 388f < .5f)
        assertEquals("还没量到真实高度时按同一套数字放", L.heightDp(pads = false), IslandPlacementPolicy.PANEL_HEIGHT_GUESS_DP, 0f)
        for (spacing in listOf(L.PADDING_DP, L.HEADER_TOP_DP, L.ROW_GAP_DP, L.BOTTOM_DP, L.TILE_LABEL_GAP_DP)) {
            assertTrue("留白在刻度上：$spacing", spacing in setOf(2f, 4f, 8f, 12f, 16f, 24f))
        }
        assertTrue("状态块的热区", L.TILE_WIDTH_DP >= 48f && L.MIN_TOUCH_DP >= 48f)
        assertTrue("光晕不出状态块两侧", L.TILE_GLOW_DP <= L.TILE_WIDTH_DP / 2f && L.TILE_GLOW_DP > L.TILE_DISC_DP / 2f)
        assertTrue("最外侧的按钮拖出去以后仍露一半", L.OVERHANG_SIDE_DP == L.PADDING_DP + L.CLOSE_WIDTH_DP / 2f && L.CLOSE_WIDTH_DP <= L.MAIN_BUTTON_DP)
    }

    @Test
    fun mainButtonCollapseAndTogglesAreWiredWithSemantics() {
        val src = console()
        val panel = src.substringAfter("fun IslandConsole(").substringBefore("fun IslandCollapsedCapsule(")
        assertTrue(panel.contains("IslandEngineButton(running = state.engineRunning, live = islandDot(state), stateText = islandStateDescription(state))"))
        assertTrue(panel.contains("onCommand(IslandCommand.ToggleEngine)"))
        assertTrue("收起热区 ≥48dp", panel.contains(".heightIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)") &&
            panel.contains(".width(IslandConsoleLayout.CLOSE_WIDTH_DP.dp)") && IslandConsoleLayout.CLOSE_WIDTH_DP >= IslandConsoleLayout.MIN_TOUCH_DP)
        assertTrue(panel.contains("onClickLabel = \"收起灵动岛\") { onCommand(IslandCommand.SetExpanded(false)) }"))
        assertTrue("原声保命用警示色开关", panel.contains("warning = true,") && panel.contains("onCommand(IslandCommand.ToggleBypass)"))
        assertTrue("看得见的只有两个字，读屏念完整名称", panel.contains("label = IslandConsoleLayout.bypassLabel(state.bypass),") &&
            panel.contains("label = IslandConsoleLayout.earbackLabel(state.earbackEnabled),"))
        assertTrue(panel.contains("onCommand(IslandCommand.SetEarbackEnabled(!state.earbackEnabled))"))
        assertTrue("音色胶囊报告选中态", panel.contains("ActionPill(name, selected = selected, selectable = true)"))
        val button = src.substringAfter("private fun IslandEngineButton(").substringBefore("private fun IslandToggleTile(")
        assertTrue(button.contains("contentDescription = label") && button.contains("stateDescription = stateText"))
        val toggle = src.substringAfter("private fun IslandToggleTile(")
        assertTrue(toggle.contains(".toggleable(value = on, role = Role.Switch"))
        assertTrue(toggle.contains("contentDescription = label") && toggle.contains("stateDescription = stateText"))
        assertTrue("热区 ≥48dp", toggle.contains(".size(width = IslandConsoleLayout.TILE_WIDTH_DP.dp, height = IslandConsoleLayout.MIN_TOUCH_DP.dp)"))
        assertTrue(toggle.contains("if (warning) GlassPalette.IslandDotBypass else GlassPalette.Primary"))
    }

    /** T-129：深色玻璃上铺一层半透明主色会发棕。选中与开启改用描边、圆盘和光，岛上不再有大片同色柔底。 */
    @Test
    fun noBrownSlabsOnTheGlass() {
        val src = console()
        assertFalse(src.contains("ISLAND_WASH_ALPHA"))
        val face = src.substringAfter("private fun PillFace(").substringBefore("\n}\n")
        assertTrue("选中不只靠颜色：多一枚圆点、字重加粗", face.contains("if (selected) Box(") && face.contains("if (selected) FontWeight.SemiBold else FontWeight.Medium"))
        assertTrue(face.contains(".background(GlassPalette.IslandConsolePillBg)"))
        val lamp = src.substringAfter("private val LampDraw:").substringBefore("\n}\n")
        assertTrue("光从盘边开始，不垫在图标底下", lamp.contains("Brush.radialGradient(0f to dark, from to dark, from to lamp.glow, 1f to dark,"))
        val toggle = src.substringAfter("private fun IslandToggleTile(")
        assertFalse("状态块自己不裁切，否则光晕会被切出一道边", toggle.substringBefore("horizontalAlignment = ").contains(".clip("))
    }

    @Test
    fun existingIslandContractsSurviveTheRestyle() {
        val src = console()
        assertTrue(src.contains("liveRegion = LiveRegionMode.Polite"))
        assertFalse(src.contains("statusText"))
        assertTrue(src.contains("val loadedEffects = soundSlots.filterNotNull()"))
        assertTrue("没装音效时整行不出现", src.contains("if (loadedEffects.isNotEmpty()) Row("))
        assertFalse("也不摆提示去挡画面", src.contains("音效板"))
        assertFalse(src.contains("Color(0x"))
        assertFalse("颜色全部来自 GlassPalette", Regex("Color\\.(White|Black)\\b").containsMatchIn(src))
        for (banned in listOf("RenderEffect", "Haze", ".blur(", "FLAG_BLUR_BEHIND", ".statusBarsPadding()")) {
            assertFalse("灵动岛禁止 $banned", src.contains(banned))
        }
    }
}
