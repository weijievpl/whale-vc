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

/** T-119 PR 2：五席底栏、独立工坊页、机架 2×2 场景卡与界面巡检的稳定页面名。 */
class WorkshopAndScenesTest {

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")
    private fun String.occurrences(part: String): Int = split(part).size - 1

    // ---------- 五席底栏 ----------

    @Test fun fiveSeatsInTheAgreedOrder() {
        assertEquals(listOf("总线", "音色", "机架", "工坊", "设置"), GlassTab.shown(workshop = true).map { it.label })
        assertEquals(listOf("总线", "音色", "机架", "设置"), GlassTab.shown(workshop = false).map { it.label })
        val shell = src("GlassAppShell.kt")
        assertFalse("不按写死的序号跳页：工坊隐藏时设置会前移一席", shell.contains(".ordinal"))
        assertTrue("图标不重复念一遍标签", shell.contains("Icon(painter = rememberVectorPainter(icon), contentDescription = null,"))
        for (screen in listOf(320f, 360f, 393f)) {
            assertTrue("$screen dp 屏上每一席仍不小于 48dp 宽", (screen - 2 * 16f) / GlassTab.entries.size >= WhaleDialogPolicy.MIN_TOUCH_DP)
        }
        assertTrue(shell.contains("val HorizontalInset: Dp = 16.dp"))
    }

    @Test fun barEdgeFadeIsShortAndStaysOffFloatingBars() {
        val g = FloatingBarGeometry
        assertTrue("收边不盖到底栏上方的迷你条", g.EDGE_FADE_DP <= g.FLOATING_GAP_DP)
        assertTrue("也不盖到滚到底的最后一项", g.EDGE_FADE_DP < g.CONTENT_GAP_DP)
        val shell = src("GlassAppShell.kt")
        val edge = shell.substringAfter("private fun Modifier.floatingBarEdge()").substringBefore("\n}\n")
        assertTrue("画笔只在尺寸或主题变化时重建", edge.contains("drawWithCache {") && edge.contains("onDrawBehind { drawRect(brush,"))
        assertTrue("自定义照片上不多出一条色带", shell.contains(".then(if (photo == null) Modifier.floatingBarEdge() else Modifier)"))
        val brush = src("GlassPalette.kt").substringAfter("fun floatingBarEdge(").substringBefore("\n    }\n")
        assertTrue("两头都渐隐到全透明，手势条区域仍通透", brush.contains("0f to clear,") && brush.contains("1f to clear,"))
        assertFalse(brush.contains("Color(0x"))
    }

    // ---------- 界面巡检 ----------

    @Test fun auditShotsAreNamedAfterThePageNotItsPosition() {
        val tour = uiAuditTour()
        assertEquals("六套外观 ×（五页 + 四张滚到底）", 6 * (5 + 4), tour.size)
        assertEquals("没有两张截图互相覆盖", tour.size, tour.map { it.fileName }.toSet().size)
        assertEquals("frost_dark_workshop_bottom.png", UiAuditStep("frost", "dark", GlassTab.WORKSHOP, bottom = true).fileName)
        val four = uiAuditTour(GlassTab.shown(workshop = false)).map { it.fileName }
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
        // 迟到的播放器回调只认自己还是不是当前这一个，不会停掉后来点开的那一段。
        for (guard in listOf("if (player === ready)", "if (player === finished) stopPlayback()", "if (player === failed)")) assertTrue(guard, page.contains(guard))
        assertTrue("先登记再准备，准备失败也能释放", page.indexOf("player = mp") in 0 until page.indexOf("mp.setDataSource("))
        assertTrue("去工坊前先停掉首页的回听", src("GlassBusScreen.kt").contains("ReplayPlayer.stop()\n                                        onGoWorkshop()"))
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

    @Test fun reelIsAnHonestProgressBarNotAFakeWaveform() {
        val reel = src("GlassOfflineConvert.kt").substringAfter("private fun WorkshopReel(").substringBefore("\n}\n")
        assertTrue("没有任务时停在 0", reel.contains("else -> 0f"))
        assertTrue("进度只在绘制阶段读", reel.indexOf("progress()") > reel.indexOf("Canvas("))
        assertTrue("读屏听得到进度", reel.contains("contentDescription = \"转换进度\"") && reel.contains("progressBarRangeInfo = ProgressBarRangeInfo("))
        for (fake in listOf("Random", "sin(", "cos(")) assertFalse("不画编出来的波形：$fake", reel.contains(fake))
        assertTrue("复古磁带插画浮在卡片上", reel.contains("AstraArtwork(AstraArt.Tape,") && reel.contains("plate = false"))
    }

    // ---------- 机架场景 ----------

    @Test fun fourPicturedScenesPlusTheRestMakeAllNine() {
        val featured = RackScenes.featured.map { it.first.id }
        assertEquals(
            listOf(EchidnaRackPresets.Id.M2F, EchidnaRackPresets.Id.F2M, EchidnaRackPresets.Id.ANCHOR, EchidnaRackPresets.Id.GAME_NOISE), featured,
        )
        assertEquals("2×2", 2 * RackScenes.COLUMNS, featured.size)
        assertEquals("每张卡各用各的插画", featured.size, RackScenes.featured.map { it.second }.toSet().size)
        val all = featured + RackScenes.others.map { it.id }
        assertEquals("「全部」里没有漏掉也没有重复", EchidnaRackPresets.all.map { it.id }.toSet(), all.toSet())
        assertEquals(9, all.size)
        for ((preset, _) in RackScenes.featured) assertEquals("参数就是预设本身", EchidnaRackPresets.all.first { it.id == preset.id }, preset)
    }

    @Test fun currentSceneIsAlwaysNamedEvenWhenCollapsed() {
        assertEquals("手改过参数", "当前 · 自定义", RackScenes.currentLine(null))
        for (preset in EchidnaRackPresets.all) {
            val line = RackScenes.currentLine(preset)
            assertTrue(line.startsWith("当前 · " + RackGuidePolicy.badge(preset)))
            assertTrue("说明写全，不截断", line.endsWith(preset.subtitle))
        }
    }

    @Test fun sceneCardsAreRealRadioButtons() {
        val rack = src("GlassRackScreen.kt")
        val card = rack.substringAfter("private fun ScenePresetCard(").substringBefore("\n}\n")
        assertTrue(card.contains(".selectableGroup()") && card.contains("selected = preset.id == activePreset?.id"))
        for (part in listOf("private fun SceneTile(", "private fun SceneRow(")) {
            val body = rack.substringAfter(part).substringBefore("\n}\n")
            assertTrue("$part 读屏知道选没选中", body.contains(".selectable(selected = selected, role = Role.RadioButton, onClick = onClick)"))
            assertTrue("$part 选中时打勾，不只靠颜色", body.contains("WhaleGlyphIcon(WhaleGlyph.CHECK,"))
            assertTrue("$part 热区不小于 48dp", body.contains("heightIn(min = RackGeometry.TOUCH_TARGET_DP.dp)"))
        }
        val header = src("WhaleGroup.kt").substringAfter("internal fun WhaleDisclosureHeader(").substringBefore("\n}\n")
        assertTrue(header.contains("heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)") && header.contains("if (expanded) \"已展开\" else \"已收起\""))
        assertTrue("效果链念一句谁在工作", rack.contains("\"效果链：没有模块在工作\""))
    }
}
