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

class PrBAudioStabilityPolicyTest {

    @Test
    fun playbackPreRollWaitsUntilBufferFilledOrTimeoutOrStopping() {
        assertFalse(
            PlaybackPacingPolicy.shouldFinishPreRoll(
                bufferedSamples = 960,
                elapsedWaitNs = 100_000_000L,
                stopping = false,
            ),
        )
        assertTrue(
            PlaybackPacingPolicy.shouldFinishPreRoll(
                bufferedSamples = PlaybackPacingPolicy.PRE_ROLL_SAMPLES,
                elapsedWaitNs = 200_000_000L,
                stopping = false,
            ),
        )
        assertTrue(
            PlaybackPacingPolicy.shouldFinishPreRoll(
                bufferedSamples = 0,
                elapsedWaitNs = PlaybackPacingPolicy.PRE_ROLL_MAX_WAIT_NS,
                stopping = false,
            ),
        )
        assertTrue(
            PlaybackPacingPolicy.shouldFinishPreRoll(
                bufferedSamples = 0,
                elapsedWaitNs = 0L,
                stopping = true,
            ),
        )
    }

    @Test
    fun playbackPacingUsesHardwareBlockingTrackWhenUnmutedAudioTrackAndZeroParkNormally() {
        val mode = PlaybackPacingPolicy.pacingMode(effectiveMuted = false, oboeOutputActive = false)
        assertEquals(PlaybackPacingPolicy.PacingMode.HARDWARE_BLOCKING_TRACK, mode)
        // Normal blocking write (~18 ms) must never add extra software park on top of Bluetooth/HAL clock.
        val parkNs = PlaybackPacingPolicy.computeParkNanos(
            mode = mode,
            nextTickNs = 120_000_000L,
            nowNs = 105_000_000L,
            writeElapsedNs = 18_000_000L,
            bufferedSamples = 14_400,
            playBlockSamples = 960,
        )
        assertEquals(0L, parkNs)
    }

    @Test
    fun playbackPacingGuardsAgainstBurstDrainWhenHalBufferNotFullAndRingLow() {
        val mode = PlaybackPacingPolicy.PacingMode.HARDWARE_BLOCKING_TRACK
        // Fast non-blocking HAL fill (< 2 ms) while ring is nearly dry (< 3 quanta) pauses cleanly.
        val parkLowRing = PlaybackPacingPolicy.computeParkNanos(
            mode = mode,
            nextTickNs = 120_000_000L,
            nowNs = 102_000_000L,
            writeElapsedNs = 400_000L,
            bufferedSamples = 960,
            playBlockSamples = 960,
        )
        assertEquals(18_000_000L, parkLowRing)

        // When ring has plenty of cushion (>= 3 quanta), allow HAL pre-fill without extra sleep.
        val parkHealthyRing = PlaybackPacingPolicy.computeParkNanos(
            mode = mode,
            nextTickNs = 120_000_000L,
            nowNs = 102_000_000L,
            writeElapsedNs = 400_000L,
            bufferedSamples = 9_600,
            playBlockSamples = 960,
        )
        assertEquals(0L, parkHealthyRing)
    }

    @Test
    fun playbackPacingUsesSoftwareTimerWhenMutedOrOboeActive() {
        assertEquals(
            PlaybackPacingPolicy.PacingMode.SOFTWARE_TIMER,
            PlaybackPacingPolicy.pacingMode(effectiveMuted = true, oboeOutputActive = false),
        )
        assertEquals(
            PlaybackPacingPolicy.PacingMode.SOFTWARE_TIMER,
            PlaybackPacingPolicy.pacingMode(effectiveMuted = false, oboeOutputActive = true),
        )
        val parkNs = PlaybackPacingPolicy.computeParkNanos(
            mode = PlaybackPacingPolicy.PacingMode.SOFTWARE_TIMER,
            nextTickNs = 120_000_000L,
            nowNs = 103_000_000L,
            writeElapsedNs = 500_000L,
            bufferedSamples = 14_400,
            playBlockSamples = 960,
        )
        assertEquals(17_000_000L, parkNs)
    }

    @Test
    fun advanceNextTickPreservesSubQuantumJitterAndReanchorsOnlyOnLargeDrift() {
        // Minor 5 ms overshoot keeps phase cadence steady.
        val steady = PlaybackPacingPolicy.advanceNextTick(
            currentNextTickNs = 100_000_000L,
            nowNs = 125_000_000L,
            blockNanos = 20_000_000L,
        )
        assertEquals(120_000_000L, steady)

        // Large 100 ms stall re-anchors cleanly without burst catch-up.
        val reanchored = PlaybackPacingPolicy.advanceNextTick(
            currentNextTickNs = 100_000_000L,
            nowNs = 220_000_000L,
            blockNanos = 20_000_000L,
        )
        assertEquals(240_000_000L, reanchored)
    }

    @Test
    fun backgroundMicPolicyReleasesLocalPreviewAndPreservesActiveOrOpeningInjection() {
        assertEquals(
            BackgroundMicPolicy.Action.NO_OP,
            BackgroundMicPolicy.decide(engineRunning = false, injectRunning = false, injectOpening = false),
        )
        assertEquals(
            BackgroundMicPolicy.Action.RELEASE_LOCAL_PREVIEW,
            BackgroundMicPolicy.decide(engineRunning = true, injectRunning = false, injectOpening = false),
        )
        assertEquals(
            BackgroundMicPolicy.Action.KEEP_ALIVE_FOR_INJECTION,
            BackgroundMicPolicy.decide(engineRunning = true, injectRunning = true, injectOpening = false),
        )
        assertEquals(
            BackgroundMicPolicy.Action.KEEP_ALIVE_FOR_INJECTION,
            BackgroundMicPolicy.decide(engineRunning = true, injectRunning = false, injectOpening = true),
        )
    }

    @Test
    fun sourceGuardsConfirmMonotonicSubmitHopPreRollAndBackgroundReleaseWiring() {
        fun source(rel: String): String {
            val candidates = listOf(File("src/main/java/com/rvc/app/$rel"), File("android/app/src/main/java/com/rvc/app/$rel"))
            return candidates.firstOrNull { it.isFile }?.readText() ?: error("missing $rel")
        }
        val preview = source("AppAudioPreview.kt")
        assertTrue("submitHop 必须使用与 NativeRvcEngine 同源的 System.nanoTime()", preview.contains("nextHopAt = System.nanoTime()"))
        assertTrue("rvc-playback 必须等待起播预充后再 track.play()", preview.contains("PlaybackPacingPolicy.shouldFinishPreRoll("))
        assertTrue("rvc-playback 必须使用单时钟节拍策略", preview.contains("PlaybackPacingPolicy.computeParkNanos("))

        val vm = source("RvcViewModel.kt")
        assertTrue(vm.contains("BackgroundMicPolicy.decide("))
        assertTrue(vm.contains("BackgroundMicPolicy.Action.RELEASE_LOCAL_PREVIEW"))
        val releaseBlock = vm.substringAfter("BackgroundMicPolicy.Action.RELEASE_LOCAL_PREVIEW ->")
            .substringBefore("fun reconcileAfterForeground")
        assertTrue(
            "setHalActive(false) 必须在设置 suspendedLocalPreview 之前调用，避免被清零",
            releaseBlock.indexOf("setHalActive(false)") in 0 until releaseBlock.indexOf("suspendedLocalPreview = true"),
        )
    }
}
