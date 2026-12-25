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

/** 第二波 4b：删空壳卡、延迟收成一行、开发者选项连点版本号解锁，原有功能一个不丢。 */
class SettingsDiagnosticsDevModeTest {

    private val settings by lazy {
        File("src/main/java/com/rvc/app/GlassSettingsScreen.kt").readText().replace("\r\n", "\n")
    }

    @Test
    fun developerOptionsUnlockAfterFiveVersionTaps() {
        assertEquals(5, SettingsGeometry.DEVELOPER_UNLOCK_TAPS)
        assertFalse(SettingsGeometry.developerUnlockReached(0))
        assertFalse(SettingsGeometry.developerUnlockReached(4))
        assertTrue(SettingsGeometry.developerUnlockReached(5))
        assertTrue(SettingsGeometry.developerUnlockReached(9))
    }

    @Test
    fun latencySummaryReportsMeasuredValuesAndNeverGuesses() {
        assertEquals("测过总延迟就报总延迟", "实测 0.8 秒", SettingsGeometry.latencySummary("820", 120L))
        assertEquals("没测过不拿处理用时冒充", "处理用时 120 ms", SettingsGeometry.latencySummary(null, 120L))
        assertEquals("还没测过", SettingsGeometry.latencySummary(null, 0L))
        assertEquals("非法值不当作实测", "还没测过", SettingsGeometry.latencySummary("abc", 0L))
        assertEquals("0 毫秒不是实测值", "还没测过", SettingsGeometry.latencySummary("0", 0L))
    }

    @Test
    fun hollowExperimentCardIsGone() {
        for (gone in listOf("引擎与实验调优", "expActiveCount", "SettingsChipIcon", "var advancedOpen")) {
            assertFalse("空壳卡残留：$gone", settings.contains(gone))
        }
        // 日常分组的折叠头都是同一种行，只有开发者选项里的音色源还是自己画的头。
        assertEquals(1, Regex("stateDescription = SettingsGeometry\\.expandState\\(").findAll(settings).count())
    }

    @Test
    fun latencyIsCollapsedIntoOneDiagnosticsRowByDefault() {
        assertTrue(settings.contains("var latencyOpen by remember { mutableStateOf(false) }"))
        assertTrue(settings.contains("LatencyRow(latencyMs, { lastBlockMs }, open = latencyOpen, onToggle = { latencyOpen = !latencyOpen })"))
        val row = settings.substringAfter("private fun LatencyRow(").substringBefore("\n}\n")
        assertTrue("摘要与展开状态都在这一行里", row.contains("value = SettingsGeometry.latencySummary(measured, lastBlockMs()),") && row.contains("expanded = open,"))
        val reveal = settings.indexOf("visible = latencyOpen")
        assertTrue("示意图只在展开后渲染", reveal >= 0 && settings.indexOf("LatencyTimeline(") > reveal)
        val diag = settings.indexOf("SectionLabel2(\"诊断\")")
        assertTrue("延迟摘要在诊断组内", diag >= 0 && settings.indexOf("var latencyOpen") > diag)
    }

    @Test
    fun developerOptionsStayHiddenUntilUnlockedButKeepEveryFunction() {
        assertTrue(settings.contains("var developerUnlocked by remember { mutableStateOf(false) }"))
        assertTrue(settings.contains("SettingsGeometry.developerUnlockReached(taps)"))
        val gate = settings.indexOf("if (developerUnlocked) GlassEntrance(4)")
        assertTrue("开发者选项必须在解锁后才渲染", gate >= 0 && settings.indexOf("SectionLabel2(\"开发者选项\")") > gate)
        val dev = settings.substring(gate)
        for (kept in listOf("PREF_GITHUB_CATALOG", "GitHubModelSource.fromRawCatalogUrl(", "GitHubModelSource.fromRepository(",
            "ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL", "DeveloperSourceInput(")) {
            assertTrue("开发者选项缺少 $kept", dev.contains(kept))
        }
        val debug = dev.indexOf("if (BuildConfig.DEBUG)")
        assertTrue("调试面板入口保留（仅调试包）", debug >= 0 && dev.indexOf("onOpenDebug()") > debug)
    }

    /** 原始读数和性能统计只给开发者看：没解锁就不显示，也不每秒去读。 */
    @Test
    fun rawReadoutsAreForDevelopersOnly() {
        val diag = settings.substringAfter("SectionLabel2(\"诊断\")").substringBefore("SectionLabel2(\"关于\")")
        assertTrue(diag.contains("if (developerUnlocked) LaunchedEffect(telemetryEnabled, lifecycleOwner) {"))
        val lines = diag.substringAfter("WhaleGroupBlock(last = true) {").substringBefore("Row(horizontalArrangement")
        assertTrue(lines.trimStart().startsWith("if (developerUnlocked) {"))
        assertTrue(lines.contains("LiveLine({ audioTelemetryLine }") && lines.contains("LiveLine({ uiTelemetryLine })"))
        assertTrue(settings.contains("if (developerUnlocked) SettingsSection(\"引擎状态\") {"))
        assertTrue(settings.contains("while (halActive && developerUnlocked) {"))
        assertTrue("分享报告人人都能用", diag.substringAfter("text = \"分享诊断报告\",").substringBefore("text = \"清空记录\",").contains("RvcDiagnostics.exportTelemetryMarkdown(settingsContext, report)"))
    }

    @Test
    fun telemetrySummaryPollingPausesWhenSettingsIsHidden() {
        val start = settings.indexOf("val telemetryEnabled by vm.telemetryEnabled")
        val block = settings.substring(start, settings.indexOf("audioTelemetryLine = com.rvc.app.nativeengine", start))
        assertTrue("遥测摘要只在设置页可见时刷新", block.contains("repeatOnLifecycle(Lifecycle.State.RESUMED)"))
    }
}
