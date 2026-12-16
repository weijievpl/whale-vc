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

/** 第二波 4b：删空壳卡、端到端延迟收成一行、开发者选项连点版本号解锁，原有功能一个不丢。 */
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
        val measured = SettingsGeometry.latencySummary("820", 120L)
        assertTrue(measured, measured.contains("秒 · 脉冲回环实测") && measured.contains("每块处理 120 ms"))
        assertEquals("端到端未实测 · 每块处理 120 ms", SettingsGeometry.latencySummary(null, 120L))
        assertEquals("未实测 · 点开查看延迟构成", SettingsGeometry.latencySummary(null, 0L))
        assertEquals("非法值不当作实测", "未实测 · 点开查看延迟构成", SettingsGeometry.latencySummary("abc", 0L))
        assertEquals("0 毫秒不是实测值", "未实测 · 点开查看延迟构成", SettingsGeometry.latencySummary("0", 0L))
    }

    @Test
    fun hollowExperimentCardIsGone() {
        for (gone in listOf("引擎与实验调优", "expActiveCount", "SettingsChipIcon", "var advancedOpen")) {
            assertFalse("空壳卡残留：$gone", settings.contains(gone))
        }
        // 折叠头仍是三处：高级引擎与加速 / 端到端延迟 / 内置模型源。
        assertEquals(3, Regex("stateDescription = SettingsGeometry\\.expandState\\(").findAll(settings).count())
    }

    @Test
    fun latencyIsCollapsedIntoOneDiagnosticsRowByDefault() {
        assertTrue(settings.contains("var latencyOpen by remember { mutableStateOf(false) }"))
        assertTrue(settings.contains("SettingsGeometry.expandAction(latencyOpen, \"端到端延迟\")"))
        assertTrue(settings.contains("SettingsGeometry.latencySummary(latencyMs, lastBlockMs)"))
        val reveal = settings.indexOf("visible = latencyOpen")
        assertTrue("时间轴与分解只在展开后渲染", reveal >= 0 && settings.indexOf("LatencyTimeline(") > reveal)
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

    @Test
    fun telemetrySummaryPollingPausesWhenSettingsIsHidden() {
        val start = settings.indexOf("val telemetryEnabled by vm.telemetryEnabled")
        val block = settings.substring(start, settings.indexOf("audioTelemetryLine = com.rvc.app.nativeengine", start))
        assertTrue("遥测摘要只在设置页可见时刷新", block.contains("repeatOnLifecycle(Lifecycle.State.RESUMED)"))
    }
}
