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

/** 第二波 4a：设置页按使用频率分组、每组统一卡片框、用户可见文案不露内部代号。 */
class SettingsRegroupTest {

    private val settings by lazy {
        File("src/main/java/com/rvc/app/GlassSettingsScreen.kt").readText().replace("\r\n", "\n")
    }

    private fun group(label: String): String {
        val start = settings.indexOf("SectionLabel2(\"$label\")")
        assertTrue("找不到分组 $label", start >= 0)
        val next = SettingsGeometry.GROUP_ORDER.getOrNull(SettingsGeometry.GROUP_ORDER.indexOf(label) + 1)
        val end = next?.let { settings.indexOf("SectionLabel2(\"$it\")", start) } ?: settings.length
        return settings.substring(start, end)
    }

    @Test
    fun groupOrderContractPutsEverydaySettingsFirst() {
        val order = SettingsGeometry.GROUP_ORDER
        assertEquals(listOf("常用", "悬浮与快捷", "外观", "引擎与资源", "诊断", "关于", "开发者选项"), order)
        assertEquals("分组名不重复", order.size, order.toSet().size)
    }

    @Test
    fun pageGroupsFollowTheContractOrder() {
        val labels = Regex("SectionLabel2\\(\"([^\"]+)\"\\)").findAll(settings).map { it.groupValues[1] }.toList()
        assertEquals("设置页分组标题必须严格按 GROUP_ORDER 排列", SettingsGeometry.GROUP_ORDER, labels)
    }

    @Test
    fun formerlyBareGroupsNowLiveInCards() {
        val appearance = group("外观")
        assertTrue("外观：跟随系统 / 强调色 / 照片 / 减弱动效收进同一组底面", appearance.contains(".whaleGroupSurface()"))
        for (sub in listOf("ThemeSceneCards(themeMode)", "title = \"跟随系统\"", "AccentBar(", "title = \"照片背景\"", "SettingsSubLabel(\"界面材质\")")) {
            assertTrue("外观卡缺少 $sub", appearance.contains(sub))
        }
        assertTrue("减弱动效改为卡内开关行", appearance.contains("title = \"减弱动效\""))
        val daily = group("常用")
        val rows = listOf("\"用到微信 / QQ / 游戏\",", "title = \"机架\",", "WorkshopRow(vm, onGoWorkshop)", "RomKeepAliveRow(settingsContext)").map { daily.indexOf(it) }
        assertTrue("最常来找的几样在第一组，次序也定了：$rows", rows.all { it >= 0 } && rows == rows.sorted())
        val floating = group("悬浮与快捷")
        assertTrue("灵动岛与音量键收进同一组底面", floating.contains(".whaleGroupSurface()"))
        assertTrue(floating.contains("title = \"灵动岛\","))
        assertTrue(floating.contains("ChoiceLine(\"打开方式\", SettingChoices.ISLAND_TRIGGER,") && floating.contains("title = \"音量键接管\""))
        assertTrue("诊断组只留运行数据，量延迟的工具在开发者选项里", group("诊断").let { it.contains("vm::setTelemetryEnabled") && !it.contains("LatencyTimeline(") })
        assertTrue(group("开发者选项").contains("LatencyTimeline("))
        assertTrue("开发者选项沉到最后", group("开发者选项").contains("PREF_GITHUB_CATALOG"))
    }

    /** 开关行自带上下留白和发丝线：外面再套一层等距排列，线的两边就一宽一窄。 */
    @Test
    fun everydayRowsAreNeverSpacedTwice() {
        for (label in listOf("外观", "悬浮与快捷", "诊断")) {
            val rows = group(label)
            assertTrue("$label 用分组列表的开关行", rows.contains("WhaleSwitchRow("))
            assertFalse("$label 不再混用另一套行距", rows.contains("SettingsSwitchRow("))
        }
        val engine = group("引擎与资源")
        val order = listOf(
            "SettingsSection(\"处理档位\") {", "for (tier in EngineSettingsCopy.tiers) M3EngineChoice(", // 标题紧挨着自己的选项
            "title = \"必备资源\",", "vm.downloadAllRequiredBaseModels()", "title = \"手动分别导入\",", "MissingModels.required(baseModelStatus)",
        ).map { engine.indexOf(it) }
        assertTrue("引擎组按「档位 → 必备资源」排：$order", order.all { it >= 0 } && order == order.sorted())
        for (lab in listOf("音高算法", "接缝处理", "引擎状态", "可选资源", "NPU 加速")) {
            assertFalse("「$lab」不在日常分组里", settings.substringBefore("SectionLabel2(\"开发者选项\")").contains("SettingsSection(\"$lab\")"))
            assertTrue("「$lab」没有丢", group("开发者选项").contains("SettingsSection(\"$lab\") {"))
        }
        val divider = File("src/main/java/com/rvc/app/WhaleGroup.kt").readText().substringAfter("internal fun WhaleRowDivider() {").substringBefore("}")
        assertTrue("发丝线两端都与行内容对齐", divider.contains("Modifier.padding(horizontal = WhaleGroupPolicy.DIVIDER_INSET_DP.dp)"))
    }

    /** 都齐了只占一行；缺了只有一个下载按钮，一个个下、从手机里选的都折起来。 */
    @Test
    fun requiredResourcesFoldAwayOnceEverythingIsThere() {
        val engine = group("引擎与资源")
        val button = engine.substringAfter("if (download != null) {").substringBefore("title = \"手动分别导入\",")
        for (kept in listOf("vm.downloadAllRequiredBaseModels()", "LiveProgress { downloadProgress }", "LiveLine({ downloadState }")) assertTrue("少了 $kept", button.contains(kept))
        val manual = engine.substringAfter("visible = manualOpen,")
        for (kept in listOf("for (kind in MissingModels.required(baseModelStatus)) {", "vm.downloadBaseModel(kind)")) {
            assertTrue("少了 $kept", manual.contains(kept))
            assertFalse("没展开就不摆出来", button.contains(kept))
        }
        assertTrue("默认折起来", settings.contains("var manualOpen by remember { mutableStateOf(false) }"))
    }

    /** 芯片没有 NPU 时，不摆三个点了只会弹提示的按钮；换机恢复来的开关还开着，就留着让人关掉。 */
    @Test
    fun npuControlsOnlyShowOnChipsThatCanUseThem() {
        val npu = group("开发者选项").substringAfter("val npuCapable = remember { com.rvc.app.nativeengine.QnnPack.deviceArch() != null }")
        assertTrue("状态总要说一句", npu.substringBefore("if (npuCapable").contains("LiveLine({ qnnStatus }"))
        assertTrue(npu.contains("if (npuCapable || qnnEnabled) SettingsSwitchRow("))
        val buttons = npu.substringAfter("if (npuCapable) {")
        for (wired in listOf("vm.acceptQnnLicenseAndDownload()", "vm.deleteQnnComponents()", "vm.clearQnnFailures()")) {
            assertTrue("少了 $wired", buttons.contains(wired) && !npu.substringBefore("if (npuCapable) {").contains(wired))
        }
    }

    @Test
    fun userVisibleTextHasNoInternalCodeNames() {
        val literals = Regex("\"([^\"\\n]*)\"").findAll(settings).map { it.groupValues[1] }
        val banned = listOf("PR-A", "M3", "BLOCK_SEC", "HOP_IN", "SPSC")
        val leaks = literals.filter { lit -> banned.any { it in lit } }.toList()
        assertTrue("用户可见文案不得露出内部代号：$leaks", leaks.isEmpty())
    }
}
