/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** P1：帧遥测按系统 DEADLINE 判定掉帧、补采排队 / 输入 / 动画 / GPU、慢帧记录页面与最近操作。 */
class UiFrameDeadlineTest {

    @Test
    fun deadlineMissIsCountedSeparatelyFromTheOldBudgetRule() {
        val t = UiFrameTracker(capacity = 32)
        t.updateRefreshRate(120f)
        // 真机常见形态：总耗时 10.95ms 超过 8.33ms 单帧预算，但没超过系统给的 16.6ms 时限。
        repeat(8) { t.recordFrame(totalDurationNs = 10_950_000L, deadlineNs = 16_600_000L) }
        t.recordFrame(totalDurationNs = 17_680_000L, deadlineNs = 16_600_000L)
        t.recordFrame(totalDurationNs = 6_000_000L, deadlineNs = 16_600_000L)
        val s = t.summary()
        assertEquals("旧口径：总耗时 > 单帧预算", 9L, s.jankFrames)
        assertEquals("新口径：总耗时 > DEADLINE", 1L, s.deadlineMissFrames)
        assertEquals(10.0, s.deadlineMissRatePct, 0.01)
        assertEquals(16.6, s.deadlineP50Ms ?: 0.0, 0.01)
    }

    @Test
    fun missingDeadlineFallsBackToTheFrameBudget() {
        val t = UiFrameTracker(capacity = 8)
        t.updateRefreshRate(120f)
        t.recordFrame(totalDurationNs = 9_000_000L) // API < 31：DEADLINE 不可用
        t.recordFrame(totalDurationNs = 8_000_000L)
        assertEquals(1L, t.summary().deadlineMissFrames)
        assertEquals(8.33, t.summary().deadlineP50Ms ?: 0.0, 0.01)
    }

    @Test
    fun newStagesAreReportedAndShownInTheReport() {
        val t = UiFrameTracker(capacity = 8)
        t.updateRefreshRate(120f)
        t.recordFrame(totalDurationNs = 12_000_000L, unknownDelayNs = 4_000_000L, inputNs = 300_000L,
            animationNs = 700_000L, gpuNs = 3_000_000L, deadlineNs = 16_600_000L)
        val s = t.summary()
        assertEquals(4.0, s.unknownDelayP95Ms ?: 0.0, 0.01)
        assertEquals(0.3, s.inputP95Ms ?: 0.0, 0.01)
        assertEquals(0.7, s.animationP95Ms ?: 0.0, 0.01)
        assertEquals(3.0, s.gpuP95Ms ?: 0.0, 0.01)
        val md = t.formatMarkdownSection()
        assertTrue(md.contains("掉帧（总耗时 > 系统 DEADLINE）"))
        assertTrue(md.contains("旧口径（对照）"))
        assertTrue(md.contains("unknownDelay=4.00ms"))
        assertTrue(t.compactStatusLine().contains("超时限"))
    }

    @Test
    fun slowFramesCarryPageAndLastActionAndStayBounded() {
        UiFrameContext.resetForTest()
        val t = UiFrameTracker(capacity = 64)
        t.updateRefreshRate(120f)
        UiFrameContext.notePage("设置", nowUptimeMs = 1_000L)
        UiFrameContext.noteAction("开始变声", nowUptimeMs = 2_000L)
        t.recordFrame(totalDurationNs = 417_320_000L, nowUptimeMs = 2_150L)
        t.recordFrame(totalDurationNs = 30_000_000L, nowUptimeMs = 2_200L) // 不算慢帧
        val slow = t.summary().slowFrames
        assertEquals(1, slow.size)
        assertEquals("设置", slow[0].page)
        assertEquals("开始变声", slow[0].lastAction)
        assertEquals(150L, slow[0].sinceActionMs)
        assertTrue(t.formatMarkdownSection().contains("最近操作=开始变声"))
        repeat(40) { t.recordFrame(totalDurationNs = 60_000_000L, nowUptimeMs = 3_000L + it) }
        assertEquals("慢帧环有界", UiFrameTracker.SLOW_FRAME_CAPACITY, t.summary().slowFrames.size)
        t.reset()
        assertTrue(t.summary().slowFrames.isEmpty())
        UiFrameContext.resetForTest()
    }

    @Test
    fun bridgeAndContextWritersAreWired() {
        val root = File("src/main/java/com/rvc/app")
        val bridge = File(root, "UiFrameTelemetry.kt").readText()
        for (metric in listOf("FrameMetrics.DEADLINE", "FrameMetrics.GPU_DURATION", "FrameMetrics.UNKNOWN_DELAY_DURATION",
            "FrameMetrics.INPUT_HANDLING_DURATION", "FrameMetrics.ANIMATION_DURATION")) {
            assertTrue("缺少 $metric", bridge.contains(metric))
        }
        assertTrue("DEADLINE / GPU_DURATION 只在 API 31+ 读取",
            Regex("Build\\.VERSION_CODES\\.S\\) metrics\\.getMetric\\(FrameMetrics\\.DEADLINE\\)").containsMatchIn(bridge))
        val shell = File(root, "GlassAppShell.kt").readText()
        assertTrue(shell.contains("UiFrameContext.notePage(pages[current].label"))
        assertTrue(File(root, "RvcViewModel.kt").readText().contains("UiFrameContext.noteAction(if (active) \"开始变声\" else \"停止变声\""))
    }
}
