/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 音色卡上的声纹线：同一个音色总是同一条，不同的认得出；放着的时候跟着真实进度走。 */
class VoiceWaveTest {
    private val names = (1..200).map { "音色 $it" } + listOf("温柔女声", "沉稳男声", "", "?")

    @Test fun oneVoiceAlwaysDrawsTheSameLine() {
        assertArrayEquals(VoiceWave.bars("温柔女声", 60), VoiceWave.bars("温柔女声", 60), 0f)
        assertArrayEquals("文件名与整理过的显示名是同一个音色", VoiceWave.bars("yinlai_female_bright", 60), VoiceWave.bars("yinlai female bright", 60), 0f)
    }

    @Test fun everyBarIsVisibleAndInsideTheLine() {
        for (name in names) for (count in listOf(1, 4, 13, 60, VoiceWave.MAX_BARS)) {
            val bars = VoiceWave.bars(name, count)
            assertEquals(count, bars.size)
            assertTrue("$name $count", bars.all { it in VoiceWave.LOWEST..1f })
        }
        assertEquals(0, VoiceWave.bars("x", 0).size)
        assertEquals(0, VoiceWave.bars("x", -3).size)
    }

    @Test fun differentVoicesLookDifferentAndNoneIsFlat() {
        val lines = names.map { VoiceWave.bars(it, 40) }
        for (i in lines.indices) for (j in 0 until i) {
            val apart = lines[i].indices.sumOf { abs(lines[i][it] - lines[j][it]).toDouble() } / 40
            assertTrue("「${names[i]}」和「${names[j]}」太像：$apart", apart > .03)
        }
        for ((name, line) in names.zip(lines)) assertTrue("「$name」是一条平线", line.max() - line.min() > .2f)
    }

    @Test fun theLineFillsItsWidthButNeverGrowsWithoutBound() {
        assertEquals(1, VoiceWave.countFor(0f))
        assertEquals(1, VoiceWave.countFor(-5f))
        assertEquals(VoiceWave.MAX_BARS, VoiceWave.countFor(5_000f))
        for (width in listOf(120f, 200f, 260f, 320f)) {
            val count = VoiceWave.countFor(width)
            assertTrue("$width dp：竖线之间留得出空", count * VoiceWave.STEP_DP <= width && VoiceWave.BAR_DP < VoiceWave.STEP_DP)
        }
    }

    @Test fun thePlayedPartFollowsTheClip() {
        assertEquals(0, VoiceWave.played(0, 60))
        assertEquals(30, VoiceWave.played(50, 60))
        assertEquals("放完了整条都亮", 60, VoiceWave.played(100, 60))
        assertEquals(60, VoiceWave.played(130, 60))
        assertEquals(0, VoiceWave.played(-1, 60))
        val steps = (0..100).map { VoiceWave.played(it, 60) }
        assertEquals("只往前走", steps.sorted(), steps)
    }

    /** 实时变声时画的是电平历史里最新的 [count] 格，最新的在最右边。 */
    @Test fun liveBarsAreTheNewestLevels() {
        val history = LiveLevelHistory(VoiceWave.MAX_BARS)
        repeat(300) { history.push(0f, it / 1_000f) }
        val count = VoiceWave.countFor(200f)
        val shown = (0 until count).map { history.outputAt(history.points - count + it) }
        assertEquals(.299f, shown.last(), 1e-6f)
        assertEquals((300 - count) / 1_000f, shown.first(), 1e-6f)
        assertTrue("没有声音就是一条细线", LiveLevelHistory.meterLevel(0f) <= VoiceWave.LOWEST)
    }
}
