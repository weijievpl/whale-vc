/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第四波 8c：机架 / 音频面板 / 设置页迁移新令牌与 WhaleGlyphs，清理底栏与背景的剩余死代码。 */
class RackSettingsTokensCleanupTest {

    private val root = File("src/main/java/com/rvc/app")
    private fun source(rel: String) = File(root, rel).readText().replace("\r\n", "\n")

    @Test
    fun rackPanelAndSettingsUseOnlyTheTypeAndRadiusScales() {
        for (file in listOf("GlassRackScreen.kt", "AudioExperiencePanel.kt", "GlassSettingsScreen.kt")) {
            val src = source(file)
            assertFalse("$file 不再写字号字面量", Regex("fontSize\\s*=\\s*(if \\([^)]*\\) )?\\d").containsMatchIn(src))
            assertFalse("$file 不再有 .5sp 半档", Regex("\\b\\d+\\.5f?\\.sp\\b").containsMatchIn(src))
            assertFalse("$file 圆角只走 4 级令牌", Regex("RoundedCornerShape\\(\\d").containsMatchIn(src))
            assertTrue(src.contains("fontSize = WhaleType."))
        }
        val switch = source("GlassRackScreen.kt").substringAfter("fun GlassSwitch(").substringBefore("private fun RackChain(")
        assertTrue("开关轨道走胶囊档", switch.contains("val pill = WhaleRadius.Pill"))
    }

    @Test
    fun settingsDisclosureRowsUseVectorChevrons() {
        val settings = source("GlassSettingsScreen.kt")
        val literals = Regex("\"(?:[^\"\\\\]|\\\\.)*\"").findAll(settings).map { it.value }.toList()
        for (glyph in listOf("⌄", "›", "‹", "✓", "▶", "■", "⋯")) {
            assertFalse("设置页字符串里不得再用 $glyph", literals.any { it.contains(glyph) })
        }
        assertTrue(settings.contains("WhaleGlyphIcon(if (developerSourceOpen) WhaleGlyph.EXPAND else WhaleGlyph.FORWARD"))
        // 其余折叠头用分组列表的行，箭头由它来画。
        assertTrue(settings.contains("expanded = advancedEngineOpen,"))
        assertTrue(source("WhaleGroup.kt").substringAfter("internal fun WhaleRow(").contains("if (expanded == true) WhaleGlyphIcon(WhaleGlyph.EXPAND"))
    }

    @Test
    fun leftoverShellAndBackdropDeadCodeIsGone() {
        val shell = source("GlassAppShell.kt")
        assertFalse(shell.contains("GlassBottomTabs"))
        assertFalse(shell.contains("fun GlassPageRise("))
        assertTrue("现役底栏仍在", shell.contains("WhaleSlidingBottomBar("))
        val widgets = source("GlassWidgets.kt")
        for (dead in listOf("fun AuroraBackground(", "fun AppAmbientGlow(", "fun FrostGrain(", "fun EngGridBackdrop(",
            "fun StatusDot(", "fun GlassChip(", "fun GlobalEnginePill(", "glassTabsMaterial")) {
            assertFalse("GlassWidgets 死代码 $dead 已删除", widgets.contains(dead))
        }
        val backdrop = source("GlassBackdrop.kt")
        assertFalse("红线 API 的定义本身也已删除", backdrop.contains("fun Modifier.fadeVerticalEdges("))
        for (dead in listOf("fun Modifier.fadeTopEdge(", "fun Modifier.fadeBottomEdge(", "fun Modifier.glassSmall(", "CoverScrim", "CoverTextPrimary")) {
            assertFalse(backdrop.contains(dead))
        }
        assertTrue("雾面背景仍在", backdrop.contains("fun Modifier.frostFogBackground()"))
        assertFalse(source("ui/liquid/WhaleLiquidGlass.kt").contains("whaleLiquidLens"))
    }
}
