/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.inject.InjectMode
import com.rvc.app.ui.design.WhaleStatusPillPolicy
import java.io.File
import com.rvc.app.ui.design.WhaleTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BusStatusProjectionTest {

    private fun pill(reach: MicCheck.Reach?, running: Boolean = true, mode: InjectMode = InjectMode.SHIZUKU) =
        BusStatusProjection.channelPill(running = running, injectOpening = false, injectMode = mode, reach = reach)

    private fun tile(reach: MicCheck.Reach?) =
        BusStatusProjection.injectTile(running = true, reach = reach, injectStats = "48.0k/s")

    /** 仅试听不是坏了，但对方听到的是原声：标黄，不能和「正在送声」一样是绿的。 */
    @Test
    fun listeningOnlyIsAmberEverywhere() {
        assertEquals("仅本机试听" to WhaleStatusPillPolicy.Health.Warn, pill(MicCheck.Reach.LISTEN_ONLY).let { it.label to it.health })
        assertEquals("没开变声时只是个设定", WhaleStatusPillPolicy.Health.Idle, pill(null, running = false, mode = InjectMode.NORMAL).health)
        assertEquals("仅试听", BusStatusProjection.stationNotes(true, true, 150L, MicCheck.Reach.LISTEN_ONLY).channel)
        assertEquals("仅本机试听" to false, tile(MicCheck.Reach.LISTEN_ONLY).let { it.value to it.warn })
    }

    @Test
    fun aBrokenChannelIsRedAndAReadyOneIsGreen() {
        assertEquals("对方听不到变声" to WhaleStatusPillPolicy.Health.Danger, pill(MicCheck.Reach.BROKEN).let { it.label to it.health })
        assertEquals("正在送声" to WhaleStatusPillPolicy.Health.Normal, pill(MicCheck.Reach.SENDING).let { it.label to it.health })
        assertTrue(tile(MicCheck.Reach.BROKEN).warn)
        assertEquals("48.0k/s" to true, tile(MicCheck.Reach.SENDING).let { it.value to it.on })
    }

    /** 顶栏、主卡、底栏、开发者卡对同一个结论必须是同一种颜色；绿的只有「正在送声」，没查清一律是灰的。 */
    @Test
    fun everyLampShowsTheSameVerdict() {
        val health = mapOf(
            WhaleTone.OK to WhaleStatusPillPolicy.Health.Normal, WhaleTone.WARN to WhaleStatusPillPolicy.Health.Warn,
            WhaleTone.DANGER to WhaleStatusPillPolicy.Health.Danger, WhaleTone.NEUTRAL to WhaleStatusPillPolicy.Health.Idle,
        )
        for (reach in MicCheck.Reach.entries + null) {
            val lamp = MicCheck.lamp(reach)
            val green = reach == MicCheck.Reach.SENDING
            assertEquals("$reach", green, lamp == WhaleTone.OK)
            assertEquals("$reach 顶栏", health.getValue(lamp), pill(reach).health)
            val hero = BusStatusProjection.heroState(true, fault = reach == MicCheck.Reach.BROKEN, starting = false, failedLabel = null, reach = reach)
            assertEquals("$reach 主卡", lamp, hero.second)
            assertEquals("$reach 开发者卡", green, tile(reach).on)
            assertEquals("$reach 只有绿灯和没查清时才光写变声中", green || reach == null, hero.first == "变声中")
        }
        assertEquals("启动失败" to WhaleTone.DANGER, BusStatusProjection.heroState(false, false, false, "启动失败", null))
        assertEquals("启动中" to WhaleTone.INFO, BusStatusProjection.heroState(true, false, true, null, null))
        assertEquals("待命" to WhaleTone.NEUTRAL, BusStatusProjection.heroState(false, false, false, null, null))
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
            running: Boolean = true, rack: Boolean = true, work: Long = 150L, reach: MicCheck.Reach? = MicCheck.Reach.SENDING,
        ) = BusStatusProjection.stationNotes(running, rack, work, reach).let { listOf(it.rack, it.voice, it.channel) }

        assertEquals("没开变声时没有要补充的", null, BusStatusProjection.chainSummary(false, false, fast))
        assertEquals(listOf("", "", ""), notes(running = false))
        assertEquals("机架是用户自己关的，开没开都写着", listOf("已关", "", ""), notes(running = false, rack = false))
        assertEquals("一切正常只报变一段要多久", listOf("", "150 ms", ""), notes())
        assertEquals("没量到就空着，不写 0", listOf("", "", ""), notes(work = 0L))
        assertEquals("流畅" to BusStatusProjection.Tone.NORMAL, BusStatusProjection.chainSummary(true, false, fast)?.let { it.label to it.tone })
        assertEquals("通道没接通由那一节自己标，标题不再说一遍", null, BusStatusProjection.chainSummary(true, true, fast))
        assertEquals("没接通", notes(reach = MicCheck.Reach.BROKEN)[2])
        assertEquals("仅试听", notes(reach = MicCheck.Reach.LISTEN_ONLY)[2])
        assertEquals("没送出", notes(reach = MicCheck.Reach.WAITING)[2])
        assertEquals("没接上", notes(reach = MicCheck.Reach.MISSED)[2])
        val words = notes(reach = MicCheck.Reach.BROKEN, rack = false) + notes(reach = MicCheck.Reach.LISTEN_ONLY) + listOf(fast.badgeLabel, fast.bufferNoteText, fast.singleBlockText, fast.queueLagText, fast.budgetText)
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

    /** T-192：没开 NPU 的人用 CPU 是正常的，不该看到红色的「回退」。 */
    @Test
    fun cpuIsOnlyAFallbackWhenTheNpuWasAskedFor() {
        fun row(perf: String) = BusStatusProjection.enginePath(
            perf.substringAfter("backend:").substringBefore(';'), ctxOk = null, trouble = BusStatusProjection.npuTrouble(perf),
        )
        val plain = row("blk:300;n:12;gated:0;drop:0;backend:CPU")
        assertEquals(BusStatusProjection.EnginePath("CPU", "CPU 运算", WhaleTone.NEUTRAL), plain)
        val fellBack = row("blk:300;n:12;gated:0;drop:0;backend:CPU;npu:1")
        assertEquals(WhaleTone.DANGER, fellBack.tone)
        assertEquals("NPU 没用上，这次用 CPU 运算", fellBack.text)
        for (label in listOf("NPU", "NPU+CPU")) {
            val row = row("blk:300;backend:$label;npu:1")
            assertEquals("$label 是用上了", WhaleTone.ACCENT, row.tone)
            assertEquals("NPU", row.badge)
        }
        assertEquals("待命", BusStatusProjection.enginePath(null, null, null).badge)
        assertEquals(WhaleTone.WARN, BusStatusProjection.enginePath("HTP", "2/3", null).tone)
        assertEquals(WhaleTone.ACCENT, BusStatusProjection.enginePath("HTP", "3/3", null).tone)
    }
}
