/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-215：声卡那头的有效缓冲，和播放环加起来一共还有多少没播。 */
class TrackGaugeTest {
    private val gauge = TrackGauge(48_000)

    @Test fun nothingIsClaimedBeforeTheTrackIsOpened() {
        assertEquals("未测", gauge.describe())
        gauge.opened(capacity = 0, effective = -3, burst = 0)
        assertEquals("负值和零都是没问到", "未测", gauge.describe())
    }

    /** 声音从声卡挪到播放环，总数不变：只看有效缓冲会以为快了 80 毫秒。 */
    @Test fun movingSoundBetweenTheTwoQueuesDoesNotLookFaster() {
        gauge.opened(capacity = 9_600, effective = 9_600, burst = 192)
        gauge.sample(effective = 9_600, written = 48_000, head = 48_000 - 9_600, queued = 1_920)
        val before = gauge.unplayed
        gauge.sample(effective = 5_760, written = 96_000, head = 96_000 - 5_760, queued = 1_920 + 3_840)
        assertEquals(before, gauge.unplayed)
        assertEquals("有效缓冲确实小了", 5_760, gauge.effectiveFrames)
        assertEquals("刚建好时的不跟着变", 9_600, gauge.openedFrames)
        gauge.sample(effective = 5_760, written = 144_000, head = 144_000 - 5_760, queued = 960)
        assertEquals(6_720, gauge.unplayed)
        assertEquals(6_720, gauge.leastUnplayed)
        assertEquals(11_520, gauge.mostUnplayed)
        assertTrue(gauge.describe(), gauge.describe().contains("有效缓冲 5760 帧/120.0ms，刚建好时 9600 帧/200.0ms，容量 9600 帧/200.0ms，声卡一次取 192 帧/4.0ms"))
        assertTrue(gauge.describe().contains("现在 140.0ms，最少 140.0ms，最多 240.0ms"))
    }

    /** 播放位置是 32 位的，放半天就变成负数，再过半天从零重来。 */
    @Test fun thePlaybackPositionMayWrapAround() {
        gauge.opened(capacity = 9_600, effective = 9_600, burst = 192)
        val half = 1L shl 31
        gauge.sample(9_600, written = half + 4_000, head = (half + 1_000).toInt(), queued = 0)
        assertEquals(3_000, gauge.unplayed)
        val whole = 1L shl 32
        gauge.sample(9_600, written = whole + 100, head = -1_900, queued = 0)
        assertEquals("写的已经绕过去，放的还没有", 2_000, gauge.unplayed)
        gauge.sample(9_600, written = whole * 3 + 5_000, head = 4_500, queued = 10)
        assertEquals(510, gauge.unplayed)
    }

    @Test fun aReadingThatCannotBeTrueIsSkipped() {
        gauge.opened(capacity = 9_600, effective = 9_600, burst = 192)
        gauge.sample(9_600, written = 10_000, head = 9_000, queued = 500)
        gauge.sample(9_600, written = 100_000, head = 1_000, queued = 500)
        assertEquals("声卡里不可能装得下比容量还多的", 1_500, gauge.mostUnplayed)
        gauge.sample(9_600, written = 1_000, head = 1_200, queued = 500)
        assertEquals("放的比写的还多，也不可能", 1_500, gauge.unplayed)
        assertFalse(gauge.describe().contains("未测"))
    }
}
