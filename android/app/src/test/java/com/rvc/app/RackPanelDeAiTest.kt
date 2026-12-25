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

/** 去 AI 味 G3：机架页 + 音频面板去卡片套娃 / 灰框、引擎名与技术说明改人话（不碰音频处理主链）。 */
class RackPanelDeAiTest {

    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun rackAndPanelUseSingleSurfacesWithoutWells() {
        for (file in listOf("GlassRackScreen.kt", "AudioExperiencePanel.kt", "GlassMicroCapsule.kt")) {
            val src = source(file)
            assertFalse("$file 不再有带描边的磨砂卡片", src.contains(".glassMaterialCard()"))
            assertFalse("$file 不再有内嵌灰框", src.contains(".glassWell("))
        }
        assertEquals("机架的总开关卡 / 场景卡 / 专业参数都是单层底面", 3, Regex(Regex.escape(".whaleGroupSurface()")).findAll(source("GlassRackScreen.kt")).count())
        assertTrue(source("GlassMicroCapsule.kt").substringAfter("internal fun AudioGlassCard(").contains(".whaleGroupSurface()"))
        val icon = source("GlassRackScreen.kt").substringAfter("private fun RackModuleIcon(").substringBefore("\n}\n")
        assertFalse("模块图标不再装进粉底描边徽章", icon.contains("primarySoft()") || icon.contains("primaryRim()"))
    }

    @Test
    fun audioCardsSpeakInEffectsNotLibraryNames() {
        val cards = AudioPanelTokens.cards
        val jargon = listOf("RNNoise", "Silero", "VAD", "GTCRN", "16kHz", "SHA-256", "降级", "APK")
        for (card in cards) {
            assertTrue("${card.title} 的标题 / 说明不得出现库名或实现细节",
                jargon.none { card.title.contains(it) || card.hint.contains(it) })
        }
        assertEquals("降噪与环境音", AudioPanelTokens.card(AudioCardKey.DENOISE).title)
        val panel = source("AudioExperiencePanel.kt")
        assertTrue(panel.contains("UserFacingLabels.audioModuleTitle(\"RNNoise 残差环境音\")"))
        assertTrue(panel.contains("UserFacingLabels.audioModuleTitle(\"Silero VAD\")"))
        val visible = Regex("\"(?:[^\"\\\\]|\\\\.)*\"").findAll(panel).map { it.value }
            .filterNot { it.contains("RNNoise 残差环境音") || it == "\"Silero VAD\"" }.toList()
        for (word in listOf("GTCRN", "SHA-256", "16kHz", "实例级", "APK", "抗混叠")) {
            assertTrue("面板上屏文案不得出现 $word", visible.none { it.contains(word) })
        }
    }

    @Test
    fun staticCaptionsAndDecorativePillsAreGone() {
        val rack = source("GlassRackScreen.kt")
        assertFalse("总开关下不再写静态说明", rack.contains("人声先过机架再变声，更干净通透"))
        // T-138：开没开、用的哪一款，只在总控卡里写一次；工作中的模块由效果链逐个亮着，不再另外数数、另起一条提示。
        val state = "text = if (rackEnabled) RackGuidePolicy.badge(activePreset) else \"已关闭，不加任何效果\","
        assertEquals(1, rack.split(state).size - 1)
        for (again in listOf("机架已旁路", "直通旁路中", "模块开启", "\"已启用 \$", "点击展开")) assertFalse("不再重复：$again", rack.contains(again))
        val master = rack.substringAfter(state).substringBefore("GlassSwitch(rackEnabled)")
        assertFalse("开关状态是纯文字，不再是装饰胶囊", master.contains(".background("))
        assertFalse("静态刻度不再用等宽字体", Regex("Text\\(\"(20Hz|2kHz)\"[^\\n]*FontFamily\\.Monospace").containsMatchIn(rack))
        assertFalse(source("AudioExperiencePanel.kt").contains("系统播放器联动需用户在系统设置中授权通知访问"))
        for (wired in listOf("AudioMixBus.loadVadModel(vadModel)", "control.choose(DenoiseLevel.entries[it])", "AudioMixBus.ambient.percent = it", "vm.setRackEnabled(it)")) {
            assertTrue("真实接线仍在：$wired", (source("AudioExperiencePanel.kt") + rack).contains(wired))
        }
    }
}
