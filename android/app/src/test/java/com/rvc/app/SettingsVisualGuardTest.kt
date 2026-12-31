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
        assertTrue("渐变条整条可拖，不低于触控尺寸", SettingsGeometry.ACCENT_BAR_HEIGHT_DP >= SettingsGeometry.TOUCH_TARGET_DP)
        assertTrue("圆钮比色带高一圈，又不超出触控区", SettingsGeometry.ACCENT_BAND_DP < SettingsGeometry.ACCENT_KNOB_DP && SettingsGeometry.ACCENT_KNOB_DP < SettingsGeometry.ACCENT_BAR_HEIGHT_DP)
        assertTrue(SettingsGeometry.GROUP_LABEL_SPACING_DP < SettingsGeometry.SECTION_SPACING_DP)
    }

    @Test fun accessibilityLabelsAreStableAndHuman() {
        val bar = src("AccentBar.kt")
        assertTrue("读屏念的名称与当前颜色", bar.contains("label = \"强调色\",") && bar.contains("valueText = status,"))
        assertTrue(bar.contains("onClickLabel = \"恢复默认强调色\""))
        assertEquals("已展开", SettingsGeometry.expandState(true))
        assertEquals("已收起", SettingsGeometry.expandState(false))
        assertEquals("收起内置音色源", SettingsGeometry.expandAction(true, "内置音色源"))
        assertEquals("展开内置音色源", SettingsGeometry.expandAction(false, "内置音色源"))
    }

    @Test fun pageUsesSharedRhythm() {
        assertTrue(settings.contains(".padding(horizontal = SettingsGeometry.PAGE_SIDE_PADDING_DP.dp)"))
        assertTrue(settings.contains("verticalArrangement = Arrangement.spacedBy(SettingsGeometry.SECTION_SPACING_DP.dp)"))
        assertFalse("不再残留 10dp 分组魔法间距", settings.contains("Column(verticalArrangement = Arrangement.spacedBy(10.dp))"))
        assertFalse("卡片不再残留 16dp 魔法内边距", Regex("glassMaterialCard\\([^)]*\\)\\s*\\.padding\\(horizontal = 16\\.dp").containsMatchIn(settings))
        // 设备信息并进「关于」、开发者选项共用一个留白以后，写内边距的地方只剩这几处。
        assertTrue(Regex("SettingsGeometry\\.CARD_PADDING_DP").findAll(settings).count() >= 5)
    }

    @Test fun everyClickableExposesRoleAndTouchTarget() {
        val bareClickable = Regex("\\.clickable \\{").findAll(settings).count()
        assertEquals("没有不带角色的点击", 0, bareClickable)
        for (header in listOf("photoOpen", "manualOpen", "developerUnlocked", "open")) {
            assertTrue("折叠头 $header 报告展开 / 收起", settings.contains("expanded = $header,"))
        }
        assertTrue(settings.contains("stateDescription = SettingsGeometry.expandState(developerSourceOpen)"))
        assertEquals("引擎档位 / 触发模式 / 按键等单选 + 三套皮肤", 2, Regex("\\.selectable\\(selected = (active|on),").findAll(settings).count())
        assertTrue(settings.contains("role = Role.RadioButton"))
        // 【第四波 7b】弹窗按钮改用 WhaleButton / WhaleDialogAction（自带 ≥48dp 热区），一并计入。
        val touchTargets = Regex("heightIn\\(min = SettingsGeometry\\.TOUCH_TARGET_DP\\.dp\\)").findAll(settings).count() +
            Regex("WhaleButton\\(|WhaleDialogAction\\(").findAll(settings).count()
        assertTrue(touchTargets >= 9)
        assertTrue("六颗圆点换成一条，没有留下旧的", settings.contains("AccentBar(") && !settings.contains("AccentSwatch"))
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
            "onPick = themeStore::setAccent", "onReset = { themeStore.setAccent(Color.Transparent.toArgb()) }", "themeStore::setOverlay", "themeStore.removePhoto()", "IslandOverlayService.setEnabled(settingsContext, true)",
            "VolumeKeyTransportController.status.collectAsStateWithLifecycle()", "VolumeKeyTransportController.setExpandKey(settingsContext, picked)",
            "IslandOverlayService.setTriggerMode(settingsContext, islandTriggerMode)", "IslandOverlayService.setAutoHideInApp(settingsContext, enabled)", "vm.purgeRetainedSharedTransactions()",
            "RomKeepAliveRow(settingsContext)", "vm::openOtherAppsGuide", "InferenceScheduleSwitches()", "LiveTail19Switch(vm)", "AcousticTuningSwitches()", "onOpenDebug()", "vm::setTelemetryEnabled", "UpdateRow(vm)", "PREF_GITHUB_CATALOG",
        )) assertTrue("设置页缺少 $wired", settings.contains(wired))
    }
}
