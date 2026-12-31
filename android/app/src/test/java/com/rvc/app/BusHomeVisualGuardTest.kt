package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 阶段 2-3（第 1 页 · 总线首页）：与模型库同一套视觉语言，且核心能力零丢失。 */
class BusHomeVisualGuardTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }

    private val bus by lazy { src("GlassBusScreen.kt") }

    @Test fun geometryIsDerivedFromTheModelLibrary() {
        assertEquals(ModelLibraryGeometry.PAGE_SIDE_PADDING_DP, BusHomeGeometry.PAGE_SIDE_PADDING_DP, 0f)
        assertEquals(ModelLibraryGeometry.GRID_SPACING_DP, BusHomeGeometry.SECTION_SPACING_DP, 0f)
        assertEquals(ModelLibraryGeometry.COVER_CORNER_DP, BusHomeGeometry.HERO_COVER_CORNER_DP, 0f)
        assertEquals(ModelLibraryGeometry.TOUCH_TARGET_DP, BusHomeGeometry.TOUCH_TARGET_DP, 0f)
    }

    @Test fun touchTargetsAndCoverSizesStayAccessible() {
        assertTrue(BusHomeGeometry.TOUCH_TARGET_DP >= 48f)
        assertTrue("主按钮不小于触控目标", BusHomeGeometry.CTA_HEIGHT_DP >= BusHomeGeometry.TOUCH_TARGET_DP)
        assertTrue("迷你封面放得进胶囊", BusHomeGeometry.ROLE_CHIP_COVER_DP < BusHomeGeometry.TOUCH_TARGET_DP)
        assertTrue("大封面不小于触控目标", BusHomeGeometry.HERO_COVER_COMPACT_DP >= BusHomeGeometry.TOUCH_TARGET_DP)
        assertTrue(BusHomeGeometry.HERO_COVER_DP > BusHomeGeometry.HERO_COVER_COMPACT_DP)
    }

    @Test fun heroCoverShrinksOnlyOnCompactWidths() {
        assertEquals(BusHomeGeometry.HERO_COVER_COMPACT_DP, BusHomeGeometry.heroCoverDp(320), 0f)
        assertEquals(BusHomeGeometry.HERO_COVER_COMPACT_DP, BusHomeGeometry.heroCoverDp(359), 0f)
        assertEquals(BusHomeGeometry.HERO_COVER_DP, BusHomeGeometry.heroCoverDp(360), 0f)
        assertEquals(BusHomeGeometry.HERO_COVER_DP, BusHomeGeometry.heroCoverDp(900), 0f)
        assertEquals("宽度未知（0）时按常规尺寸", BusHomeGeometry.HERO_COVER_DP, BusHomeGeometry.heroCoverDp(0), 0f)
    }

    @Test fun homeUsesTheLibraryCardLanguage() {
        assertTrue(bus.contains("BusHomeGeometry.heroCoverDp(screenWidthDp).dp"))
        assertEquals("主卡和速切胶囊画的是同一种记号", 2, bus.split("RoleAvatarView(").size - 1)
        assertTrue(bus.contains(".padding(horizontal = BusHomeGeometry.PAGE_SIDE_PADDING_DP.dp)"))
        assertEquals("左右两栏与页面同一卡片间距", 3, Regex("Arrangement\\.spacedBy\\(BusHomeGeometry\\.SECTION_SPACING_DP\\.dp\\)").findAll(bus).count())
        assertFalse("页面不再残留 11dp 魔法间距", bus.contains("spacedBy(11.dp)"))
        assertTrue(bus.contains("GlassPalette.busRoleChipBg(selected)"))
        assertTrue(bus.contains("GlassPalette.busToggleRowRim(earbackEnabled)"))
        assertFalse("首页不再用 emoji 当图标", bus.contains("🎧"))
    }

    @Test fun controlsExposeRealSemantics() {
        assertTrue(bus.contains(".toggleable(value = earbackEnabled, interactionSource = press, indication = LocalIndication.current, role = Role.Switch)"))
        assertTrue(bus.contains("this.role = Role.Tab; this.selected = selected"))
        assertTrue(bus.contains("onClickLabel = if (running) \"停止变声\" else if (curRole == null) \"打开音色库\" else \"开始变声\""))
        assertTrue(bus.contains("onClickLabel = \"打开音色库\""))
        assertEquals("耳返行按列表行的高度", 1, Regex("heightIn\\(min = WhaleGroupPolicy\\.ROW_MIN_HEIGHT_DP\\.dp\\)").findAll(bus).count())
        assertEquals("速切胶囊占 40dp，热区由 Compose 补到 48dp", 1, Regex("heightIn\\(min = WhaleDialogPolicy\\.SLOT_DP\\.dp\\)").findAll(bus).count())
    }

    /** 视觉改版不得丢任何真实能力（零假按钮）。 */
    @Test fun everyCoreCapabilityIsStillWired() {
        for (wired in listOf(
            "vm.setHalActive(false)", "vm.setHalActive(true)", "micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)",
            "vm.setEarbackEnabled(!earbackEnabled)", "vm.pickVoice(role.modelId)", "onClick = onGoVmic",
            "BusLiveWaveAndMeters(", "BusSignalChainCard(", "BusLiveTelemetryCard(", "vm.openListening()",
            ".padding(contentPadding)", "{ onGoModel() }",
        )) assertTrue("缺少 $wired", bus.contains(wired))
    }

    @Test fun newColorsLiveInThePaletteAndNoBlurReturns() {
        assertFalse(Regex("Color\\.(White|Black)\\b").containsMatchIn(bus))
        assertFalse(bus.contains("Color(0x"))
        for (banned in listOf(".layerBackdrop(", "Haze", ".fadeVerticalEdges(", ".blur(", "!!")) assertFalse("禁止 $banned", bus.contains(banned))
        val palette = src("GlassPalette.kt")
        val section = palette.substringAfter("总线首页（阶段 2-3）").substringBefore("\n}")
        for (token in listOf("busCtaInk", "busCtaGlyphWell", "busCtaGlyphInk", "busCoverHalo", "busToggleRowSurface",
            "busToggleRowRim", "busToggleStateBg", "busToggleStateInk", "busRoleChipBg", "busRoleChipRim", "busRoleChipInk")) {
            assertTrue("缺少 token $token", section.contains("fun $token("))
        }
        assertFalse("首页 token 只能派生自皮肤基础色，不得新增裸 ARGB", section.contains("Color(0x"))
    }
}
