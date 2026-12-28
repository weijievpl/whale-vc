/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 零假功能红线（PR-D2b）：模型库与灵动岛上不允许出现点击无效果的装饰按钮、
 * 假云端样例或假试听；▶/■ 必须绑定 ViewModel 的真实运行态。
 */
class NoFakeButtonGuardTest {
    private fun source(path: String): String =
        listOf(File("src/main/java/com/rvc/app/$path"), File("app/src/main/java/com/rvc/app/$path"))
            .firstOrNull(File::isFile)?.readText() ?: error("Missing source: $path")

    private val guarded = listOf("GlassModelLibrary.kt", "GlassRealModelScreen.kt", "StarterSheet.kt", "CommunityCard.kt", "CommunityControls.kt", "RepoSheet.kt", "island/IslandConsole.kt")

    private val emptyHandlers = listOf(
        Regex("""onClick\s*=\s*\{\s*}"""),
        Regex("""onLongClick\s*=\s*\{\s*}"""),
        Regex("""\.clickable\s*\{\s*}"""),
        Regex("""\.clickable\([^)]*\)\s*\{\s*}"""),
        Regex("""onClick\s*=\s*\{\s*Unit\s*}"""),
        Regex("""onClick\s*=\s*\{\s*/\*"""),
    )

    @Test fun noEmptyClickHandlers() {
        guarded.forEach { path ->
            val text = source(path)
            emptyHandlers.forEach { pattern ->
                assertFalse("$path 出现空点击：${pattern.find(text)?.value}", pattern.containsMatchIn(text))
            }
        }
    }

    @Test fun noFakeSamplesOrPlaceholderPlayback() {
        val banned = listOf("播放样例", "示例音频", "sampleCloudPreviewItems", "FakePreview", "mockPreview", "TODO", "敬请期待（假）")
        guarded.forEach { path ->
            val text = source(path)
            banned.forEach { word -> assertFalse("$path 不得出现 $word", text.contains(word)) }
        }
    }

    @Test fun playButtonsAreBoundToRealRunState() {
        val screen = source("GlassRealModelScreen.kt")
        assertTrue(screen.contains("val halActive by vm.halActive.collectAsStateWithLifecycle()"))
        assertTrue(screen.contains("LibraryPreviewPolicy.decide(roleId, currentRole, halActive)"))
        assertTrue(screen.contains("LibraryPreviewPolicy.icon(roleId, currentRole, halActive)"))
        assertTrue(screen.contains("LibraryPreviewPolicy.Action.STOP -> vm.setHalActive(false)"))
        assertTrue(screen.contains("running = halActive"))
    }

    @Test fun switchAndStartOnlyStartsWhenSwitchWasAccepted() {
        val screen = source("GlassRealModelScreen.kt")
        val block = screen.substringAfter("LibraryPreviewPolicy.Action.SWITCH_AND_START ->").substringBefore("fun liveKey(")
        assertTrue(block.contains("vm.setCurrentRole(roleId)"))
        assertTrue(block.contains("if (vm.currentRoleId.value == roleId) startPreviewWithPermission()"))
    }

    @Test fun previewStartGoesThroughMicPermission() {
        val screen = source("GlassRealModelScreen.kt")
        val start = screen.substringAfter("fun startPreviewWithPermission()").substringBefore("fun togglePreview(")
        assertTrue(start.contains("Manifest.permission.RECORD_AUDIO"))
        assertTrue(start.contains("micPermissionLauncher.launch("))
    }

    @Test fun communityCardsHaveNoPlayOrSelectedState() {
        val card = source("CommunityCard.kt")
        assertFalse(card.contains("selected"))
        assertFalse("搜到的还没下载，没有可放的声音", card.contains("VoiceKey") || card.contains("WhaleGlyph.PLAY"))
        assertEquals("整张卡、框里的每一行，都只有打开仓库这一个动作", 2, card.split("clickable(").size - 1)
    }

    @Test fun incompleteModelsNeverOfferPreview() {
        val screen = source("GlassRealModelScreen.kt")
        assertTrue(screen.contains("key = if (missing == null) liveKey(role.modelId, displayName) else null"))
        assertTrue("点了要说清怎么办", screen.substringAfter("missing != null -> {").substringBefore("selected -> showParams = true").contains("vm.postNotice("))
    }

    @Test fun islandHidesEmptySoundboardSlots() {
        val console = source("island/IslandConsole.kt")
        assertTrue(console.contains("val loadedEffects = soundSlots.filterNotNull()"))
        val pads = console.substringAfter("if (loadedEffects.isNotEmpty()) Row(", "")
        assertTrue("音效按钮只在装了音效时出现，而且只为装好的槽画", pads.contains("loadedEffects.forEach { effect ->") && pads.contains("PadPill("))
        assertFalse("没有别的地方再画一份", console.substringBefore("if (loadedEffects.isNotEmpty()) Row(").contains("PadPill("))
    }
}
