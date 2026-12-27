/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** T-121：导出的帧报告按页面分开算。原来只有最近几秒的总数，走到诊断页时量到的永远是设置页自己。 */
class UiFramePageTest {
    @Before fun fresh() = UiFrameContext.resetForTest()

    @After fun leaveNothingBehind() = UiFrameContext.resetForTest()

    private fun ms(value: Double) = (value * 1_000_000).toLong()

    private fun UiFrameTracker.frames(page: String, count: Int, totalMs: Double, deadlineMs: Double = 16.6) {
        UiFrameContext.notePage(page, 0L)
        repeat(count) { recordFrame(totalDurationNs = ms(totalMs), deadlineNs = ms(deadlineMs)) }
    }

    @Test
    fun aPageKeepsItsNumbersAfterTheRingHasMovedOn() {
        val t = UiFrameTracker()
        t.updateRefreshRate(120f)
        t.frames("音色", 990, 6.1)
        t.frames("音色", 10, 20.0)
        // 走到诊断页这一路，最近几秒的环里早就只剩设置页。
        t.frames("设置", UiFrameTracker.DEFAULT_CAPACITY + 1, 3.0)
        val s = t.summary()
        assertEquals("环里只剩设置页", 3.0, s.p99Ms!!, 0.001)
        assertEquals(listOf("音色", "设置"), s.pages.map { it.page })
        val library = s.pages.first()
        assertEquals(1_000L, library.frames)
        assertEquals("超过系统时限的十帧还在", 10L, library.deadlineMissFrames)
        assertEquals(1.0, library.deadlineMissRatePct, 0.001)
        assertEquals("0.25 ms 一格，取上沿", 6.25, library.p50Ms, 0.001)
        assertEquals(20.0, library.maxMs, 0.001)
        assertEquals("各页加起来就是总数", s.totalFrames, s.pages.sumOf { it.frames })
        val report = t.formatMarkdownSection()
        assertTrue(report, report.contains("  - 音色: 帧=1000 | 掉帧=10 (1.00%) | p50=6.25ms | p95=6.25ms | p99=6.25ms | max=20.00ms\n"))
        assertTrue(report, report.contains("  - 设置: 帧=513 | 掉帧=0 (0.00%)"))
    }

    @Test
    fun percentilesStayWithinOneStepOfTheExactOnes() {
        val t = UiFrameTracker(capacity = UiFrameTracker.MAX_CAPACITY)
        UiFrameContext.notePage("机架", 0L)
        val random = java.util.Random(121)
        repeat(3_000) { t.recordFrame(totalDurationNs = ms(2.0 + random.nextDouble() * 30.0)) }
        val s = t.summary()
        val page = s.pages.single()
        for ((exact, binned) in listOf(s.p50Ms!! to page.p50Ms, s.p95Ms!! to page.p95Ms, s.p99Ms!! to page.p99Ms)) {
            assertTrue("$binned 应当在 $exact 之上、不超过一格", binned >= exact && binned - exact <= 0.25 + 1e-9)
        }
        assertEquals(s.maxMs!!, page.maxMs, 0.0)
    }

    @Test
    fun oneLongFreezeDoesNotDragThePercentilesUp() {
        val t = UiFrameTracker()
        t.frames("总线", 94, 16.0)
        t.frames("总线", 5, 70.0)
        t.frames("总线", 1, 2_751.0)
        val page = t.summary().pages.single()
        assertEquals(16.25, page.p50Ms, 0.001)
        assertEquals("第 95 帧是 70 ms，不能写成 2751", 64.0, page.p95Ms, 0.0)
        assertEquals(64.0, page.p99Ms, 0.0)
        assertEquals("最长的一帧单独记着，是准的", 2_751.0, page.maxMs, 0.0)
        assertEquals(6L, page.longFrames)
        assertEquals(listOf(false, true, true), listOf(.50, .95, .99).map(page::atLeast))
        val report = t.formatMarkdownSection()
        assertTrue(report, report.contains("| p50=16.25ms | p95=≥64.00ms | p99=≥64.00ms | max=2751.00ms | ≥64.00ms=6 帧\n"))
    }

    @Test
    fun theEdgeBetweenMeasuredAndLongFramesIsSharp() {
        val t = UiFrameTracker()
        t.frames("音色", 1, 63.9)
        val under = t.summary().pages.single()
        assertEquals("没到 64 ms 的照实报", 63.9, under.p99Ms, 0.0)
        assertFalse(under.atLeast(.99) || under.longFrames > 0L)
        t.reset()
        t.frames("音色", 3, 64.0)
        val over = t.summary().pages.single()
        assertEquals(3L, over.longFrames)
        assertTrue(over.atLeast(.50))
        assertEquals(64.0, over.p50Ms, 0.0)
        t.frames("音色", 97, 8.0)
        val mixed = t.summary().pages.single()
        assertEquals("三帧长的只占到 98 分位往上", listOf(false, true), listOf(.95, .99).map(mixed::atLeast))
        assertEquals(8.25, mixed.p95Ms, 0.001)
    }

    @Test
    fun onlyRealFramesOfNamedPagesAreCountedAndTheTableStaysShort() {
        val t = UiFrameTracker()
        t.recordFrame(totalDurationNs = ms(9.0))
        assertEquals(1L, t.summary().totalFrames)
        assertTrue("还没进页面的帧只算进总数", t.summary().pages.isEmpty())
        assertFalse(t.formatMarkdownSection().contains("分页"))
        UiFrameContext.notePage("总线", 0L)
        repeat(2) { t.recordFrame(totalDurationNs = ms(9.0), intendedVsyncNs = 77L) }
        assertEquals("同一帧回调两次只算一次", 1L, t.summary().pages.single().frames)
        for (i in 1..20) t.frames("第 $i 页", 1, 4.0)
        assertEquals(UiFrameTracker.MAX_PAGES, t.summary().pages.size)
        assertTrue("能打开的页面都放得下", GlassTab.reachable.size <= UiFrameTracker.MAX_PAGES)
        t.reset()
        assertTrue(t.summary().pages.isEmpty())
    }

    @Test
    fun recordingAFrameAllocatesNothing() {
        val source = File("src/main/java/com/rvc/app/UiFrameTelemetry.kt").readText().replace("\r\n", "\n")
        val lookup = source.substringAfter("private fun framesOf(page: String)").substringBefore("\n    }\n")
        assertTrue("按下标找，不建迭代器", lookup.contains("for (i in pageFrames.indices) if (pageFrames[i].page == page) return pageFrames[i]"))
        val record = source.substringAfter("fun record(totalNs: Long, overDeadline: Boolean) {").substringBefore("\n    }\n")
        for (made in listOf("listOf", "arrayOf", ".map", "copy(", "String", "\"")) assertFalse(made, record.contains(made))
    }
}
