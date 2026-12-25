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
        assertEquals("仅本机试听", pill.label)

        val notes = BusStatusProjection.stationNotes(
            running = true, rackEnabled = true, inferenceBlockMs = 150L, fault = false, injectMode = InjectMode.NORMAL,
        )
        assertEquals("声音没有送给别的 App，在通道那一节如实写着", "仅试听", notes.channel)

        val tile = BusStatusProjection.injectTile(
            running = true,
            injectRunning = false,
            injectMode = InjectMode.NORMAL,
            injectStats = "通道未开启",
        )
        assertFalse(tile.warn)
        assertEquals("仅本机试听", tile.value)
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
        assertEquals("说清哪里没通，点一下能去看", "通道没接通 · 点我排查", pill.label)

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
        assertEquals("测量中", waiting.badgeLabel)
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
        assertEquals("处理用时 150 ms", view.singleBlockText)
        assertEquals("录满到送出 未测", view.queueLagText)
        assertFalse(view.queueLagText.contains("-"))
    }

    @Test
    fun latencyBandsClassifyHealthyTightAndOverBudgetAgainstActiveTier() {
        val healthy = BusStatusProjection.latencyView(true, 180L, 210L, blockBudgetMs = 300, outRingMs = 100)
        assertEquals(BusStatusProjection.Tone.NORMAL, healthy.tone)
        assertEquals("流畅", healthy.badgeLabel)

        val tight = BusStatusProjection.latencyView(true, 260L, 290L, blockBudgetMs = 300, outRingMs = 80)
        assertEquals(BusStatusProjection.Tone.WARN, tight.tone)
        assertEquals("有点吃力", tight.badgeLabel)

        val overload = BusStatusProjection.latencyView(true, 320L, 480L, blockBudgetMs = 300, outRingMs = 20)
        assertEquals(BusStatusProjection.Tone.DANGER, overload.tone)
        assertEquals("跟不上", overload.badgeLabel)
    }

    /** T-138：一件事只说一遍。主卡说开没开，页头胶囊说通道，链路卡只补图标说不了的事。 */
    @Test
    fun theChainCardOnlySaysWhatItsIconsCannot() {
        val fast = BusStatusProjection.latencyView(true, 150L, 210L, blockBudgetMs = 300, outRingMs = 60)
        fun notes(
            running: Boolean = true, rack: Boolean = true, work: Long = 150L, fault: Boolean = false, mode: InjectMode = InjectMode.SHIZUKU,
        ) = BusStatusProjection.stationNotes(running, rack, work, fault, mode).let { listOf(it.rack, it.voice, it.channel) }

        assertEquals("没开变声时没有要补充的", null, BusStatusProjection.chainSummary(false, false, fast))
        assertEquals(listOf("", "", ""), notes(running = false))
        assertEquals("机架是用户自己关的，开没开都写着", listOf("已关", "", ""), notes(running = false, rack = false))
        assertEquals("一切正常只报变一段要多久", listOf("", "150 ms", ""), notes())
        assertEquals("没量到就空着，不写 0", listOf("", "", ""), notes(work = 0L))
        assertEquals("流畅" to BusStatusProjection.Tone.NORMAL, BusStatusProjection.chainSummary(true, false, fast)?.let { it.label to it.tone })
        assertEquals("通道没接通由那一节自己标，标题不再说一遍", null, BusStatusProjection.chainSummary(true, true, fast))
        assertEquals("没接通", notes(fault = true)[2])
        assertEquals("仅试听", notes(mode = InjectMode.NORMAL)[2])
        val words = notes(fault = true, rack = false) + notes(mode = InjectMode.NORMAL) + listOf(fast.badgeLabel, fast.bufferNoteText, fast.singleBlockText, fast.queueLagText, fast.budgetText)
        for (word in words) assertTrue(word, word.isEmpty() || PlainWords.isPlain(word) || Regex("\\d+ ms").matches(word))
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
        // T-138：链路与延迟是同一张卡，标签和小字都来自投影；没开变声时「延迟明细」整行不出现。
        assertEquals("状态词只在投影里定", 0, Regex("\"(?:已注入|智能|旁路|未测|全链活跃|待命就绪|注入断开)\"").findAll(bus).count())
        assertTrue(bus.contains("chain?.let { WhaleStatusTag(it.label, it.tone.tag) }"))
        val details = bus.substringAfter("private fun BusLiveTelemetryCard(").substringBefore("if (developer) {")
        assertTrue(details.indexOf("if (running) {") in 0 until details.indexOf("title = \"延迟明细\"") &&
            details.indexOf("title = \"延迟明细\"") < details.indexOf("if (open) {") && details.indexOf("if (open) {") < details.indexOf("WhaleMetric("))
        assertTrue("没开变声时图例旁不再写第三遍待命", bus.contains("!running || engineMode.isNullOrBlank() -> null"))
    }
}
