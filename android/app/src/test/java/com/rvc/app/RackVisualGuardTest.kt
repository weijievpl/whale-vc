package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 阶段 2-3（第 2 页 · 机架）：几何 / 滑杆数学 / 语义 / 色值 / 能力接线守卫。 */
class RackVisualGuardTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }

    private val rack by lazy { src("GlassRackScreen.kt") }

    @Test fun geometryIsSharedWithLibraryAndHome() {
        assertEquals(ModelLibraryGeometry.PAGE_SIDE_PADDING_DP, RackGeometry.PAGE_SIDE_PADDING_DP, 0f)
        assertEquals(ModelLibraryGeometry.GRID_SPACING_DP, RackGeometry.SECTION_SPACING_DP, 0f)
        assertEquals(BusHomeGeometry.CARD_PADDING_DP, RackGeometry.CARD_PADDING_DP, 0f)
        assertEquals(ModelLibraryGeometry.TOUCH_TARGET_DP, RackGeometry.TOUCH_TARGET_DP, 0f)
        assertTrue("滑杆画布本身就是 ≥48dp 触控区", RackGeometry.SLIDER_HEIGHT_DP >= 48f)
        assertEquals("音频子卡间距与机架卡片间距一致", RackGeometry.SECTION_SPACING_DP.toInt(), AudioPanelTokens.GroupGapDp)
        assertEquals(RackGeometry.CARD_PADDING_DP.toInt(), AudioPanelTokens.CardPaddingDp)
    }

    @Test fun sliderMathMapsTouchToValueAndClamps() {
        // 宽 220px、两端各留 10px：可用 200px。
        assertEquals(20f, RackSliderMath.valueAt(10f, 220f, 10f, 20f, 300f)!!, 1e-4f)
        assertEquals(300f, RackSliderMath.valueAt(210f, 220f, 10f, 20f, 300f)!!, 1e-4f)
        assertEquals(160f, RackSliderMath.valueAt(110f, 220f, 10f, 20f, 300f)!!, 1e-4f)
        assertEquals("越界钳位", 20f, RackSliderMath.valueAt(-50f, 220f, 10f, 20f, 300f)!!, 1e-4f)
        assertEquals(300f, RackSliderMath.valueAt(999f, 220f, 10f, 20f, 300f)!!, 1e-4f)
        assertNull("宽度未知不写回", RackSliderMath.valueAt(50f, 0f, 10f, 20f, 300f))
        assertNull("量程非法不写回", RackSliderMath.valueAt(50f, 220f, 10f, 5f, 5f))
        assertEquals(.5f, RackSliderMath.fraction(0f, -12f, 12f), 1e-6f)
        assertEquals(0f, RackSliderMath.fraction(-99f, -12f, 12f), 0f)
    }

    @Test fun sliderSnapStepsAndFormatMatchTheRackControls() {
        assertEquals(125f, RackSliderMath.snap(123.4f, 20f, 300f, 5f), 1e-4f)
        assertEquals(-12f, RackSliderMath.snap(-40f, -12f, 12f, .5f), 1e-4f)
        assertEquals(2.5f, RackSliderMath.snap(2.6f, 1f, 10f, .5f), 1e-4f)
        assertEquals("高通 20–300Hz 步进 5", 55, RackSliderMath.steps(20f, 300f, 5f))
        assertEquals("EQ ±12dB 步进 0.5", 47, RackSliderMath.steps(-12f, 12f, .5f))
        assertEquals(0, RackSliderMath.steps(0f, 1f, 0f))
        assertEquals("+3.5 dB", RackSliderMath.format(3.5f, 1, " dB", showPlus = true))
        assertEquals("-6.0 dB", RackSliderMath.format(-6f, 1, " dB", showPlus = true))
        assertEquals("120 Hz", RackSliderMath.format(120f, 0, " Hz", showPlus = false))
        assertEquals("3.0:1", RackSliderMath.format(3f, 1, ":1", showPlus = false))
    }

    @Test fun slidersAndHeadersExposeRealSemantics() {
        val range = src("WhaleSlider.kt").substringAfter("internal fun WhaleSlider(")
        assertTrue(range.contains("progressBarRangeInfo = ProgressBarRangeInfo(shown, min..max, RackSliderMath.spokenSteps(min, max, step))"))
        assertTrue("读屏可直接调参", range.contains("setProgress { target ->"))
        assertTrue(range.contains("contentDescription = label"))
        assertTrue(range.contains("stateDescription = valueText"))
        assertTrue("点按即跳到对应值", range.contains("detectTapGestures"))
        assertTrue("整条就是触控区", range.contains("height: Dp = RackGeometry.SLIDER_HEIGHT_DP.dp,") && range.contains(".height(height)"))
        assertFalse("滑杆不再只有 32dp，也不自己改高度", range.contains(".height(32.dp)") || range.substringBefore("internal fun SlideBar(").contains("height ="))
        val slider = rack.substringAfter("private fun RackSlider(")
        assertTrue("标题行不重复朗读", slider.contains("Modifier.clearAndSetSemantics { }"))
        assertTrue(slider.contains("valueRange = min..max,") && slider.contains("step = step,") && slider.contains("onValueChange = onWrite,"))
        assertTrue(rack.contains("stateDescription = if (expertExpanded) \"已展开\" else \"已收起\""))
        assertTrue(rack.contains("onClickLabel = if (expertExpanded) \"收起专业参数\" else \"展开专业参数\""))
        val switch = rack.substringAfter("fun GlassSwitch(").substringBefore("private fun RackChain(")
        assertTrue(switch.contains("role = Role.Switch") && switch.contains(".height(48.dp)"))
    }

    @Test fun rackUsesSharedRhythmAndNoOffscreenLayers() {
        assertTrue(rack.contains(".padding(horizontal = RackGeometry.PAGE_SIDE_PADDING_DP.dp)"))
        assertTrue(rack.contains("Arrangement.spacedBy(RackGeometry.SECTION_SPACING_DP.dp)"))
        assertFalse("页面不再残留 10dp 魔法间距", rack.contains("verticalArrangement = Arrangement.spacedBy(10.dp)"))
        assertFalse("卡片不再残留 16dp 魔法内边距", rack.contains("padding(horizontal = 16.dp, vertical = 14.dp)"))
        for (banned in listOf(".fadeHorizontalEnd(", ".fadeVerticalEdges(", ".layerBackdrop(", "Haze", ".blur(", "CompositingStrategy.Offscreen", "!!")) {
            assertFalse("机架页禁止 $banned", rack.contains(banned))
        }
    }

    @Test fun rackColorsLiveInThePalette() {
        for (file in listOf("GlassRackScreen.kt", "AudioExperiencePanel.kt")) {
            val text = src(file)
            assertFalse("$file 不得再有 Color.White/Black", Regex("Color\\.(White|Black)\\b").containsMatchIn(text))
            assertFalse(text.contains("Color(0x"))
        }
        val palette = src("GlassPalette.kt")
        val section = palette.substringAfter("机架页（阶段 2-3 第 2 页）").substringBefore("\n}")
        for (token in listOf("switchTrackOffBottom", "switchOnMark", "switchThumbShadowAmbient", "switchThumbShadowSpot",
            "rackCurveKnot", "sliderGroove", "rackSliderThumbShadow", "vinylGroove", "vinylSpindle")) {
            assertTrue("缺少 token $token", section.contains("fun $token("))
        }
        assertFalse(section.contains("Color(0x"))
    }

    /** 视觉改版不得丢任何真实控制（零假按钮）。 */
    @Test fun everyRackControlIsStillWired() {
        for (wired in listOf(
            "vm.setRackEnabled(it)", "vm.setHighpassOn(it)", "vm.setHighpassHz(it)", "vm.setGateOn(it)", "vm.setGateThresholdDb(it)",
            "vm.setEqOn(it)", "vm.setEqGain(i, it)", "vm.setCompOn(it)", "vm.setCompThresholdDb(it)", "vm.setCompRatio(it)",
            // 第一波 2：页头状态胶囊统一为 GlobalChannelPill，点按打开通道抽屉（原先跳回首页）。
            // 【声学 B3】点预设改由 ViewModel.applyRackPreset 一次套用（safeParams 校验随之挪进 ViewModel）。
            // 场景预设卡：点预设经 vm.applyScenePreset 一步套用（纯机架预设内部仍走 applyRackPreset）。
            "vm.setCompMakeupDb(it)", "vm.applyScenePreset(it)", "GlobalChannelPill(vm, onClick = onGoVmic)", "AudioExperiencePanel(",
        )) assertTrue("缺少 $wired", rack.contains(wired))
        assertTrue("预设仍经 safeParams 校验", src("RvcViewModel.kt").substringAfter("fun applyRackPreset(").contains("EchidnaRackPresets.safeParams(preset)"))
        val panel = src("AudioExperiencePanel.kt")
        for (wired in listOf("library.play(slot, SoundPadPolicy.modeOf(library.duckMask.value, slot))", "library.stopAll()", "vinyl.changeVolume(it)",
            "vinyl.setLooping(it)", "AudioMixBus.loadVadModel(vadModel)", "control.choose(DenoiseLevel.entries[it])", "control::setTailGate")) {
            assertTrue("音频面板缺少 $wired", panel.contains(wired))
        }
    }
}
