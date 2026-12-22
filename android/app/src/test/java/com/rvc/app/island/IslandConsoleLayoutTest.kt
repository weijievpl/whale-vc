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
    }

    @Test
    fun mainButtonCollapseAndTogglesAreWiredWithSemantics() {
        val src = console()
        val panel = src.substringAfter("fun IslandConsole(").substringBefore("fun IslandCollapsedCapsule(")
        assertTrue(panel.contains("IslandEngineButton(running = state.engineRunning, stateText = islandStateDescription(state))"))
        assertTrue(panel.contains("onCommand(IslandCommand.ToggleEngine)"))
        assertTrue("收起热区 ≥48dp", panel.contains(".heightIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)") &&
            panel.contains(".width(IslandConsoleLayout.CLOSE_WIDTH_DP.dp)") && IslandConsoleLayout.CLOSE_WIDTH_DP >= IslandConsoleLayout.MIN_TOUCH_DP)
        assertTrue(panel.contains("onClickLabel = \"收起灵动岛\") { onCommand(IslandCommand.SetExpanded(false)) }"))
        assertTrue("原声保命用警示色开关", panel.contains("warning = true,") && panel.contains("onCommand(IslandCommand.ToggleBypass)"))
        assertTrue(panel.contains("onCommand(IslandCommand.SetEarbackEnabled(!state.earbackEnabled))"))
        assertTrue("音色胶囊报告选中态", panel.contains("ActionPill(name, selected = selected, selectable = true)"))
        val button = src.substringAfter("private fun IslandEngineButton(").substringBefore("private fun IslandTogglePill(")
        assertTrue(button.contains("contentDescription = label") && button.contains("stateDescription = stateText"))
        val toggle = src.substringAfter("private fun IslandTogglePill(")
        assertTrue(toggle.contains(".toggleable(value = on, role = Role.Switch"))
        assertTrue(toggle.contains("if (warning) GlassPalette.IslandDotBypass else GlassPalette.Primary"))
    }

    @Test
    fun existingIslandContractsSurviveTheRestyle() {
        val src = console()
        assertTrue(src.contains("liveRegion = LiveRegionMode.Polite"))
        assertFalse(src.contains("statusText"))
        assertTrue(src.contains("val loadedEffects = soundSlots.filterNotNull()"))
        assertTrue(src.contains("if (loadedEffects.isEmpty())"))
        assertFalse(src.contains("Color(0x"))
        assertFalse("颜色全部来自 GlassPalette", Regex("Color\\.(White|Black)\\b").containsMatchIn(src))
        for (banned in listOf("RenderEffect", "Haze", ".blur(", "FLAG_BLUR_BEHIND", ".statusBarsPadding()")) {
            assertFalse("灵动岛禁止 $banned", src.contains(banned))
        }
    }
}
