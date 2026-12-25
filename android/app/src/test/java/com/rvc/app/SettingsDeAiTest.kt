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

/** 去 AI 味 G2：设置页单层分组底面、去灰框、删废话副标题、调试码与英文值人话化。 */
class SettingsDeAiTest {

    private val settings by lazy { File("src/main/java/com/rvc/app/GlassSettingsScreen.kt").readText().replace("\r\n", "\n") }

    @Test
    fun groupsAreSingleSurfacesWithoutWells() {
        assertFalse("不再有带描边的磨砂卡片", settings.contains(".glassMaterialCard()"))
        assertFalse("不再有内嵌灰框", settings.contains(".glassWell("))
        assertTrue(Regex(Regex.escape(".whaleGroupSurface()")).findAll(settings).count() >= 8)
        val choice = settings.substringAfter("private fun M3EngineChoice(").substringBefore("\n}\n")
        assertFalse("选项不再铺主色粉底 / 细红描边", choice.contains("primarySoft()") || choice.contains("primaryRim()"))
        assertTrue("选中靠中性实底 + 加粗", choice.contains("GlassPalette.neutralFill()") && choice.contains("WhaleGroupPolicy.WEIGHT_STRONG"))
        assertTrue("仍是单选语义", choice.contains(".selectable(selected = active, role = Role.RadioButton)"))
    }

    @Test
    fun fillerSubtitlesAreGoneAndNotesOnlyCarryState() {
        for (gone in listOf("关闭大部分动画与过渡效果", "悬浮窗授权后常驻显示", "当前按键通道", "免 Root 说明",
            "未开启物理音量键盲操时", "HuBERT / RMVPE 可用", "F0 · 拼接 · FCPE · QNN", "本地有界环形缓存",
            "普通用户不会看到地址", "除 V75 外尚未真机验证")) {
            assertFalse("废话 / 内部说明已移除：$gone", settings.contains(gone))
        }
        val row = settings.substringAfter("private fun SettingsSwitchRow(").substringBefore("\n}\n")
        assertTrue("副标题可省略", row.contains("subtitle: String? = null,") && row.contains("subtitle?.let {"))
        assertTrue("行标题 400", row.contains("FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR)"))
        assertTrue(settings.contains("title = \"减弱动效\",\n                        checked = motionOff,"))
    }

    @Test
    fun debugCodesAndEnglishValuesAreTranslated() {
        assertTrue(settings.contains("val takeover = UserFacingLabels.takeoverRow(volumeArbiterStatus, islandEnabled)"))
        assertEquals("原始状态串只经过这一道翻译，不直接上屏", 2, settings.split("volumeArbiterStatus").size - 1)
        assertFalse("设置页上屏文案里不再出现音量键调试码", settings.contains("V-01") || settings.contains("input="))
        assertTrue("Root 不再显示 none", settings.contains("value = UserFacingLabels.rootLabel(rootType),"))
        val info = settings.substringAfter("private fun GlassInfoRow(").substringBefore("\n}\n")
        assertFalse("信息行的值不再等宽", info.contains("FontFamily.Monospace"))
        assertTrue(info.contains("color = GlassPalette.rowValueInk()") && info.contains("WhaleGlyphIcon(WhaleGlyph.FORWARD"))
        assertFalse("可点信息行不再手绘箭头", info.contains("Canvas("))
    }

    @Test
    fun hierarchyAndRealWiringSurvive() {
        val header = settings.substringAfter("private fun SectionLabel2(").substringBefore("\n}\n")
        assertTrue("分组标题 700", header.contains("WhaleGroupPolicy.WEIGHT_STRONG"))
        assertEquals("分组顺序不变", SettingsGeometry.GROUP_ORDER,
            Regex("SectionLabel2\\(\"([^\"]+)\"\\)").findAll(settings).map { it.groupValues[1] }.toList())
        for (wired in listOf("vm.setGlassReduceMotion(it)", "com.rvc.app.island.IslandOverlayService.setTriggerMode(settingsContext, islandTriggerMode)",
            "vm.downloadAllRequiredBaseModels()", "vm.setQnnEnabled(it)", "vm.acceptQnnLicenseAndDownload()", "vm::setTelemetryEnabled",
            "DeveloperMode.toggle()", "onClick = onGoRack,", "WorkshopRow(vm, onGoWorkshop)")) {
            assertTrue("缺少真实接线 $wired", settings.contains(wired))
        }
    }
}
