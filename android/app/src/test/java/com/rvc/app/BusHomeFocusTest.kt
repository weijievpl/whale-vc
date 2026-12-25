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

/** 去 AI 味 G4：总线首页只留「一键变声」一个主色焦点，参数一行纯文字，装饰胶囊与技术遥测退场。 */
class BusHomeFocusTest {

    private val bus by lazy { File("src/main/java/com/rvc/app/GlassBusScreen.kt").readText().replace("\r\n", "\n") }

    @Test
    fun paramsReadAsOneLineOfPlainText() {
        assertEquals("音调 +2 · 音色度 75% · 音量比 80%", BusHomeCopy.paramsLine(2, 0.75f, 0.8f))
        assertEquals("音调 -3 · 音色度 0% · 音量比 100%", BusHomeCopy.paramsLine(-3, 0f, 1f))
        assertEquals("音调 0 · 音色度 0% · 音量比 100%", BusHomeCopy.paramsLine(0, Float.NaN, 3f))
        // T-119：首页的三个参数改成「声音调节」三支滑杆，整行写法留给变声工坊。T-138：耳返有自己的开关，音色名下面只写档位。
        assertTrue(bus.contains("BusHomeCopy.tierLine(tierPref)") && bus.contains("BusVoiceDeck("))
        assertEquals("标准档", BusHomeCopy.tierLine("standard"))
        assertEquals("省电档", BusHomeCopy.tierLine("power_save"))
        assertFalse("不再是三颗参数胶囊", bus.contains("ParamChip("))
    }

    @Test
    fun decorativePillsAndSampleRateTagsAreGone() {
        assertFalse("去掉 LIVE 装饰胶囊", bus.contains("\"LIVE\""))
        assertFalse("不再到处挂 48 kHz", bus.contains("48 kHz"))
        assertTrue(bus.contains("else -> UserFacingLabels.executionPath(engineMode)"))
        val state = bus.substringAfter("private fun HeroStatePill(").substringBefore("\n}\n")
        assertTrue("状态用全站同一枚只读标签", state.contains("WhaleStatusTag(text, tone)"))
        assertFalse("不再是带圆点的描边胶囊", state.contains("PillShape") || state.contains("CircleShape"))
        assertTrue("音色行只留一枚尾部矢量箭头", bus.contains("WhaleGlyphIcon(WhaleGlyph.FORWARD, tint = GlassPalette.Ink3, size = 14.dp)"))
        assertFalse(bus.contains("ChevronRightGlyph("))
    }

    @Test
    fun technicalTelemetryIsForDevelopersOnly() {
        val card = bus.substringAfter("private fun BusLiveTelemetryCard(").substringBefore("private fun HeroStatePill(")
        val gate = card.indexOf("if (developer) {")
        assertTrue("吞吐量与执行路径只在开发者选项解锁后出现", gate >= 0 &&
            gate < card.indexOf("label = \"引擎输出\"") && gate < card.indexOf("EngineModeLine("))
        assertTrue(card.contains("val developer by DeveloperMode.unlocked.collectAsStateWithLifecycle()"))
        assertTrue("延迟仍对所有人可见，点开就有", card.indexOf("延迟明细") in 0 until gate)
        val whole = bus.substringAfter("private fun BusSignalChainCard(").substringBefore("private fun HeroStatePill(")
        assertEquals("T-138：链路与延迟是一张卡，不再摞两张", 1, whole.split(".whaleGroupSurface()").size - 1)
        assertTrue("引擎还在启动时链路不亮灯", bus.contains("val live = running && engineStartStatus == null\n") && bus.split("running = live,").size == 3)
    }

    @Test
    fun theBigButtonIsTheOnlyPrimaryFocus() {
        assertFalse("引导文案不再抢主色", bus.contains("Text(\"点击前往音色广场下载免费音色\", fontSize = WhaleType.Caption, color = GlassPalette.Primary)"))
        assertTrue(bus.contains("text = if (running) \"停止变声\" else if (curRole == null) \"选择音色\" else \"一键变声\""))
        assertTrue(bus.contains(".heroCtaSurface(running = running, fault = heroFault"))
        assertTrue("真实接线仍在", bus.contains("vm.setHalActive(true)") && bus.contains("vm.setHalActive(false)"))
    }
}
