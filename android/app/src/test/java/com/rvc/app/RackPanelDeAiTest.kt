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
        assertEquals("机架四张卡（含场景预设）为单层底面", 4, Regex(Regex.escape(".whaleGroupSurface()")).findAll(source("GlassRackScreen.kt")).count())
        assertTrue(source("GlassMicroCapsule.kt").substringAfter("internal fun AudioGlassCard(").contains(".whaleGroupSurface()"))
        val icon = source("GlassRackScreen.kt").substringAfter("private fun RackModuleIcon(").substringBefore("Canvas(")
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
        assertEquals("AI 降噪", AudioPanelTokens.card(AudioCardKey.GTCRN).title)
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
        assertTrue(rack.contains("\"机架已旁路，打开上方「效果机架」后生效\""))
        val master = rack.substringAfter("val label = if (rackEnabled) RackGuidePolicy.badge(activePreset)").substringBefore("GlassSwitch(rackEnabled)")
        assertTrue(master.contains("已旁路") && master.contains("模块开启"))
        assertFalse("串联 / 旁路是纯文字，不再是装饰胶囊", master.contains(".background("))
        assertFalse("静态刻度不再用等宽字体", Regex("Text\\(\"(20Hz|2kHz)\"[^\\n]*FontFamily\\.Monospace").containsMatchIn(rack))
        assertFalse(source("AudioExperiencePanel.kt").contains("系统播放器联动需用户在系统设置中授权通知访问"))
        for (wired in listOf("AudioMixBus.loadVadModel(vadModel)", "AudioMixBus.enableGtcrn(model)", "AudioMixBus.ambient.percent=", "vm.setRackEnabled(it)")) {
            assertTrue("真实接线仍在：$wired", (source("AudioExperiencePanel.kt") + rack).contains(wired))
        }
    }
}
