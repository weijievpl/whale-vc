/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 机架页三段拆分 + 伴奏不再让面板每秒重组 10 次、转盘逐帧平滑转动。 */
class RackSegmentsTest {

    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun threeSegmentsHoldEveryCardExactlyOnce() {
        val placed = RackSegments.Segment.entries.flatMap { RackSegments.panelCards(it) }
        assertEquals("一张卡只在一段里", placed.size, placed.toSet().size)
        assertEquals("一张都没漏", AudioCardKey.entries.toSet(), placed.toSet())
        assertEquals("跟我这个人有关的都在「我的声音」，按 音高 → 免夹嗓 → 防串麦 → 更多 排",
            listOf("我的音高", "免夹嗓 · 语调活力", "防串麦", "更多"),
            AudioPanelTokens.cards.filter { it.key in RackSegments.panelCards(RackSegments.Segment.MINE) }.map { it.title })
        assertEquals("机架模块只在人声处理段", listOf(RackSegments.Segment.VOICE), RackSegments.Segment.entries.filter { RackSegments.showsRackModules(it) })
        assertEquals(listOf("人声处理", "我的声音", "音效与伴奏"), RackSegments.Segment.entries.map { it.label })
    }

    @Test
    fun vinylMotionMatchesPlaybackPosition() {
        assertEquals(0f, VinylMotion.angleDegrees(0L, 48_000), 0f)
        assertEquals(198f, VinylMotion.angleDegrees(48_000L, 48_000), 1e-3f)
        assertEquals(36f, VinylMotion.angleDegrees(48_000L * 2, 48_000), 1e-3f)
        assertEquals(3, VinylMotion.playedSeconds(48_000L * 3 + 10, 48_000))
        assertTrue(VinylMotion.spins(1f, reduceMotion = false))
        assertFalse("暂停不请求帧", VinylMotion.spins(0f, reduceMotion = false))
        assertFalse("减弱动效不转", VinylMotion.spins(1f, reduceMotion = true))
        assertFalse("没开变声就没有人取数据，转盘不假装在放", VinylMotion.spins(1f, reduceMotion = false, live = false))
    }

    @Test
    fun panelNoLongerRecomposesTenTimesPerSecond() {
        val panel = source("AudioExperiencePanel.kt")
        assertFalse(panel.contains("LaunchedEffect(vinyl){while(true){consumed=vinyl.consumedSamples;delay(100)}}"))
        assertFalse(panel.contains("var consumed by remember"))
        assertTrue("角度只在 graphicsLayer 里读", panel.contains("graphicsLayer { rotationZ = angle.floatValue }"))
        assertEquals("转盘、低频查看和音域回执都只在页面可见时运行", 3, Regex("repeatOnLifecycle\\(Lifecycle\\.State\\.RESUMED\\)").findAll(panel).count())
        assertFalse("用户可见文案不露 SPSC 代号", panel.contains("SPSC 缓存"))
        for (key in AudioCardKey.entries) assertTrue(panel.contains("if (AudioCardKey.${key.name} in cards)"))
    }

    @Test
    fun rackScreenSwitchesSegmentsAndKeepsStateAcrossSwitches() {
        val rack = source("GlassRackScreen.kt")
        assertTrue(rack.contains("if (RackSegments.showsRackModules(segment)) {"))
        assertTrue(rack.contains("cards=RackSegments.panelCards(segment)"))
        assertTrue("选文件时被系统收走，回来还在原来那一段", rack.contains("var segment by rememberSaveable {"))
        val gate = rack.indexOf("if (RackSegments.showsRackModules(segment))")
        assertTrue("折叠状态在分段之外声明，切段不丢", rack.indexOf("var expertExpanded by remember") in 0 until gate)
        assertTrue(rack.contains("role = Role.Tab"))
    }
}
