/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertArrayEquals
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
    fun mutedPlaybackDropsStaleOutputAndKeepsNewestHopPlusEightyMilliseconds() {
        val block = 960 // 20 ms at 48 kHz
        val hop = 14_400 // standard tier: 300 ms at 48 kHz
        val backlogFromLog = 980 * 48
        val trim = PlaybackPacingPolicy.mutedBacklogTrimSamples(backlogFromLog, block, hop)
        val expectedKeep = hop + block * 4
        assertEquals(backlogFromLog - expectedKeep, trim)
        assertEquals(expectedKeep, backlogFromLog - trim)
    }

    @Test
    fun mutedBacklogThresholdAndKeepTrackAllThreeInferenceHopTiers() {
        val block = 960 // 20 ms at 48 kHz
        val hops = listOf(12_000, 14_400, 24_000) // advanced 250 ms, standard 300 ms, power-save 500 ms
        for (hop in hops) {
            val threshold = maxOf(hop * 2, block * 20)
            val keep = hop + block * 4
            assertEquals(0, PlaybackPacingPolicy.mutedBacklogTrimSamples(hop, block, hop))
            assertEquals(0, PlaybackPacingPolicy.mutedBacklogTrimSamples(threshold - 1, block, hop))
            assertEquals(threshold - keep, PlaybackPacingPolicy.mutedBacklogTrimSamples(threshold, block, hop))
            assertEquals(keep, threshold - PlaybackPacingPolicy.mutedBacklogTrimSamples(threshold, block, hop))
            assertEquals(0, PlaybackPacingPolicy.mutedBacklogTrimSamples(0, block, hop))
        }
    }

    @Test
    fun liveInjectionUsesTenMillisecondAbsoluteClockAndTrimsOnlyStaleBacklog() {
        val policy = com.rvc.app.inject.LiveInjectionBacklogPolicy
        assertEquals(10_000_000L, policy.advanceDeadline(100_000_000L, 105_000_000L) - 100_000_000L)
        assertEquals(200_000_001L, policy.advanceDeadline(100_000_000L, 200_000_001L))
        assertEquals(0, policy.trimSamples(5_760, 5_760, 2_400))
        assertEquals(3_361, policy.trimSamples(5_761, 5_760, 2_400))
        assertEquals(1_920, policy.trimSamples(3_840, 1_920, 1_920))
    }

    @Test
    fun liveInjectionShortRingTrimKeepsNewestSamplesInFifoOrder() {
        val ring = com.rvc.app.inject.ShortRing(16)
        val input = ShortArray(16) { (it + 1).toShort() }
        ring.write(input, 0, input.size)
        assertEquals(12, ring.trimToLatest(4))
        val output = ShortArray(4)
        assertEquals(4, ring.read(output, 0, output.size))
        assertArrayEquals(shortArrayOf(13, 14, 15, 16), output)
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
        assertTrue("submitHop 必须使用与 NativeRvcEngine 同源的 System.nanoTime()", preview.contains("engine.submitHop(it, System.nanoTime())"))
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

    @Test
    fun shellMicHandoffTriggersOnlyInActiveBoundShizukuAndRespectsRetryCooldown() {
        assertFalse(
            ShellMicHandoffPolicy.shouldAttemptShellMic(
                injectMode = com.rvc.app.inject.InjectMode.NORMAL,
                injectRunning = true,
                shizukuBound = true,
                usingShellMic = false,
                nowMs = 10_000L,
                lastFailedAttemptMs = 0L,
            ),
        )
        assertFalse(
            ShellMicHandoffPolicy.shouldAttemptShellMic(
                injectMode = com.rvc.app.inject.InjectMode.ROOT,
                injectRunning = true,
                shizukuBound = true,
                usingShellMic = false,
                nowMs = 10_000L,
                lastFailedAttemptMs = 0L,
            ),
        )
        assertTrue(
            ShellMicHandoffPolicy.shouldAttemptShellMic(
                injectMode = com.rvc.app.inject.InjectMode.SHIZUKU,
                injectRunning = true,
                shizukuBound = true,
                usingShellMic = false,
                nowMs = 10_000L,
                lastFailedAttemptMs = 0L,
            ),
        )
        // Inside retry cooldown after failure -> must not tight-loop Binder.
        assertFalse(
            ShellMicHandoffPolicy.shouldAttemptShellMic(
                injectMode = com.rvc.app.inject.InjectMode.SHIZUKU,
                injectRunning = true,
                shizukuBound = true,
                usingShellMic = false,
                nowMs = 11_000L,
                lastFailedAttemptMs = 10_000L,
            ),
        )
        // After cooldown expires -> retry allowed.
        assertTrue(
            ShellMicHandoffPolicy.shouldAttemptShellMic(
                injectMode = com.rvc.app.inject.InjectMode.SHIZUKU,
                injectRunning = true,
                shizukuBound = true,
                usingShellMic = false,
                nowMs = 13_500L,
                lastFailedAttemptMs = 10_000L,
            ),
        )
    }

    @Test
    fun shellMicFallbackTriggersOnErrorOrDisconnectAndStaysActiveOnHealthyPull() {
        assertFalse(
            ShellMicHandoffPolicy.shouldFallbackToLocalMic(
                usingShellMic = true,
                injectMode = com.rvc.app.inject.InjectMode.SHIZUKU,
                injectRunning = true,
                shizukuBound = true,
                pullResult = 960,
            ),
        )
        assertFalse(
            ShellMicHandoffPolicy.shouldFallbackToLocalMic(
                usingShellMic = true,
                injectMode = com.rvc.app.inject.InjectMode.SHIZUKU,
                injectRunning = true,
                shizukuBound = true,
                pullResult = 0,
            ),
        )
        assertTrue(
            ShellMicHandoffPolicy.shouldFallbackToLocalMic(
                usingShellMic = true,
                injectMode = com.rvc.app.inject.InjectMode.SHIZUKU,
                injectRunning = true,
                shizukuBound = true,
                pullResult = -1,
            ),
        )
        assertTrue(
            ShellMicHandoffPolicy.shouldFallbackToLocalMic(
                usingShellMic = true,
                injectMode = com.rvc.app.inject.InjectMode.SHIZUKU,
                injectRunning = false,
                shizukuBound = true,
                pullResult = 960,
            ),
        )
        assertTrue(
            ShellMicHandoffPolicy.shouldFallbackToLocalMic(
                usingShellMic = true,
                injectMode = com.rvc.app.inject.InjectMode.SHIZUKU,
                injectRunning = true,
                shizukuBound = false,
                pullResult = 960,
            ),
        )
        assertTrue(
            ShellMicHandoffPolicy.shouldFallbackToLocalMic(
                usingShellMic = true,
                injectMode = com.rvc.app.inject.InjectMode.SHIZUKU,
                injectRunning = true,
                shizukuBound = true,
                pullResult = 0,
                consecutiveEmptyPulls = ShellMicHandoffPolicy.MAX_CONSECUTIVE_EMPTY_PULLS,
            ),
        )
    }

    @Test
    fun shellMicLifecycleGateBlocksStaleSessionStopAndInFlightStartCancellation() {
        val gate = com.rvc.app.inject.ShellMicLifecycleGate()

        // Scenario 1 (latch race): Old session delays close while new session starts -> old STOP must be NO-OP.
        val oldToken = gate.beginStart()
        assertTrue(gate.publishIfCurrent(oldToken, serviceStillAlive = true))
        assertTrue(gate.isActive(oldToken))

        val newToken = gate.beginStart()
        assertTrue(newToken > oldToken)
        assertFalse(gate.isActive(oldToken))
        assertTrue(gate.publishIfCurrent(newToken, serviceStillAlive = true))
        assertTrue(gate.isActive(newToken))

        // Delayed old session STOP arrives AFTER new session started.
        assertFalse("Stale STOP(oldToken) must not stop new session", gate.requestStop(oldToken))
        assertTrue("New session must remain active after stale STOP", gate.isActive(newToken))

        // Matching STOP(newToken) succeeds cleanly.
        assertTrue(gate.requestStop(newToken))
        assertFalse(gate.isActive(newToken))

        // Scenario 2: STOP arrives while START is mid-AudioRecord-construction -> publish MUST fail closed.
        val raceToken = gate.beginStart()
        assertTrue(gate.requestStop(raceToken))
        assertFalse(
            "In-flight START cancelled by STOP must not publish",
            gate.publishIfCurrent(raceToken, serviceStillAlive = true),
        )
        assertFalse(gate.isActive(raceToken))

        // Scenario 3: Force STOP(0) from disarm/watchdog invalidates an in-flight START too.
        val disarmRaceToken = gate.beginStart()
        assertTrue(gate.requestStop(0L))
        assertFalse(gate.publishIfCurrent(disarmRaceToken, serviceStillAlive = true))

        // Scenario 4: Active token stopped or reader exited must be permanently retired (late publish rejected).
        val retiredStopToken = gate.beginStart()
        assertTrue(gate.publishIfCurrent(retiredStopToken, serviceStillAlive = true))
        assertTrue(gate.requestStop(retiredStopToken))
        assertFalse(gate.publishIfCurrent(retiredStopToken, serviceStillAlive = true))

        val retiredExitToken = gate.beginStart()
        assertTrue(gate.publishIfCurrent(retiredExitToken, serviceStillAlive = true))
        gate.markReaderExited(retiredExitToken)
        assertFalse(gate.isActive(retiredExitToken))
        assertFalse(gate.publishIfCurrent(retiredExitToken, serviceStillAlive = true))
    }

    @Test
    fun shellCaptureUidGuardEnforcesFourQuadrantFailClosedPolicy() {
        assertTrue(com.rvc.app.inject.ShellMicLifecycleGate.isAllowedShellCaptureUid(2000, 2000))
        // a1fe6ef real device: uid=0 injector + native_setup(2000) made WeChat report "mic occupied"; fail closed again.
        assertFalse(com.rvc.app.inject.ShellMicLifecycleGate.isAllowedShellCaptureUid(0, 2000))
        assertFalse(com.rvc.app.inject.ShellMicLifecycleGate.isAllowedShellCaptureUid(0, 0))
        assertFalse(com.rvc.app.inject.ShellMicLifecycleGate.isAllowedShellCaptureUid(1000, 2000))
        assertFalse(com.rvc.app.inject.ShellMicLifecycleGate.isAllowedShellCaptureUid(2000, 1000))
        assertFalse(com.rvc.app.inject.ShellMicLifecycleGate.isAllowedShellCaptureUid(10234, 10234))
    }

    @Test
    fun rootShizukuServerLaunchesInjectorViaSu2000AndNeverFallsBackToUid0UserService() {
        val p = com.rvc.app.inject.InjectorLaunchPolicy
        assertEquals(com.rvc.app.inject.InjectorLaunchPolicy.Route.SELF_LAUNCH, p.initialRoute(serverUid = 0, compatSelf = false, selfOk = false))
        assertFalse(p.mayFallbackToUserService(0))
        assertTrue(p.mayFallbackToUserService(2000))
        assertTrue(p.mayFallbackToUserService(-1))
    }

    @Test
    fun whaleInjectorServiceNeverForcesNativeAttributionFallbackAndKeepsUidGuard() {
        val candidates = listOf(
            File("src/main/java/com/rvc/app/inject/WhaleInjectorService.kt"),
            File("android/app/src/main/java/com/rvc/app/inject/WhaleInjectorService.kt"),
        )
        val service = candidates.firstOrNull { it.isFile }?.readText() ?: error("missing WhaleInjectorService.kt")
        assertTrue(service.contains("forceNativeFallback = false,"))
        assertFalse(service.contains("shouldForceShellAttributionFallback"))
        assertTrue(service.contains("ShellMicLifecycleGate.isAllowedShellCaptureUid(uidNow, ShellAudioRecord.REC_UID)"))
    }

    @Test
    fun shellConcurrentCapturePolicyEnablesA11yVoiceRecognitionOnNonVivoAndRestoresCleanly() {
        assertTrue(
            com.rvc.app.inject.ShellConcurrentCapturePolicy.shouldPreEnableA11y(
                sdkInt = 37,
                manufacturer = "Xiaomi",
                brand = "Xiaomi",
                autoNoExclude = false,
            ),
        )
        assertFalse(
            com.rvc.app.inject.ShellConcurrentCapturePolicy.shouldPreEnableA11y(
                sdkInt = 35,
                manufacturer = "vivo",
                brand = "iQOO",
                autoNoExclude = false,
            ),
        )
        assertFalse(
            com.rvc.app.inject.ShellConcurrentCapturePolicy.shouldPreEnableA11y(
                sdkInt = 37,
                manufacturer = "Xiaomi",
                brand = "Xiaomi",
                autoNoExclude = true,
            ),
        )
        assertEquals(6, com.rvc.app.inject.ShellConcurrentCapturePolicy.effectiveCaptureSource(1, a11yBoostActive = true))
        assertEquals(1, com.rvc.app.inject.ShellConcurrentCapturePolicy.effectiveCaptureSource(1, a11yBoostActive = false))

        val enabled = com.rvc.app.inject.ShellConcurrentCapturePolicy.buildA11yUidList(listOf(10100, 10200), true)
        assertEquals(listOf(10100, 10200, 2000), enabled.toList())
        val restored = com.rvc.app.inject.ShellConcurrentCapturePolicy.buildA11yUidList(listOf(10100, 2000, 10200), false)
        assertEquals(listOf(10100, 10200), restored.toList())
    }

    @Test
    fun shellCaptureExclusionPolicyAndServiceSourceGuardsKeepMicConcurrentAndAuthorized() {
        assertEquals(listOf(2000), com.rvc.app.inject.WhaleInjectorExclusionPolicy.shellCaptureUids(2000, 10234))
        assertEquals(emptyList<Int>(), com.rvc.app.inject.WhaleInjectorExclusionPolicy.shellCaptureUids(2000, 2000))
        assertEquals(emptyList<Int>(), com.rvc.app.inject.WhaleInjectorExclusionPolicy.shellCaptureUids(-1, 10234))

        fun source(rel: String): String {
            val candidates = listOf(File("src/main/java/com/rvc/app/$rel"), File("android/app/src/main/java/com/rvc/app/$rel"))
            return candidates.firstOrNull { it.isFile }?.readText() ?: error("missing $rel")
        }
        val service = source("inject/WhaleInjectorService.kt")
        assertTrue(service.contains("const val TX_MIC_START = 13"))
        assertTrue(service.contains("const val TX_MIC_PULL = 14"))
        assertTrue(service.contains("const val TX_MIC_STOP = 15"))
        assertTrue(service.contains("code == TX_ARM || code == TX_LIVE_PUSH || code == TX_MIC_START || code == TX_MIC_PULL || code == TX_MIC_STOP"))
        assertTrue(service.contains("WhaleInjectorExclusionPolicy.shellCaptureUids(ShellAudioRecord.REC_UID, callerUid)"))
        assertTrue(service.contains("if (autoNoExclude)"))
        assertTrue(service.contains("ShellMicLifecycleGate.isAllowedShellCaptureUid(uidNow, ShellAudioRecord.REC_UID)"))
        assertTrue(service.contains("setA11yServicesUids"))
        assertTrue(service.contains("synchronized(micRingLock)"))
        assertTrue(service.contains("micGate.publishIfCurrent(myToken"))
        assertTrue(service.contains("stopShellMic(0L, \"disarm: \$why\")"))
        assertTrue(service.contains("private val micPullBytes = ByteArray(MIC_CHUNK_SAMPLES * 2)"))
        assertTrue(service.contains("reply.writeByteArray(micPullBytes, 0, micPullBytes.size)"))

        val launcher = source("inject/WhaleShizukuLauncher.kt")
        val pullSection = launcher.substringAfter("fun pullShellMic(").substringBefore("fun stopShellMic(")
        assertTrue(pullSection.contains("if (!active)"))
        assertTrue(pullSection.contains("r.readByteArray(scratchBytes)"))
        assertFalse("pullShellMic must not allocate via createByteArray()", pullSection.contains("createByteArray"))
        assertTrue(launcher.contains("fun stopShellMic(sessionToken: Long)"))

        val preview = source("AppAudioPreview.kt")
        assertTrue(preview.contains("captureBuilder.setPrivacySensitive(false)"))
        assertTrue(preview.contains("ShellMicHandoffPolicy.shouldAttemptShellMic("))
        assertTrue(preview.contains("ShellMicHandoffPolicy.shouldFallbackToLocalMic("))
        assertTrue(preview.contains("val shellPullBytes = ByteArray(INPUT_BLOCK * 2)"))
        // 复审 #3：shell token 归控制线程所有，只停一次；会话收尾只置关闭、不等远端。
        assertTrue(preview.contains("shellControl.shutdown()"))
        assertTrue(source("ShellMicControl.kt").contains("ownedToken = 0L"))
    }

    @Test
    fun shizukuPresetsIncludesDefaultAudioSourceZeroWheneverMicIsSelected() {
        val defaultPresets = VirtualMicEngine.shizukuPresets(VirtualMicEngine.DEFAULT_TARGETS).toSet()
        assertEquals(setOf(0, 1, 5, 6, 7, 9, 10), defaultPresets)

        val emptyFallback = VirtualMicEngine.shizukuPresets(emptyList()).toSet()
        assertEquals(setOf(0, 1, 5, 6, 7, 9, 10), emptyFallback)

        val voiceCommOnly = VirtualMicEngine.shizukuPresets(listOf(VirtualMicEngine.Target.VOICE_COMMUNICATION)).toSet()
        assertEquals(setOf(7), voiceCommOnly)
    }
}
