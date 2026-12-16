/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第一波 3：首页示波器与电平条 20Hz 真实时，只在绘制阶段读取，整页零重组。 */
class LiveLevelHistoryTest {

    private fun dbfs(db: Double): Float = 10.0.pow(db / 20.0).toFloat()

    @Test
    fun ringOrdersOldestToNewestAndWraps() {
        val h = LiveLevelHistory(points = 4)
        h.push(0f, .2f)
        h.push(0f, .4f)
        h.push(0f, .6f)
        assertEquals(listOf(0f, .2f, .4f, .6f), (0 until 4).map { h.outputAt(it) })
        h.push(0f, .7f)
        h.push(0f, .8f)
        assertEquals("写满后覆盖最旧的点", listOf(.4f, .6f, .7f, .8f), (0 until 4).map { h.outputAt(it) })
        // 输入走包络平滑：持续响时单调上升，但不会一步跳满。
        val e = LiveLevelHistory(points = 8)
        repeat(3) { e.push(.5f, 0f) }
        assertTrue(e.inputAt(5) < e.inputAt(6) && e.inputAt(6) < e.inputAt(7))
        assertTrue(e.inputAt(7) < .5f)
    }

    @Test
    fun meterAttacksInstantlyAndReleasesSmoothly() {
        val h = LiveLevelHistory()
        val loud = dbfs(-12.0)
        h.push(loud, loud)
        assertEquals("起音立即跟上", LiveLevelHistory.meterLevel(loud), h.inputMeter, 1e-6f)
        assertEquals(LiveLevelHistory.meterLevel(loud), h.outputMeter, 1e-6f)
        val before = h.inputMeter
        h.push(0f, 0f)
        assertTrue("回落平滑，不会一帧归零", h.inputMeter > 0f && h.inputMeter < before)
        repeat(20) { h.push(0f, 0f) }
        assertTrue("约 1 秒内落到底：${h.inputMeter}", h.inputMeter < .01f)
    }

    @Test
    fun peakHoldsThenDecaysAndSilenceClearsIt() {
        val h = LiveLevelHistory()
        val loud = dbfs(-12.0)
        val quiet = dbfs(-30.0)
        h.push(loud, 0f)
        val peak = h.inputPeak
        repeat(LiveLevelHistory.PEAK_HOLD_SAMPLES) { h.push(quiet, 0f) }
        assertEquals("保持期内峰值不动", peak, h.inputPeak, 0f)
        h.push(quiet, 0f)
        assertTrue("保持期后缓慢回落", h.inputPeak < peak && h.inputPeak >= LiveLevelHistory.meterLevel(quiet))
        h.push(0f, 0f)
        assertEquals("静音立即归零，绝不残留假峰值", 0f, h.inputPeak, 0f)
    }

    @Test
    fun edgeWindowFeathersBothEndsWithoutOffscreenMask() {
        val n = 64
        assertEquals(0f, LiveLevelHistory.edgeWindow(0, n), 0f)
        assertEquals(0f, LiveLevelHistory.edgeWindow(n - 1, n), 0f)
        assertEquals(1f, LiveLevelHistory.edgeWindow(n / 2, n), 0f)
        var last = -1f
        for (k in 0..6) {
            val w = LiveLevelHistory.edgeWindow(k, n)
            assertTrue("左端羽化单调上升", w >= last)
            assertEquals("两端对称", w, LiveLevelHistory.edgeWindow(n - 1 - k, n), 1e-6f)
            last = w
        }
    }

    @Test
    fun invalidSamplesAreSanitizedAndResetClearsEverything() {
        val h = LiveLevelHistory(points = 8)
        h.push(Float.NaN, 2f)
        assertEquals(0f, h.latestInput, 0f)
        assertEquals(1f, h.latestOutput, 0f)
        h.push(-1f, .5f)
        assertEquals(0f, h.latestInput, 0f)
        h.reset()
        assertEquals(0f, h.latestOutput, 0f)
        assertEquals(0f, h.outputMeter, 0f)
        assertEquals(0f, h.outputPeak, 0f)
        assertTrue((0 until 8).all { h.outputAt(it) == 0f && h.inputAt(it) == 0f })
    }

