/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.AudioPanelTokens
import com.rvc.app.RackGeometry
import com.rvc.app.ui.design.WhaleTokens
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 录音机式声纹标定的纯 JVM 部件：计时、波形环、柱高、刻度与卡片摘要。 */
class RecorderSheetModelTest {

    /** 界面就是这样一格一格摆出来的。 */
    private fun clock(ms: Long): String = (0 until RecorderClock.SLOTS).joinToString("") { RecorderClock.GLYPHS[RecorderClock.glyphAt(ms, it)].toString() }

    @Test
    fun theClockAndTicksUseFixedWidthDigits() {
        assertEquals("00:00.00", clock(0L))
        assertEquals("00:05.00", clock(5_000L))
        assertEquals("01:01.23", clock(61_234L))
        assertEquals("负数不出现", "00:00.00", clock(-40L))
        for (ms in 0L..130_000L step 37L) {
            assertEquals(String.format(Locale.US, "%02d:%02d.%02d", ms / 60_000L, (ms / 1_000L) % 60L, (ms / 10L) % 100L), clock(ms))
        }
        assertEquals("01:05", RecorderClock.tickLabel(65))
        assertEquals("播放头左侧 2 秒内第一个整秒", 4, RecorderClock.firstTickSecond(5_400L, 2_000L))
        assertEquals("刚开始从 00:00 画起", 0, RecorderClock.firstTickSecond(500L, 2_000L))
    }

    @Test
    fun theWaveformRingKeepsTheNewestLevelsWithoutAllocating() {
        val ring = WaveformRing(capacity = 4)
        assertEquals(0f, ring.fromNewest(0), 0f)
        for (i in 1..6) ring.push(i / 10f, i * 40_000_000L)
        assertEquals(6, ring.count)
        assertEquals(0.6f, ring.fromNewest(0), 1e-6f)
        assertEquals("环满后最旧的被覆盖", 0.3f, ring.fromNewest(3), 1e-6f)
        assertEquals("超出容量返回 0", 0f, ring.fromNewest(4), 0f)
        assertEquals("从头数也找得到", listOf(0f, 0.3f, 0.6f, 0f), listOf(1, 2, 5, 6).map(ring::at))
        assertEquals(0f, ring.at(-1), 0f)
        assertEquals(240_000_000L, ring.lastPushNanos)
        ring.push(Float.NaN, 1L)
        ring.push(3f, 2L)
        assertEquals("异常值归零 / 夹到 1", 1f, ring.fromNewest(0), 0f)
        assertEquals(0f, ring.fromNewest(1), 0f)
        ring.clear()
        assertEquals(0, ring.count)
    }

    @Test
    fun barsFollowDecibelsSoQuietSpeechStillMoves() {
        assertEquals(VoiceCalibrationLevel.MIN_BAR, VoiceCalibrationLevel.barFraction(0f), 0f)
        assertEquals(VoiceCalibrationLevel.MIN_BAR, VoiceCalibrationLevel.barFraction(Float.NaN), 0f)
        assertEquals("0dB 顶满", 1f, VoiceCalibrationLevel.barFraction(1f), 1e-6f)
        assertEquals("−30dB 半高", 0.5f, VoiceCalibrationLevel.barFraction(0.0316228f), 1e-3f)
        assertEquals("40ms 一格 = 48kHz 下 1920 样本", 1_920, VoiceCalibrationLevel.CHUNK_MS * 48)
        assertEquals(VoiceCalibrationLevel.CHUNK_SAMPLES, VoiceCalibrationLevel.CHUNK_MS * com.rvc.app.VoiceCalibrationCapture.SAMPLE_RATE / 1000)
    }

    @Test
    fun theCardSummaryShowsTheFullRangeOnOneShortLine() {
        val bass = VoiceProfile(VoiceProfile.Mode.QUICK, 80f, 98f, 118f, 0.6f, -24f, 12f, -9f, null, 1L)
        assertEquals("98 Hz · 区间 80–118 Hz · 快标", VoiceprintCard.rangeLine(bass))
        assertTrue(VoiceprintCard.rangeLine(null).startsWith("还没建立"))
        assertEquals("开始录制", VoiceprintCard.primaryLabel(null))
        assertEquals("重新标定", VoiceprintCard.primaryLabel(bass))
        // 360dp 宽的卡片里四格等分：最长的「磁性男」和「245 Hz」都放得下，不省略、不折行。
        val cell = (360f - 2 * RackGeometry.PAGE_SIDE_PADDING_DP - 2 * AudioPanelTokens.CardPaddingDp) / VoiceprintCard.TARGETS.size
        assertEquals(4, VoiceprintCard.TARGETS.size)
        for ((label, hz) in VoiceprintCard.TARGETS) {
            assertTrue(label, label.length * WhaleTokens.Type.callout <= cell - 8f)
            assertTrue("$hz Hz", "$hz Hz".length * WhaleTokens.Type.micro * .6f <= cell - 8f)
        }
    }
}
