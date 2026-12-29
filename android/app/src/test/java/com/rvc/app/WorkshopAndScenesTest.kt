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

/** 三席底栏、独立工坊页、机架 2×2 场景卡与界面巡检的稳定页面名。 */
class WorkshopAndScenesTest {

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")
    private fun String.occurrences(part: String): Int = split(part).size - 1

    // ---------- 底栏 ----------

    @Test fun threeSeatsInTheAgreedOrder() {
        assertEquals(listOf("变声", "音色", "设置"), GlassTab.visible.map { it.label })
        assertEquals("机架和工坊还在，只是没有席位", listOf("机架", "工坊"), (GlassTab.reachable - GlassTab.visible).map { it.label })
        val shell = src("GlassAppShell.kt")
        assertFalse("不按写死的序号跳页", shell.contains(".ordinal"))
        assertTrue("图标不重复念一遍标签", shell.contains("Icon(painter = rememberVectorPainter(tab.icon), contentDescription = null,"))
        for (screen in listOf(320f, 360f, 393f)) {
            assertTrue("$screen dp 屏上每一席仍不小于 48dp 宽", (screen - 2 * 16f) / GlassTab.visible.size >= WhaleDialogPolicy.MIN_TOUCH_DP)
        }
        assertTrue(shell.contains("val HorizontalInset: Dp = 16.dp"))
    }

    // ---------- 界面巡检 ----------

    @Test fun auditShotsAreNamedAfterThePageNotItsPosition() {
        val tour = uiAuditTour()
        assertEquals("六套外观 ×（五页 + 四张滚到底），没有席位的页面也要拍", 6 * (5 + 4), tour.size)
        assertEquals("没有两张截图互相覆盖", tour.size, tour.map { it.fileName }.toSet().size)
        assertEquals("frost_dark_workshop_bottom.png", UiAuditStep("frost", "dark", GlassTab.WORKSHOP, bottom = true).fileName)
        val four = uiAuditTour(GlassTab.visible + GlassTab.tools(workshop = false)).map { it.fileName }
        assertTrue("少一席时其余页面的名字不变", tour.map { it.fileName }.containsAll(four))
        assertTrue(four.none { it.contains("workshop") || it.contains("vmic") })
    }

    @Test fun bottomShotsReallyScrollToTheBottom() {
        val audit = src("UiAudit.kt")
        assertTrue(audit.contains("if (step.tab == tab) scroll.scrollTo(if (step.bottom) scroll.maxValue else 0)"))
        assertTrue("正式版不挂监听", audit.substringAfter("internal fun rememberPageScroll(").substringBefore("LaunchedEffect(").contains("if (BuildConfig.DEBUG) {"))
        for ((file, tab) in listOf("GlassBusScreen.kt" to "BUS", "GlassRackScreen.kt" to "RACK", "GlassOfflineConvert.kt" to "WORKSHOP", "GlassSettingsScreen.kt" to "SETTINGS")) {
            assertTrue("$file 的滚动列要听巡检", src(file).contains("val pageScroll = rememberPageScroll(GlassTab.$tab)"))
        }
    }

    // ---------- 工坊 ----------

    @Test fun leavingTheWorkshopStopsListeningButNotConverting() {
        val page = src("GlassOfflineConvert.kt").substringAfter("internal fun GlassOfflineWorkshop(").substringBefore("private fun WorkshopReel(")
        val lifecycle = page.substringAfter("DisposableEffect(owner) {").substringBefore("val saveLauncher")
        assertTrue(lifecycle.contains("if (event == Lifecycle.Event.ON_STOP) stopPlayback()"))
        assertFalse("离开本页不取消转换", lifecycle.contains("cancelOfflineConvert"))
        assertEquals("取消只来自那颗红色按钮", 1, page.occurrences("vm.cancelOfflineConvert()"))
        assertTrue("去工坊前先停掉首页的回听", src("GlassAppShell.kt").contains("ReplayPlayer.stop()\n                                openTab(GlassTab.WORKSHOP)"))
    }

    @Test fun workshopKeepsEveryRealAbility() {
        val page = src("GlassOfflineConvert.kt")
        for (wired in listOf(
            "vm.startOfflineConvert(uri)", "vm.exportOfflineResult(target)", "Intent.createChooser(send, \"分享变声音频\")", "togglePlay(\"orig\", res.sourceUri)",
            "togglePlay(\"conv\", Uri.fromFile(res.outputFile))", "vm.setOfflineHighPrecision(it)", "VoiceParamsSheet(vm, current.name)",
            "onClick = onGoBus,", "onClick = onGoModel,", "onGoRack.takeIf { editable }", "GlobalChannelPill(vm, onClick = onGoVmic)",
        )) assertTrue("缺少 $wired", page.contains(wired))
        assertTrue("有补静音就不报喜", page.contains("color = if (res.failedBlocks > 0) GlassPalette.WarnInk else GlassPalette.OkInk,"))
    }

