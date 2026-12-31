/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioTimelineTelemetryTest {

    @Test
    fun emptyTelemetryReportsUnmeasuredAndNoFakeNumbers() {
        val telemetry = AudioTimelineTelemetry(capacity = 16)
        val summary = telemetry.summary()
        assertEquals(0L, summary.totalBlocksRecorded)
        assertNull(summary.workMs)
        assertNull(summary.monotonicLagMs)
        assertNull(summary.legacyLagP50Ms)
        assertTrue(telemetry.compactStatusLine().contains("未测"))
        val md = telemetry.formatMarkdownReport()
        assertTrue(md.contains("未测"))
        assertTrue(md.contains("未启动过原生音频会话"))
    }

    @Test
    fun boundedRingOverwritesOldestAndPreservesSequentialOrder() {
        val telemetry = AudioTimelineTelemetry(capacity = 4)
        telemetry.beginSession(AudioTimelineTelemetry.SessionMeta(tierName = "STANDARD", blockMs = 300), startNanoTime = 1_000_000L)
        for (i in 1L..7L) {
            telemetry.recordBlock(
                seq = i,
                nowNanoTime = 1_000_000L + i * 300_000_000L,
                gateCode = AudioTimelineTelemetry.GATE_ACTIVE,
                decimUs = 1_000,
                hubertUs = (i * 10_000).toInt(),
                indexUs = 2_000,
                f0Us = 15_000,
                featUs = (i * 10_000 + 20_000).toInt(),
                queueWaitUs = 500,
                synUs = 40_000,
                emitUs = 1_500,
                workMs = (50 + i * 10).toInt(),
                blockBudgetMs = 300,
                monotonicLagMs = (90 + i * 10).toInt(),
                legacyLagMs = -12000,
                clockSkewMs = 12100,
                inFlight = 1,
                inRingMs = 20,
                outRingMs = 160,
                outUnderrunsCum = 0L,
                inOverrunsCum = 0L,
                inDropsCum = 0L,
                engineDropsCum = 0L,
                overBudget = false,
            )
        }
        val summary = telemetry.summary(recentLimit = 10)
        assertEquals(7L, summary.totalBlocksRecorded)
        assertEquals(4, summary.retainedBlocks)
        assertEquals(listOf(4L, 5L, 6L, 7L), summary.recentBlocks.map { it.seq })
    }

    /** T-122：拼接推送只有零点几到几毫秒，报告要看得出前后差别；其余阶段仍是一位小数。 */
    @Test
    fun theEmitRowKeepsTwoDecimalsSoTheHotPathComparisonIsReadable() {
        val telemetry = AudioTimelineTelemetry(capacity = 4)
        telemetry.beginSession(AudioTimelineTelemetry.SessionMeta(tierName = "STANDARD", blockMs = 300), startNanoTime = 1_000_000L)
        telemetry.recordBlock(
            seq = 1L,
            nowNanoTime = 301_000_000L,
            gateCode = AudioTimelineTelemetry.GATE_ACTIVE,
            decimUs = 1_000,
            hubertUs = 30_000,
            indexUs = 2_000,
            f0Us = 15_000,
            featUs = 50_000,
            queueWaitUs = 500,
            synUs = 40_120,
            emitUs = 347,
            workMs = 60,
            blockBudgetMs = 300,
            monotonicLagMs = 90,
            legacyLagMs = 90,
            clockSkewMs = 0,
            inFlight = 1,
            inRingMs = 20,
            outRingMs = 50,
            outUnderrunsCum = 0L,
            inOverrunsCum = 0L,
            inDropsCum = 0L,
            engineDropsCum = 0L,
            overBudget = false,
        )
        val report = telemetry.formatMarkdownReport()
        assertTrue(report, report.contains("| 拼接推送 emit | 0.35 | 0.35 | 0.35 | 0.35 |\n"))
        assertTrue(report, report.contains("| 合成器 syn | 40.1 | 40.1 | 40.1 | 40.1 |\n"))
    }

    /** T-198：断麦以后要能从报告里看出，是进程被冻住过，还是静音轨被停掉了。 */
    @Test
    fun theReportSaysWhetherTheProcessWasFrozen() {
        val telemetry = AudioTimelineTelemetry(capacity = 4)
        telemetry.beginSession(AudioTimelineTelemetry.SessionMeta(tierName = "STANDARD", blockMs = 300), startNanoTime = 1_000_000L)
        assertFalse(telemetry.formatMarkdownReport().contains("后台保活"))
        val fuse = com.rvc.app.StarveFuse()
        telemetry.updateKeepAliveSummary { fuse.describeFreezes() }
        assertTrue(telemetry.formatMarkdownReport().contains("- 后台保活: 没有被系统冻住过\n"))
        for (atMs in longArrayOf(0, 7_300, 9_800)) fuse.onTick(atMs * 1_000_000L, total = 0L, quiet = false, switching = false, injecting = true)
        assertTrue(telemetry.formatMarkdownReport().contains("- 后台保活: 被系统冻住过 2 次，最长 7.3 秒\n"))
    }

    @Test
    fun disabledToggleStopsAllBlockCaptureAndPlaybackWrites() {
        val telemetry = AudioTimelineTelemetry(capacity = 8)
        telemetry.enabled = false
        telemetry.recordBlock(
            seq = 1L,
            nowNanoTime = 100L,
            gateCode = AudioTimelineTelemetry.GATE_ACTIVE,
            decimUs = 100,
            hubertUs = 1000,
            indexUs = 100,
            f0Us = 1000,
            featUs = 2200,
            queueWaitUs = 50,
            synUs = 3000,
            emitUs = 200,
            workMs = 10,
            blockBudgetMs = 300,
            monotonicLagMs = 12,
            legacyLagMs = 12,
            clockSkewMs = 0,
            inFlight = 1,
            inRingMs = 20,
            outRingMs = 60,
            outUnderrunsCum = 0L,
            inOverrunsCum = 0L,
            inDropsCum = 0L,
            engineDropsCum = 0L,
            overBudget = false,
        )
        telemetry.recordCaptureBlock(samplesRead = 960, expectedSamples = 960, silent = false, echoTriggered = false, dspUs = 400)
        telemetry.recordPlaybackQuantum(ringUnderran = true, workUs = 25_000, gapUs = 40_000, outRingMs = 0)

        val summary = telemetry.summary()
        assertFalse(summary.enabled)
        assertEquals(0L, summary.totalBlocksRecorded)
        assertEquals(0L, summary.capture.reads)
        assertEquals(0L, summary.playback.quanta)
        assertTrue(telemetry.compactStatusLine().contains("已关闭"))
    }

    @Test
    fun percentilesSeparateSpeechBlocksFromQuietAndErrorBlocks() {
        val telemetry = AudioTimelineTelemetry(capacity = 32)
        val speechWorks = listOf(100, 120, 140, 200, 350)
        speechWorks.forEachIndexed { idx, work ->
            telemetry.recordBlock(
                seq = idx + 1L,
                nowNanoTime = (idx + 1L) * 1_000_000L,
                gateCode = AudioTimelineTelemetry.GATE_ACTIVE,
                decimUs = 500,
                hubertUs = 50_000,
                indexUs = 5_000,
                f0Us = 30_000,
                featUs = work * 500,
                queueWaitUs = 1_000,
                synUs = work * 500,
                emitUs = 2_000,
                workMs = work,
                blockBudgetMs = 300,
                monotonicLagMs = work + 20,
                legacyLagMs = work + 20,
                clockSkewMs = 0,
                inFlight = 1,
                inRingMs = 20,
                outRingMs = 100,
                outUnderrunsCum = 0L,
                inOverrunsCum = 0L,
                inDropsCum = 0L,
                engineDropsCum = 0L,
                overBudget = work > 300,
            )
        }
        // Add quiet and error blocks with workMs=0; they must not dilute speech percentiles.
        repeat(5) { idx ->
            telemetry.recordBlock(
                seq = 100L + idx,
                nowNanoTime = 10_000_000L,
                gateCode = if (idx == 4) AudioTimelineTelemetry.GATE_ERROR else AudioTimelineTelemetry.GATE_QUIET,
                decimUs = 0,
                hubertUs = 0,
                indexUs = 0,
                f0Us = 0,
                featUs = 0,
                queueWaitUs = 0,
                synUs = 0,
                emitUs = 500,
                workMs = 0,
                blockBudgetMs = 300,
                monotonicLagMs = 2,
                legacyLagMs = 2,
                clockSkewMs = 0,
                inFlight = 0,
                inRingMs = 0,
                outRingMs = 120,
                outUnderrunsCum = 0L,
                inOverrunsCum = 0L,
                inDropsCum = 0L,
                engineDropsCum = 0L,
                overBudget = false,
            )
        }
        val summary = telemetry.summary()
        assertEquals(10L, summary.totalBlocksRecorded)
        assertEquals(5L, summary.speechBlocksRecorded)
        assertEquals(4L, summary.quietBlocksRecorded)
        assertEquals(1L, summary.errorBlocksRecorded)
        assertEquals(1L, summary.overBudgetBlocksRecorded)
        assertEquals(140.0, summary.workMs!!.p50, 0.01)
        assertEquals(350.0, summary.workMs!!.max, 0.01)
    }

    @Test
    fun playbackAndCaptureCountersTrackUnderrunsOverrunsAndMaxGaps() {
        val telemetry = AudioTimelineTelemetry(capacity = 8)
        telemetry.recordCaptureBlock(samplesRead = 960, expectedSamples = 960, silent = false, echoTriggered = false, dspUs = 1200)
        telemetry.recordCaptureBlock(samplesRead = 480, expectedSamples = 960, silent = true, echoTriggered = true, dspUs = 3400)

        telemetry.recordPlaybackQuantum(
            ringUnderran = false,
            workUs = 4_000,
            gapUs = 20_100,
            outRingMs = 180,
            audioTrackUnderruns = 0,
            oboeActive = false,
            adpfActive = true,
        )
        telemetry.recordPlaybackQuantum(
            ringUnderran = true,
            workUs = 24_500,
            gapUs = 48_000,
            outRingMs = 0,
            audioTrackUnderruns = 3,
            oboeShortfall = true,
            oboeFallback = true,
            oboeActive = false,
            adpfActive = true,
        )

        val summary = telemetry.summary()
        assertEquals(2L, summary.capture.reads)
        assertEquals(1L, summary.capture.shortOrZeroReads)
        assertEquals(1L, summary.capture.silentBlocks)
        assertTrue(summary.capture.echoTriggered)
        assertEquals(3400, summary.capture.maxDspUs)

        assertEquals(2L, summary.playback.quanta)
        assertEquals(1L, summary.playback.ringUnderruns)
        assertEquals(1L, summary.playback.workOver20ms)
        assertEquals(1L, summary.playback.gapOver35ms)
        assertEquals(24_500, summary.playback.maxWorkUs)
        assertEquals(48_000, summary.playback.maxGapUs)
        assertEquals(0, summary.playback.minOutRingMs)
        assertEquals(180, summary.playback.maxOutRingMs)
        assertEquals(3, summary.playback.audioTrackUnderruns)
        assertEquals(1L, summary.playback.oboeShortfalls)
        assertEquals(1L, summary.playback.oboeFallbacks)
        assertTrue(summary.playback.adpfActiveNow)
    }

    private fun AudioTimelineTelemetry.block(seq: Long, gate: Int, before: Int, after: Int) = recordBlock(
        seq = seq, nowNanoTime = seq * 300_000_000L, gateCode = gate, decimUs = 0, hubertUs = 0, indexUs = 0, f0Us = 0, featUs = 0,
        queueWaitUs = 0, synUs = 0, emitUs = 0, workMs = 90, blockBudgetMs = 300, monotonicLagMs = 100, legacyLagMs = 100, clockSkewMs = 0,
        inFlight = 1, inRingMs = 0, outRingMs = after.coerceAtLeast(0), outUnderrunsCum = 0L, inOverrunsCum = 0L, inDropsCum = 0L,
        engineDropsCum = 0L, overBudget = false, outBeforeMs = before, outAfterMs = after,
    )

    /** T-215：写前和写后各算各的。写前是 0 说明刚好用光，没写进去的那一段则根本没有这个数。 */
    @Test
    fun theReportKeepsTheLevelBeforeAndAfterEachWriteApart() {
        val telemetry = AudioTimelineTelemetry(capacity = 16)
        telemetry.beginSession(AudioTimelineTelemetry.SessionMeta(blockMs = 300), startNanoTime = 1L)
        assertNull(telemetry.summary().queueBefore)
        telemetry.block(1, AudioTimelineTelemetry.GATE_ACTIVE, before = 0, after = 300)
        telemetry.block(2, AudioTimelineTelemetry.GATE_ACTIVE, before = 440, after = 740)
        telemetry.block(3, AudioTimelineTelemetry.GATE_TAIL, before = 140, after = 440)
        telemetry.block(4, AudioTimelineTelemetry.GATE_ACTIVE, before = AudioTimelineTelemetry.UNMEASURED, after = AudioTimelineTelemetry.UNMEASURED)
        telemetry.block(5, AudioTimelineTelemetry.GATE_QUIET, before = 900, after = 1_200)
        val s = telemetry.summary()
        assertEquals(AudioTimelineTelemetry.QueueSpread(blocks = 3, least = 0, p5 = 0, p50 = 140, p95 = 140, most = 440), s.queueBefore)
        assertEquals(AudioTimelineTelemetry.QueueSpread(blocks = 3, least = 300, p5 = 300, p50 = 440, p95 = 440, most = 740), s.queueAfter)
        telemetry.recordPlaybackQuantum(ringUnderran = false, workUs = 1_000, gapUs = 20_000, outRingMs = 40)
        val md = telemetry.formatMarkdownReport()
        assertTrue(md, md.contains("写前 Qpre 最少/p5/p50/p95/最多=0/0/140/140/440ms（3 块） | 写后 Qpost 最少/p5/p50/p95/最多=300/300/440/440/740ms（3 块）"))
        assertTrue(md.contains("| inR | Qpre | Qpost | und | drop |"))
        assertTrue("第二块", md.contains(" | 0 | 440 | 740 | 0 | 0 |"))
        assertTrue("没写进去的写成横线，不写成 0", md.contains(" | 0 | - | - | 0 | 0 |"))
    }

    /** T-215：只说「>35 ms 有 3 次」分不出是一分钟里的还是一秒里的；连着缺和零散缺也不是一回事。 */
    @Test
    fun lateBeatsComeWithADenominatorAndTheLongestRun() {
        val telemetry = AudioTimelineTelemetry(capacity = 4)
        telemetry.beginSession(AudioTimelineTelemetry.SessionMeta(blockMs = 300))
        fun beat(gapUs: Int, dry: Boolean = false) =
            telemetry.recordPlaybackQuantum(ringUnderran = dry, workUs = 1_000, gapUs = gapUs, outRingMs = 40)
        beat(0)
        repeat(4) { beat(20_000) }
        beat(36_000, dry = true)
        beat(20_000)
        beat(40_000, dry = true)
        beat(50_000, dry = true)
        beat(20_000)
        val pb = telemetry.summary().playback
        assertEquals("第一拍前面没有上一拍", 9L, pb.gaps)
        assertEquals(10L, pb.quanta)
        assertEquals(3L, pb.gapOver35ms)
        assertEquals(2, pb.gapOver35Run)
        assertEquals(3L, pb.ringUnderruns)
        assertEquals(2, pb.underrunRun)
        val md = telemetry.formatMarkdownReport()
        assertTrue(md, md.contains("拍间隔>35ms=3/9（33.33%，最多连着 2 次）"))
        assertTrue(md.contains("OutputRing 欠载=3（最多连着 2 拍）"))

        telemetry.reset()
        beat(45_000, dry = true)
        val fresh = telemetry.summary().playback
        assertEquals("上一次变声没断完的那一串不能接着数", 1, fresh.gapOver35Run)
        assertEquals(1, fresh.underrunRun)
        assertEquals(1L, fresh.gaps)
    }

    /** 关着遥测的那一会儿放得好好的，只是没记：前后两次缺拍不能连成一串。 */
    @Test
    fun turningTelemetryOffBreaksTheRun() {
        val telemetry = AudioTimelineTelemetry(capacity = 4)
        fun late() = telemetry.recordPlaybackQuantum(ringUnderran = true, workUs = 1_000, gapUs = 40_000, outRingMs = 0)
        late()
        telemetry.enabled = false
        telemetry.recordPlaybackQuantum(ringUnderran = false, workUs = 1_000, gapUs = 20_000, outRingMs = 40)
        telemetry.enabled = true
        late()
        val pb = telemetry.summary().playback
        assertEquals(2L, pb.gapOver35ms)
        assertEquals(1, pb.gapOver35Run)
        assertEquals(1, pb.underrunRun)
        late()
        assertEquals(2, telemetry.summary().playback.underrunRun)
    }

    @Test
    fun markdownReportIncludesHardwareMetaClockSkewAndRecentTable() {
        val telemetry = AudioTimelineTelemetry(capacity = 8)
        telemetry.beginSession(
            AudioTimelineTelemetry.SessionMeta(
                startedAtMs = 1000L,
                deviceModel = "Xiaomi 2410DPN6CC",
                soc = "sm8750",
                sdkInt = 37,
                onlineCoresDesc = "cpu0:3532M,cpu6:4320M,cpu7:4320M",
                workerCpuIds = "[0, 1, 2, 3, 4, 5, 6, 7]",
                ortFeatAffinity = "1;2",
                ortSynAffinity = "2;3;4",
                tierName = "STANDARD",
                blockMs = 300,
                backend = "ORT",
                f0Backend = "RMVPE",
                effFeatThreads = 3,
                effSynThreads = 4,
                serial = false,
                spliceMode = "FIXED_FADE",
                captureSource = "MIC(1)",
                captureEncoding = "PCM16",
                captureDevice = "15/mic/bottom",
                playbackDevice = "2/speaker/",
                earbackEnabled = true,
                injectMode = "NORMAL",
                injectRunning = false,
            ),
            startNanoTime = 5_000_000L,
        )
        telemetry.recordBlock(
            seq = 1L,
            nowNanoTime = 305_000_000L,
            gateCode = AudioTimelineTelemetry.GATE_ACTIVE,
            decimUs = 1_500,
            hubertUs = 82_000,
            indexUs = 11_000,
            f0Us = 45_000,
            featUs = 140_000,
            queueWaitUs = 2_000,
            synUs = 220_000,
            emitUs = 3_000,
            workMs = 220,
            blockBudgetMs = 300,
            monotonicLagMs = 365,
            legacyLagMs = -90000,
            clockSkewMs = 90365,
            inFlight = 2,
            inRingMs = 40,
            outRingMs = 80,
            outUnderrunsCum = 2L,
            inOverrunsCum = 0L,
            inDropsCum = 1L,
            engineDropsCum = 0L,
            overBudget = false,
        )
        val md = telemetry.formatMarkdownReport(recentLimit = 5)
        assertTrue(md.contains("sm8750"))
        assertTrue(md.contains("cpu6:4320M"))
        assertTrue(md.contains("featAffinity=1;2"))
        assertTrue(md.contains("bootVsMonoSkewP50=90365ms"))
        assertTrue(md.contains("| #seq |"))
        assertTrue(md.contains("| 1 | 300 | ACT |"))
    }

    @Test
    fun resetClearsAllCountersWhileKeepingCapacityAndToggle() {
        val telemetry = AudioTimelineTelemetry(capacity = 8)
        telemetry.recordCaptureBlock(960, 960, silent = false, echoTriggered = true, dspUs = 1000)
        telemetry.recordPlaybackQuantum(ringUnderran = true, workUs = 30_000, gapUs = 50_000, outRingMs = 20)
        telemetry.reset()
        val s = telemetry.summary()
        assertEquals(0L, s.totalBlocksRecorded)
        assertEquals(0L, s.capture.reads)
        assertFalse(s.capture.echoTriggered)
        assertEquals(0L, s.playback.quanta)
        assertEquals(0L, s.playback.ringUnderruns)
        assertTrue(s.enabled)
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidCapacityRejected() {
        AudioTimelineTelemetry(capacity = 0)
    }
}
