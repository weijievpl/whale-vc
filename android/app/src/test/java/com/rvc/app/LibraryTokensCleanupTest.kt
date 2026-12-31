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

/** 第四波 8b：音色库迁移新令牌与 WhaleGlyphs、「角色模型 / 全音域」标签、清理旧版模型页死代码。 */
class LibraryTokensCleanupTest {

    private val root = File("src/main/java/com/rvc/app")
    private fun source(rel: String) = File(root, rel).readText().replace("\r\n", "\n")

    private data class Item(val id: String, val tags: Set<String>)

    @Test
    fun catalogTagsForCharacterModelAndFullRangeAreRecognised() {
        assertEquals(RoleTags.CHARACTER, RoleTags.normalize("角色模型"))
        assertEquals(RoleTags.FULL_RANGE, RoleTags.normalize("全音域"))
        assertEquals(RoleTags.FULL_RANGE, RoleTags.normalize("Full Range"))
        assertEquals(setOf(RoleTags.FEMALE, RoleTags.FULL_RANGE), RoleTags.normalizeAll(listOf("女声", "全音域模型", "全音域")))
        val items = listOf(Item("a", setOf("全音域")), Item("b", setOf("角色模型")), Item("c", emptySet()))
        fun run(filter: LibraryFilter) = ModelLibraryFilter.apply(items, filter, "", { it.id }, { it.tags }, { null }).map { it.id }
        assertEquals(listOf("a"), run(LibraryFilter.FULL_RANGE))
        assertEquals(listOf("b"), run(LibraryFilter.CHARACTER))
    }

    @Test
    fun fullRangeIsAnEditableTagAndAFilterChipBeforeRecent() {
        assertEquals(listOf(RoleTags.MALE, RoleTags.FEMALE, RoleTags.CHARACTER, RoleTags.FULL_RANGE), RoleTags.EDITABLE)
        val order = LibraryFilter.entries
        assertEquals(order.indexOf(LibraryFilter.CHARACTER) + 1, order.indexOf(LibraryFilter.FULL_RANGE))
        assertEquals(order.indexOf(LibraryFilter.FULL_RANGE) + 1, order.indexOf(LibraryFilter.RECENT))
        val menu = source("GlassModelLibrary.kt").substringAfter("internal fun RoleCardMenuDialog(")
        assertTrue("四个标签放不下时横向滑动而不是挤出弹窗", menu.contains("Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {"))
    }

    @Test
    fun voiceLibraryUsesTokensAndVectorGlyphsOnly() {
        val fragile = listOf("⌕", "✓", "⋯", "▶", "■", "＋", "〰", "‹", "○")
        for (file in listOf("GlassModelLibrary.kt", "GlassRealModelScreen.kt", "RepoSheet.kt")) {
            val src = source(file)
            val literals = Regex("\"(?:[^\"\\\\]|\\\\.)*\"").findAll(src).map { it.value }.toList()
            for (glyph in fragile) assertFalse("$file 字符串里不得再用 $glyph", literals.any { it.contains(glyph) })
            assertFalse("$file 不再写字号字面量", Regex("fontSize = \\d").containsMatchIn(src))
            assertFalse("$file 圆角只走 4 级令牌", Regex("RoundedCornerShape\\(\\d").containsMatchIn(src))
            if (file != "GlassRealModelScreen.kt") assertTrue(src.contains("WhaleGlyphIcon("))
        }
        assertEquals(20f, ModelLibraryGeometry.CARD_CORNER_DP, 0f)
        assertEquals(12f, ModelLibraryGeometry.COVER_CORNER_DP, 0f)
        val row = source("RepoSheet.kt").substringAfter("private fun VoiceRow(").substringBefore("\n}\n")
        assertTrue("仓库里的音色按复选框朗读并报告选中态", row.contains("role = Role.Checkbox") && row.contains("stateDescription = if (picked) \"已选\" else \"未选\""))
    }

    @Test
    fun legacyModelScreenChainIsGone() {
        assertFalse(File(root, "RoleManageDialog.kt").exists())
        assertFalse(File(root, "VoiceProfileDialog.kt").exists())
        val screen = source("GlassModelScreen.kt")
        assertFalse(screen.contains("GlassModelScreenLegacy"))
        assertTrue("入口只转发到真实音色库", screen.contains(") = GlassRealModelScreen(contentPadding, onGoBus, vm, onGoVmic)"))
        assertTrue(screen.lines().size < 40)
        val hub = source("GlassModelHub.kt")
        for (dead in listOf("ModelHubGrid", "ModelHubItem", "buildCloudHubItems", "RoleManageDialog", "ModelDownloadBanner")) {
            assertFalse("旧版 $dead 已删除", hub.contains(dead))
        }
        assertTrue(hub.contains("internal fun ModelActionPill("))
    }
}
