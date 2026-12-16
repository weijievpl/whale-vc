/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 真机验收：报告第 4 节每条慢帧以相同 uptime 出现两次。环形读取无误，按帧 vsync 去重同一帧的重复回调。 */
class UiFrameDedupTest {

    @Test
    fun aRepeatedCallbackForTheSameFrameIsCountedOnce() {
        val t = UiFrameTracker(capacity = 32)
        t.updateRefreshRate(120f)
        t.recordFrame(totalDurationNs = 147_900_000L, deadlineNs = 16_600_000L, nowUptimeMs = 471_402_381L, intendedVsyncNs = 9_000_000_000L)
        t.recordFrame(totalDurationNs = 147_900_000L, deadlineNs = 16_600_000L, nowUptimeMs = 471_402_381L, intendedVsyncNs = 9_000_000_000L)
        t.recordFrame(totalDurationNs = 6_000_000L, deadlineNs = 16_600_000L, nowUptimeMs = 471_402_390L, intendedVsyncNs = 9_008_333_333L)
        val s = t.summary()
        assertEquals(2L, s.totalFrames)
        assertEquals("掉帧率不被重复回调抬高", 1L, s.deadlineMissFrames)
        assertEquals(1, s.slowFrames.size)
        assertEquals(1L, s.duplicateFramesDropped)
        val report = t.formatMarkdownSection()
        assertEquals("慢帧只出现一次", 1, Regex("uptime=471402381").findAll(report).count())
        assertTrue(report.contains("- 重复回调（同一帧回调两次，已去重）: 1"))
        t.reset()
        assertEquals(0L, t.summary().duplicateFramesDropped)
    }

    @Test
    fun distinctFramesAndUnknownVsyncAreNeverDropped() {
        val t = UiFrameTracker(capacity = 32)
        // 不同 vsync、相同耗时：是两帧。
        t.recordFrame(totalDurationNs = 60_000_000L, intendedVsyncNs = 1_000L, nowUptimeMs = 1L)
        t.recordFrame(totalDurationNs = 60_000_000L, intendedVsyncNs = 2_000L, nowUptimeMs = 2L)
        // 系统未提供 vsync（0）：不参与去重。
        t.recordFrame(totalDurationNs = 60_000_000L, nowUptimeMs = 3L)
        t.recordFrame(totalDurationNs = 60_000_000L, nowUptimeMs = 3L)
        val s = t.summary()
        assertEquals(4L, s.totalFrames)
        assertEquals(4, s.slowFrames.size)
        assertEquals(0L, s.duplicateFramesDropped)
    }

    @Test
    fun slowRingReadsEachRecordOnceInOrderAfterWrapAround() {
        val t = UiFrameTracker(capacity = 64)
        val n = UiFrameTracker.SLOW_FRAME_CAPACITY + 5
        for (i in 1..n) {
            t.recordFrame(totalDurationNs = 60_000_000L + i, intendedVsyncNs = i * 8_333_333L, nowUptimeMs = i.toLong())
        }
        val uptimes = t.summary().slowFrames.map { it.uptimeMs }
        assertEquals("环满后保留最近 ${UiFrameTracker.SLOW_FRAME_CAPACITY} 条，按时间顺序、无重复",
            ((n - UiFrameTracker.SLOW_FRAME_CAPACITY + 1)..n).map { it.toLong() }, uptimes)
    }

    @Test
    fun monitorPassesTheFrameIdentityAndRegistersOncePerWindow() {
        val src = File("src/main/java/com/rvc/app/UiFrameTelemetry.kt").readText().replace("\r\n", "\n")
        val attach = src.substringAfter("fun attach(window: Window").substringBefore("fun detach(window: Window)")
        assertTrue(attach.contains("intendedVsyncNs = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)"))
        assertTrue("同一 Window 只注册一次", attach.contains("if (listeners.containsKey(window)) return"))
        val activity = File("src/main/java/com/rvc/app/RvcComposeActivity.kt").readText()
        assertEquals("Activity 只在 onResume 挂一次", 1, Regex(Regex.escape("AndroidUiFrameMonitor.attach(")).findAll(activity).count())
    }
}
