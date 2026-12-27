/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.inject.InjectMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 去 AI 味 V1：虚拟麦通道贴底抽屉、人话状态头、唯一主开关、不截断的模式分段、不适用选项不渲染。 */
class VmicSheetTest {

    private val p = VmicChannelPolicy
    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private fun head(
        mode: InjectMode = InjectMode.SHIZUKU,
        running: Boolean = false,
        opening: Boolean = false,
        verdict: MicCheck.Verdict? = null,
        granted: Boolean = true,
        root: Boolean = true,
    ) = p.headline(mode, running, opening, verdict, granted, root)

    @Test
    fun headlineSpeaksPlainLanguageForEveryState() {
        for (reach in MicCheck.Reach.entries) {
            val line = head(running = true, verdict = MicCheck.Verdict(reach, "标题", "说明"))
            assertEquals("通道开着不等于送到了：$reach", reach == MicCheck.Reach.SENDING, line.tone == VmicChannelPolicy.Tone.LIVE)
        }
        assertEquals("标题" to "说明", head(verdict = MicCheck.Verdict(MicCheck.Reach.WAITING, "标题", "说明")).let { it.title to it.detail })
        assertEquals("还没查清", VmicChannelPolicy.Tone.BUSY, head(running = true).tone)
        assertEquals("和页头胶囊说同一句话", BusStatusProjection.INJECT_OPENING_PROGRESS, head(opening = true).title)
        assertEquals(VmicChannelPolicy.Tone.WARN, head(granted = false).tone)
        assertEquals(VmicChannelPolicy.Tone.WARN, head(mode = InjectMode.ROOT, root = false).tone)
        assertEquals(VmicChannelPolicy.Tone.OFF, head().tone)
        val normal = head(mode = InjectMode.NORMAL, running = true)
        assertEquals("仅本机试听", normal.title)
        assertFalse("仅试听模式没有可开的主开关", normal.showMainSwitch)
        for (h in listOf(head(), head(running = true), head(granted = false), normal)) {
            assertFalse("状态头不再出现 48 kHz / 英文值", h.title.contains("kHz") || h.detail.contains("none"))
        }
    }

    @Test
    fun modesUseShortLabelsAndOnlyApplicableOptionsRender() {
        assertEquals(listOf(InjectMode.SHIZUKU, InjectMode.ROOT, InjectMode.NORMAL), p.MODES.map { it.first })
        assertEquals(listOf("Shizuku", "Root", "仅试听"), p.MODES.map { it.second })
        assertTrue("短标签不截断", p.MODES.all { it.second.length <= 7 })
        assertTrue(p.showOnDemand(InjectMode.SHIZUKU) && p.showOnDemand(InjectMode.ROOT))
        assertFalse(p.showOnDemand(InjectMode.NORMAL))
        assertFalse("Shizuku 通道已内置微底噪，不再灰着占一整行", p.showComfortNoise(InjectMode.SHIZUKU))
        assertTrue(p.showComfortNoise(InjectMode.ROOT))
        assertFalse(p.showComfortNoise(InjectMode.NORMAL))
        assertFalse(p.rootAvailable("none"))
        assertFalse(p.rootAvailable("检测中"))
        assertFalse(p.rootAvailable(null))
        assertTrue(p.rootAvailable("Magisk"))
    }

    @Test
    fun drawerIsTheSharedBottomSheetNotAFloatingDialog() {
        val shell = source("GlassAppShell.kt")
        assertTrue(shell.contains("GlassVmicSheet(vm = vm, onDismiss = { showVmicDrawer = false })"))
        assertFalse("不再是四角悬空的旧式 Dialog", Regex("window\\.Dialog\\(").containsMatchIn(shell))
        val vmic = source("GlassVmicScreen.kt")
        assertTrue(vmic.contains("WhaleSheet(title = \"虚拟麦通道\", onDismiss = onDismiss, scrollable = true)"))
        assertFalse("不再自带一套淡粉「完成」", vmic.contains("text = \"完成\""))
        assertFalse(vmic.contains("verticalScroll("))
        val sheet = source("WhaleDialog.kt").substringAfter("internal fun WhaleSheet(")
        assertTrue("抽屉「完成」是无底色的主色文字", sheet.contains("style = WhaleButtonStyle.PLAIN"))
    }

    @Test
    fun staticCardsAndInapplicableRowsAreGone() {
        val vmic = source("GlassVmicScreen.kt")
        for (gone in listOf("自动注入通道", "\"48 kHz\"", "Shizuku 免Root", "VmicIconBadge", "TargetChip", "GlassEntrance(")) {
            assertFalse("已删除 $gone", vmic.contains(gone))
        }
        val segment = vmic.substringAfter("VmicChannelPolicy.MODES.forEach").substringBefore("// ===== 只渲染适用当前模式的选项")
        assertTrue("模式分段不截断", segment.contains("softWrap = false") && !segment.contains("TextOverflow.Ellipsis"))
        assertTrue("建链中禁止切模式", segment.contains("clickable(enabled = !injectOpening)"))
        assertTrue("开关只在抽屉里有一个名字", vmic.contains("title = \"按需接管\",") && !vmic.contains("\"按需注入"))
        assertTrue(vmic.contains("if (showComfort) {"))
        assertTrue(vmic.contains("val showComfort = VmicChannelPolicy.showComfortNoise(injectMode)"))
        assertTrue("主开关只出现一次", vmic.contains("if (headline.showMainSwitch) {"))
    }
}