    /** T-138：时长和格式磁带卡上写着，结果卡不说第二遍；保存和分享并排一行。 */
    @Test fun theResultCardSaysOnlyWhatTheReelDoesNot() {
        val text = src("GlassOfflineConvert.kt")
        val card = text.substringAfter("WhaleGroup(header = \"试听与导出\") {").substringBefore("WhaleGroup(header = \"转换设置\") {")
        for (again in listOf("outputDurationSec", "WAV", "kHz")) assertFalse("磁带卡已经写了 $again", card.contains(again))
        assertTrue("少了哪几段要说", card.contains("段没转成，已留空\".takeIf { res.failedBlocks > 0 }") && card.contains("\"只取了前 5 分钟\".takeIf { res.truncated }"))
        assertTrue("内部的速度读数只给开发者", card.contains("x\".takeIf { developer }"))
        assertEquals("听原声、听变声一行，保存、分享一行", listOf(2, 4), listOf(card.occurrences("Row(\n"), card.occurrences("modifier = Modifier.weight(1f),")))
        assertFalse("输出格式改不了，不占一行设置", text.contains("\"输出格式\""))
    }

    @Test fun reelIsAnHonestProgressBarNotAFakeWaveform() {
        val text = src("GlassOfflineConvert.kt")
        val reel = text.substringAfter("private fun WorkshopReel(").substringBefore("\n}\n")
        val scale = text.substringAfter("private fun ReelProgressScale(").substringBefore("\n}\n")
        val draw = text.substringAfter("private val ReelScaleDraw").substringBefore("\n}\n")
        assertTrue("没有任务时停在 0", scale.contains("else -> 0f"))
        assertTrue("过渡中的进度只在绘制阶段读", draw.indexOf("scale.done.value") > draw.indexOf("onDrawBehind {") && !scale.contains("done.value"))
        assertTrue("读屏听得到进度", scale.contains("contentDescription = \"转换进度\"") && scale.contains("progressBarRangeInfo = ProgressBarRangeInfo("))
        for (fake in listOf("Random", "sin(", "cos(")) assertFalse("不画编出来的波形：$fake", (reel + scale + draw).contains(fake))
    }

    // ---------- 机架场景 ----------

    @Test fun theCommonScenesComeFirstAndNoneIsLost() {
        val all = RackScenes.all.map { it.id }
        assertEquals(
            listOf(EchidnaRackPresets.Id.M2F, EchidnaRackPresets.Id.F2M, EchidnaRackPresets.Id.ANCHOR, EchidnaRackPresets.Id.GAME_NOISE), all.take(4),
        )
        assertEquals("没有重复", all.size, all.toSet().size)
        assertEquals("「去闷」已经是六套人声预设之一，别的一款不少", EchidnaRackPresets.all.map { it.id }.toSet() - EchidnaRackPresets.Id.CLEAR, all.toSet())
        for (preset in RackScenes.all) assertEquals("参数就是预设本身", EchidnaRackPresets.all.first { it.id == preset.id }, preset)
    }

    @Test fun scenesOpenInASheetAndTheirRowsAreRealRadioButtons() {
        val rack = src("GlassRackScreen.kt")
        val entry = rack.substringAfter("private fun SceneEntry(").substringBefore("\n}\n")
        assertTrue(entry.contains("WhaleSheet(") && entry.contains("scrollable = true,") && entry.contains(".selectableGroup()"))
        assertTrue("选完就收起，套用后的说明才看得见", entry.contains("onPick(preset)\n                            open = false"))
        val row = rack.substringAfter("private fun SceneRow(").substringBefore("\n}\n")
        val card = src("RackProCards.kt").substringAfter("private fun PresetTile(").substringBefore("\n}\n")
        for (body in listOf(row, card)) {
            assertTrue("读屏知道选没选中，换到另一款才震", Regex("\\.selectable\\(selected = selected, [^\\n]*role = Role\\.RadioButton\\) \\{\\n\\s+haptics\\.picked\\(already = selected\\)\\n\\s+onClick\\(\\)\\n").containsMatchIn(body))
            assertTrue("选中时打勾，不只靠颜色", body.contains("WhaleGlyphIcon(WhaleGlyph.CHECK,"))
            val height = Regex("heightIn\\(min = RackGeometry\\.(\\w+)\\.dp\\)").find(body)!!.groupValues[1]
            assertTrue("热区不小于 48dp", mapOf("TOUCH_TARGET_DP" to RackGeometry.TOUCH_TARGET_DP, "PRESET_TILE_HEIGHT_DP" to RackGeometry.PRESET_TILE_HEIGHT_DP).getValue(height) >= 48f)
        }
        val header = src("WhaleGroup.kt").substringAfter("internal fun WhaleActionHeader(").substringBefore("\n}\n")
        assertTrue(header.contains("heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)") && header.contains("role = Role.Button, onClickLabel = \"打开\$title\""))
        assertTrue("效果链念一句谁在工作", rack.contains("\"效果链：没有模块在工作\""))
    }
}
