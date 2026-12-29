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
