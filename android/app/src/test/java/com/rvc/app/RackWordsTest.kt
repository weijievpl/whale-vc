/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.rack.Band
import com.rvc.app.rack.BandShape
import com.rvc.app.rack.RackPreset
import com.rvc.app.rack.RackView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 机架页上那几句话说的是不是实情。 */
class RackWordsTest {
    private val plain = EchidnaRack.Params(highpassOn = false)

    @Test fun theStateLineTellsWhatIsReallyOn() {
        assertEquals("已关闭，不加任何效果", RackWords.state(plain.copy(masterEnabled = false), waiting = true))
        assertEquals("自定义", RackWords.state(plain.copy(eqOn = true, eqGains = listOf(3f, 3f, 0f, 0f, 0f)), waiting = false))
        val pushed = plain.copy(eqOn = true, eqGains = listOf(3f, 3f, 2.5f, -4f, 0f), compOn = true, compMakeupDb = 1f)
        assertEquals("自定义 · 已自动留出 3.5 dB 余量", RackWords.state(pushed, waiting = false))
        assertEquals("自定义 · 已自动留出 3.5 dB 余量 · 等新音色出声就换上", RackWords.state(pushed, waiting = true))
        for (preset in RackPreset.entries) assertTrue(RackWords.state(preset.on(plain), waiting = false).startsWith(preset.title))
        for (scene in EchidnaRackPresets.scenes) assertEquals("场景搭配也报得出名字", scene.title, RackWords.nameOf(scene.params))
    }

    @Test fun memoryLinesNameTheVoiceAndTheTruth() {
        val v = RackView("a", plain, plain)
        val lines = listOf(v, v.copy(own = true), v.copy(own = true, remember = false), v.copy(known = false)).map { RackWords.remembering(it, "胡桃") }
        assertEquals("四种情形各有各的说法", 4, lines.toSet().size)
        for (i in listOf(0, 1, 3)) assertTrue(lines[i], "胡桃" in lines[i])
        assertFalse("没记住就不能说换回来还是它", "换回来" in lines[2] || "换回来" in lines[3])
        val auto = RackWords.matching(v.copy(auto = true), "胡桃", setOf(RoleTags.FEMALE, "甜美"))
        assertTrue(auto, RackPreset.NEAR.title in auto && "胡桃" in auto)
        assertFalse("有自己的一套时不说配了什么", RackPreset.NEAR.title in RackWords.matching(v.copy(auto = true, own = true), "胡桃", setOf(RoleTags.FEMALE, "甜美")))
    }

    @Test fun bandsAreReadOutInFull() {
        val p = plain.copy(eqOn = true, eqHz = listOf(120f, 400f, 1_000f, 3_050f, 12_000f), eqGains = listOf(0f, -2.5f, 0.04f, 1.5f, 4f))
        assertEquals("第 2 段，400 赫兹，负 2.5 分贝，Q 0.90", EqWords.spoken(1, p))
        assertEquals("第 4 段，3050 赫兹，正 1.5 分贝，Q 0.90", EqWords.spoken(3, p))
        assertEquals("第 1 段，120 赫兹，0 分贝，Q 0.90", EqWords.spoken(0, p))
        assertEquals("四舍五入到 0 就说 0，不说正 0", "第 3 段，1000 赫兹，0 分贝，Q 0.90", EqWords.spoken(2, p))
        assertEquals("第 5 段　12000 Hz　+4.0 dB　Q 0.90", EqWords.reading(4, p))
    }

    /** AI 换上的那几段没有圆点可选，读屏也要听得到每一段是什么。 */
    @Test fun replacedBandsAreReadOutTogether() {
        val bands = listOf(Band(80f, 2f, 0.7f, BandShape.LOW_SHELF), Band(900f, -3.5f, 4f), Band(9_000f, 0f, 0.7f, BandShape.HIGH_SHELF))
        assertEquals(
            "AI 调的 3 段，只能看。第 1 段，80 赫兹以下整片，正 2.0 分贝，Q 0.70；第 2 段，900 赫兹，负 3.5 分贝，Q 4.00；第 3 段，9000 赫兹以上整片，0 分贝，Q 0.70",
            EqWords.spoken(bands),
        )
    }
}
