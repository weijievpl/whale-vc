/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.inject.InjectMode
import com.rvc.app.ui.design.WhaleStatusPillPolicy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BusStatusProjectionTest {

    @Test
    fun normalPreviewModeIsHealthyAndNeverMarkedAsFault() {
        assertFalse(
            BusStatusProjection.isInjectionFault(
                running = true,
                injectMode = InjectMode.NORMAL,
                injectRunning = false,
                hasTargets = false,
            ),
        )
        val pill = BusStatusProjection.channelPill(
            running = true,
            injectOpening = false,
            injectRunning = false,
            injectMode = InjectMode.NORMAL,
            hasTargets = false,
        )
        assertEquals(WhaleStatusPillPolicy.Health.Normal, pill.health)
        assertTrue(pill.label.contains("试听运行"))

        val chain = BusStatusProjection.chainSummary(
            running = true,
            rackEnabled = true,
            injectMode = InjectMode.NORMAL,
            injectFault = false,
        )
        assertEquals(BusStatusProjection.Tone.INFO, chain.tone)
        assertTrue(chain.label.contains("未向其他应用注入"))

        val tile = BusStatusProjection.injectTile(
            running = true,
            injectRunning = false,
            injectMode = InjectMode.NORMAL,
            injectStats = "通道未开启",
        )
        assertFalse(tile.warn)
        assertEquals("未向其他应用注入", tile.value)
    }

    @Test
    fun injectionModeWithoutActiveChannelOrTargetsTriggersFault() {
        assertTrue(
            BusStatusProjection.isInjectionFault(
                running = true,
                injectMode = InjectMode.SHIZUKU,
                injectRunning = false,
                hasTargets = true,
            ),
        )
        assertTrue(
            BusStatusProjection.isInjectionFault(
                running = true,
                injectMode = InjectMode.ROOT,
                injectRunning = true,
                hasTargets = false,
            ),
        )
        val pill = BusStatusProjection.channelPill(
            running = true,
            injectOpening = false,
            injectRunning = false,
            injectMode = InjectMode.SHIZUKU,
            hasTargets = true,
        )
        assertEquals(WhaleStatusPillPolicy.Health.Danger, pill.health)

        val tile = BusStatusProjection.injectTile(
            running = true,
            injectRunning = false,
            injectMode = InjectMode.SHIZUKU,
            injectStats = "通道未开启",
        )
        assertTrue(tile.warn)
    }

    @Test
    fun waitingForFirstBlockShowsUnmeasuredNeverFlowing() {
        val idle = BusStatusProjection.latencyView(
            running = false,
            inferenceBlockMs = 180L,
            lagP50Ms = 220L,
            blockBudgetMs = 300,
            outRingMs = 0,
        )
        assertEquals(BusStatusProjection.Tone.IDLE, idle.tone)
        assertTrue(idle.singleBlockText.contains("未测"))

        val waiting = BusStatusProjection.latencyView(
            running = true,
            inferenceBlockMs = 0L,
            lagP50Ms = 0L,
            blockBudgetMs = 300,
            outRingMs = 20,
        )
        assertEquals(BusStatusProjection.Tone.INFO, waiting.tone)
        assertEquals("等待首块", waiting.badgeLabel)
        assertTrue(waiting.singleBlockText.contains("未测"))
        assertTrue(waiting.queueLagText.contains("未测"))
    }

    @Test
    fun negativeClockSkewLagIsDisplayedAsUnmeasuredNotNegative() {
        val view = BusStatusProjection.latencyView(
            running = true,
            inferenceBlockMs = 150L,
            lagP50Ms = -45000L,
            blockBudgetMs = 300,
            outRingMs = 120,
        )
        assertEquals("单块处理 150 ms", view.singleBlockText)
        assertEquals("队列滞后 p50 未测", view.queueLagText)
        assertFalse(view.queueLagText.contains("-"))
    }

    @Test
    fun latencyBandsClassifyHealthyTightAndOverBudgetAgainstActiveTier() {
        val healthy = BusStatusProjection.latencyView(true, 180L, 210L, blockBudgetMs = 300, outRingMs = 100)
        assertEquals(BusStatusProjection.Tone.NORMAL, healthy.tone)
        assertEquals("余量充足", healthy.badgeLabel)

        val tight = BusStatusProjection.latencyView(true, 260L, 290L, blockBudgetMs = 300, outRingMs = 80)
        assertEquals(BusStatusProjection.Tone.WARN, tight.tone)
        assertEquals("预算吃紧", tight.badgeLabel)

        val overload = BusStatusProjection.latencyView(true, 320L, 480L, blockBudgetMs = 300, outRingMs = 20)
        assertEquals(BusStatusProjection.Tone.DANGER, overload.tone)
        assertEquals("超预算", overload.badgeLabel)
    }

    @Test
    fun sourceGuardsConfirmActivityFrameMonitorAndSettingsTelemetryWiring() {
        fun source(rel: String): String {
            val candidates = listOf(File("src/main/java/com/rvc/app/$rel"), File("android/app/src/main/java/com/rvc/app/$rel"))
            return candidates.firstOrNull { it.isFile }?.readText() ?: error("missing $rel")
        }
        val activity = source("RvcComposeActivity.kt")
        assertTrue(activity.contains("AndroidUiFrameMonitor.attach(window)"))
        assertTrue(activity.contains("AndroidUiFrameMonitor.detach(window)"))

        val settings = source("GlassSettingsScreen.kt")
        // 第二波 4a：遥测并入「诊断」分组，用户可见标题不再露出 PR-A 内部代号。
        assertTrue(settings.contains("SectionLabel2(\"诊断\")"))
        assertTrue(settings.contains("vm::setTelemetryEnabled"))
        assertTrue(settings.contains("RvcDiagnostics.exportTelemetryMarkdown("))
        assertTrue(settings.contains("vm.resetTelemetrySamples()"))

        val bus = source("GlassBusScreen.kt")
        // 第一波 2：通道胶囊收敛到四页共用的 GlobalChannelPill，投影仍唯一来自 BusStatusProjection.channelPill。
        assertTrue(bus.contains("GlobalChannelPill(vm, onClick = onGoVmic)"))
        assertTrue(source("GlassPageHeader.kt").contains("BusStatusProjection.channelPill("))
        assertTrue(bus.contains("BusStatusProjection.latencyView("))
        assertTrue(bus.contains("BusStatusProjection.injectTile("))
    }
}