    @Test
    fun displayMappingsMatchLegacyScopeAndMeterScale() {
        assertEquals(0f, LiveLevelHistory.meterLevel(0f), 0f)
        assertEquals(0f, LiveLevelHistory.meterLevel(.001f), 0f)
        assertEquals(1f, LiveLevelHistory.meterLevel(dbfs(-10.0)), .01f)
        assertEquals(0f, LiveLevelHistory.displayGain(1e-6f), 0f)
        assertEquals(1f, LiveLevelHistory.displayGain(dbfs(-20.0)), 1e-4f)
        assertEquals(kotlin.math.sqrt(.5f), LiveLevelHistory.displayGain(dbfs(-40.0)), 1e-3f)
    }

    @Test
    fun scopeAndMetersReadTheTickOnlyInTheDrawPhase() {
        val widgets = File("src/main/java/com/rvc/app/GlassWidgets.kt").readText().replace("\r\n", "\n")
        val scope = widgets.substring(widgets.indexOf("fun WaveCanvas("), widgets.indexOf("fun levelToDb("))
        assertTrue(scope.contains(".drawWithCache {"))
        val drawIdx = scope.indexOf("onDrawBehind {")
        assertTrue("示波器只在绘制阶段读节拍", drawIdx >= 0 && scope.indexOf("drawTick.intValue") > drawIdx)
        for (banned in listOf("CompositingStrategy.Offscreen", "BlendMode.DstIn", "LaunchedEffect", "rememberUpdatedState", "Haze", "RenderEffect")) {
            assertFalse("示波器不得出现 $banned", scope.contains(banned))
        }
        val barStart = widgets.indexOf("fun LevelBar(")
        val bar = widgets.substring(barStart, widgets.indexOf("\n}\n", barStart))
        val canvasIdx = bar.indexOf("Canvas(")
        assertTrue("电平条只在绘制阶段读节拍", canvasIdx >= 0 && bar.indexOf("drawTick.intValue") > canvasIdx)
        assertFalse("电平条不再在组合里逐帧动画", bar.contains("animateFloatAsState") || bar.contains("LaunchedEffect"))
    }

    @Test
    fun busSamplesTwentyHzOnlyWhileVisibleAndNeverRecomposesThePage() {
        assertEquals("20Hz", 50L, LiveLevelHistory.SAMPLE_INTERVAL_MS)
        assertEquals("dB 文案 4Hz", 250L, LiveLevelHistory.SAMPLE_INTERVAL_MS * LiveLevelHistory.DB_TEXT_EVERY_SAMPLES)
        val bus = File("src/main/java/com/rvc/app/GlassBusScreen.kt").readText().replace("\r\n", "\n")
        assertTrue("只在本页可见（RESUMED）时采样", bus.contains("repeatOnLifecycle(Lifecycle.State.RESUMED)"))
        assertTrue(bus.contains("history.push(AppAudioPreview.inputLevel, AppAudioPreview.outputLevel)"))
        assertFalse("不再经 ViewModel 每秒一次的电平", bus.contains("vm.inputLevel") || bus.contains("vm.outputLevel"))
        assertFalse("首页只写节拍、绝不在组合里读它", Regex("drawTick\\.intValue(?!\\+\\+)").containsMatchIn(bus))
        assertTrue("dB 数字单独成叶", bus.contains("private fun MeterDbText("))
        val preview = File("src/main/java/com/rvc/app/AppAudioPreview.kt").readText()
        assertFalse("不改音频主链路", preview.contains("LiveLevelHistory"))
        assertTrue(preview.contains("@Volatile var inputLevel: Float"))
    }
}
