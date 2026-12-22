package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 阶段 2-3（第 3 页 · 设置）：共享几何、触控 / 读屏语义、色值归零与全部设置项接线守卫。 */
class SettingsVisualGuardTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }

    private val settings by lazy { src("GlassSettingsScreen.kt") }

    @Test fun geometryIsSharedAcrossAllFourPages() {
        assertEquals(ModelLibraryGeometry.PAGE_SIDE_PADDING_DP, SettingsGeometry.PAGE_SIDE_PADDING_DP, 0f)
        assertEquals(ModelLibraryGeometry.GRID_SPACING_DP, SettingsGeometry.SECTION_SPACING_DP, 0f)
        assertEquals(BusHomeGeometry.CARD_PADDING_DP, SettingsGeometry.CARD_PADDING_DP, 0f)
        assertEquals(RackGeometry.CARD_PADDING_DP, SettingsGeometry.CARD_PADDING_DP, 0f)
        assertEquals(ModelLibraryGeometry.TOUCH_TARGET_DP, SettingsGeometry.TOUCH_TARGET_DP, 0f)
        assertTrue("色块视觉小于触控区（外层 48dp 包裹）", SettingsGeometry.ACCENT_SWATCH_VISUAL_DP < SettingsGeometry.TOUCH_TARGET_DP)
        assertTrue(SettingsGeometry.GROUP_LABEL_SPACING_DP < SettingsGeometry.SECTION_SPACING_DP)
    }

    @Test fun accessibilityLabelsAreStableAndHuman() {
        assertEquals(6, SettingsGeometry.ACCENT_SWATCH_COUNT)
        assertEquals("强调色 海蓝", SettingsGeometry.accentSwatchLabel(0))
        assertEquals("强调色 琥珀", SettingsGeometry.accentSwatchLabel(4))
        assertEquals("强调色 玫瑰", SettingsGeometry.accentSwatchLabel(5))
        assertEquals("已展开", SettingsGeometry.expandState(true))
        assertEquals("已收起", SettingsGeometry.expandState(false))
        assertEquals("收起内置模型源", SettingsGeometry.expandAction(true, "内置模型源"))
        assertEquals("展开内置模型源", SettingsGeometry.expandAction(false, "内置模型源"))
    }

    @Test fun pageUsesSharedRhythm() {
        assertTrue(settings.contains(".padding(horizontal = SettingsGeometry.PAGE_SIDE_PADDING_DP.dp)"))
        assertTrue(settings.contains("verticalArrangement = Arrangement.spacedBy(SettingsGeometry.SECTION_SPACING_DP.dp)"))
        assertFalse("不再残留 10dp 分组魔法间距", settings.contains("Column(verticalArrangement = Arrangement.spacedBy(10.dp))"))
        assertFalse("卡片不再残留 16dp 魔法内边距", Regex("glassMaterialCard\\([^)]*\\)\\s*\\.padding\\(horizontal = 16\\.dp").containsMatchIn(settings))
        assertTrue(Regex("SettingsGeometry\\.CARD_PADDING_DP").findAll(settings).count() >= 8)
    }

    @Test fun everyClickableExposesRoleAndTouchTarget() {
        val bareClickable = Regex("\\.clickable \\{").findAll(settings).count()
        assertEquals(0, bareClickable)
        val modes = src("AstraThemeCards.kt")
        assertTrue(modes.contains(".selectableGroup()"))
        assertTrue(modes.contains("listOf(\"light\", \"dark\")"))
        assertTrue(modes.contains(".selectable(selected, role = androidx.compose.ui.semantics.Role.RadioButton) { onPick(mode) }"))
        assertTrue(settings.contains("vm.setGlassThemeMode(if (it) \"auto\" else effectiveMode)"))
        assertTrue(settings.contains(".selectable(chosen, role = Role.RadioButton)"))
        assertEquals(SettingsGeometry.ACCENT_SWATCH_COUNT, GlassPalette.buttonSwatches().size)
        assertEquals(6, (0 until SettingsGeometry.ACCENT_SWATCH_COUNT).map { SettingsGeometry.accentSwatchLabel(it) }.toSet().size)
        assertEquals("三处折叠头都报告展开 / 收起", 3, Regex("stateDescription = SettingsGeometry\\.expandState\\(").findAll(settings).count())
        assertEquals("引擎档位 / 触发模式 / 按键等单选 + 三套皮肤", 2, Regex("\\.selectable\\(selected = (active|on),").findAll(settings).count())
        assertTrue(settings.contains("role = Role.RadioButton"))
        // 【第四波 7b】弹窗按钮改用 WhaleButton / WhaleDialogAction（自带 ≥48dp 热区），一并计入。
        val touchTargets = Regex("heightIn\\(min = SettingsGeometry\\.TOUCH_TARGET_DP\\.dp\\)").findAll(settings).count() +
            Regex("WhaleButton\\(|WhaleDialogAction\\(").findAll(settings).count()
        assertTrue(touchTargets >= 9)
        assertTrue(settings.contains("contentDescription = SettingsGeometry.accentSwatchLabel(index)"))
    }

    @Test fun settingsColorsLiveInThePaletteAndNoBlur() {
        assertFalse(Regex("Color\\.(White|Black)\\b").containsMatchIn(settings))
        assertFalse(settings.contains("Color(0x"))
        // 开源致谢文案里会出现 “Haze” 字样，这里只拦实际 API 调用。
        for (banned in listOf(".fadeHorizontalEnd(", ".fadeVerticalEdges(", ".layerBackdrop(", ".haze(", ".hazeChild(", "dev.chrisbanes.haze", ".blur(", "!!")) {
            assertFalse("设置页禁止 $banned", settings.contains(banned))
        }
        val palette = src("GlassPalette.kt")
        val section = palette.substringAfter("设置页（阶段 2-3 第 3 页）").substringBefore("\n}")
        for (token in listOf("skinCardCheckInk", "skinPreviewFrostPane", "skinPreviewFrostPaneRim")) {
            assertTrue("缺少 token $token", section.contains("fun $token("))
        }
        assertFalse(section.contains("Color(0x"))
    }

    /** 视觉改版不得丢任何真实设置项（零假按钮）。 */
    @Test fun everySettingIsStillWired() {
        for (wired in listOf(
            "vm.downloadAllRequiredBaseModels()", "vm::setNativeTier", "vm::setF0Backend", "vm::setSpliceMode",
            "vm.setQnnEnabled(it)", "vm.acceptQnnLicenseAndDownload()", "vm.deleteQnnComponents()",
            "vm::setGlassSkin", "vm.setGlassReduceMotion(it)", "vm.setGlassThemeMode(mode)", "photoPicker.launch(arrayOf(\"image/*\"))",
            "themeStore.setAccent(", "themeStore.setAccent(color.toArgb())", "IslandOverlayService.setEnabled(settingsContext, true)",
            "VolumeKeyTransportController.enable(settingsContext, enabled)", "VolumeKeyTransportController.setExpandKey(settingsContext, picked)",
            "IslandOverlayService.setTriggerMode(settingsContext, islandTriggerMode)", "vm.purgeRetainedSharedTransactions()",
            "RomKeepAliveCard(settingsContext)", "vm::setTelemetryEnabled", "UpdateRow()", "PREF_GITHUB_CATALOG",
        )) assertTrue("设置页缺少 $wired", settings.contains(wired))
    }
}
