/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiFrameTelemetryTest {

    @Test
    fun emptyTrackerReportsUnmeasured() {
        val tracker = UiFrameTracker(capacity = 32)
        val summary = tracker.summary()
        assertEquals(0L, summary.totalFrames)
        assertNull(summary.p50Ms)
        assertNull(summary.p95Ms)
        assertNull(summary.maxMs)
        assertTrue(tracker.compactStatusLine().contains("未测"))
        assertTrue(tracker.formatMarkdownSection().contains("未测"))
    }

    @Test
    fun refreshRateUpdatesFrameBudgetAndJankClassificationAt120HzAnd60Hz() {
        val tracker120 = UiFrameTracker(capacity = 32)
        tracker120.updateRefreshRate(120f)
        // 120Hz budget = ~8.33ms: 6ms OK, 10ms jank, 18ms severe jank + >16.7ms
        tracker120.recordFrame(totalDurationNs = 6_000_000L)
        tracker120.recordFrame(totalDurationNs = 10_000_000L)
        tracker120.recordFrame(totalDurationNs = 18_000_000L)
        tracker120.recordFrame(totalDurationNs = 35_000_000L)

        val s120 = tracker120.summary()
        assertEquals(120f, s120.refreshHz, 0.01f)
        assertEquals(4L, s120.totalFrames)
        assertEquals(3L, s120.jankFrames)
        assertEquals(2L, s120.severeJankFrames)
        assertEquals(2L, s120.over16msFrames)
        assertEquals(1L, s120.over33msFrames)
        assertEquals(75.0, s120.jankRatePct, 0.01)

        val tracker60 = UiFrameTracker(capacity = 32)
        tracker60.updateRefreshRate(60f)
        tracker60.recordFrame(totalDurationNs = 10_000_000L) // OK at 60Hz
        tracker60.recordFrame(totalDurationNs = 18_000_000L) // jank at 60Hz
        val s60 = tracker60.summary()
        assertEquals(1L, s60.jankFrames)
        assertEquals(50.0, s60.jankRatePct, 0.01)
    }

    @Test
    fun boundedRingRetainsLatestFramesAndComputesPercentiles() {
        val tracker = UiFrameTracker(capacity = 5)
        // Write 8 frames; only last 5 (10, 12, 14, 16, 20 ms) remain in ring.
        val durationsMs = listOf(100L, 90L, 80L, 10L, 12L, 14L, 16L, 20L)
        durationsMs.forEach { ms ->
            tracker.recordFrame(
                totalDurationNs = ms * 1_000_000L,
                layoutMeasureNs = ms * 200_000L,
                drawNs = ms * 300_000L,
                syncNs = ms * 100_000L,
                gpuIssueNs = ms * 250_000L,
                swapNs = ms * 150_000L,
            )
        }
        val s = tracker.summary()
        assertEquals(8L, s.totalFrames)
        assertEquals(5, s.retainedFrames)
        assertEquals(14.0, s.p50Ms!!, 0.01)
        assertEquals(100.0, s.maxMs!!, 0.01)
        assertTrue(s.drawP95Ms!! > 0.0)
    }

    @Test
    fun disabledToggleAndNonPositiveDurationsAreIgnored() {
        val tracker = UiFrameTracker(capacity = 16)
        tracker.recordFrame(totalDurationNs = 0L)
        tracker.recordFrame(totalDurationNs = -5_000_000L)
        assertEquals(0L, tracker.summary().totalFrames)

        tracker.enabled = false
        tracker.recordFrame(totalDurationNs = 12_000_000L)
        val s = tracker.summary()
        assertFalse(s.enabled)
        assertEquals(0L, s.totalFrames)
        assertTrue(tracker.compactStatusLine().contains("已关闭"))
    }

    @Test
    fun resetClearsAllFrameStatistics() {
        val tracker = UiFrameTracker(capacity = 16)
        tracker.updateRefreshRate(120f)
        tracker.recordFrame(totalDurationNs = 20_000_000L)
        assertEquals(1L, tracker.summary().totalFrames)
        tracker.reset()
        val s = tracker.summary()
        assertEquals(0L, s.totalFrames)
        assertEquals(0L, s.jankFrames)
        assertNull(s.maxMs)
        assertEquals(120f, s.refreshHz, 0.01f)
    }

    @Test
    fun markdownSectionFormatsStageBreakdownsAndJankRates() {
        val tracker = UiFrameTracker(capacity = 16)
        tracker.updateRefreshRate(120f)
        tracker.recordFrame(
            totalDurationNs = 11_500_000L,
            layoutMeasureNs = 2_000_000L,
            drawNs = 3_500_000L,
            syncNs = 1_000_000L,
            gpuIssueNs = 4_000_000L,
            swapNs = 1_000_000L,
        )
        val md = tracker.formatMarkdownSection()
        assertTrue(md.contains("120.0 Hz"))
        assertTrue(md.contains("8.33 ms"))
        assertTrue(md.contains("gpuIssue="))
        assertTrue(md.contains("p95=11.50ms"))
    }
}
