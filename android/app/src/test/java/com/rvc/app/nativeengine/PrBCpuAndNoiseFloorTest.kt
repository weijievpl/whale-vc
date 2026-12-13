/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrBCpuAndNoiseFloorTest {

    @Test
    fun sm8750FrequencyDescOrderingPlaces4320MHzPrimeCoresFirst() {
        // Real Xiaomi 15 Pro (sm8750) sysfs topology captured in PR-A telemetry.
        val sm8750 = (0..5).map { CpuCore(it, 3_532_800L) } +
            listOf(CpuCore(6, 4_320_000L), CpuCore(7, 4_320_000L))
        assertEquals(listOf(6, 7, 0, 1, 2, 3, 4, 5), CpuTopology.bigCoreIdsByFrequencyDesc(sm8750))
    }

    @Test
    fun disjointAffinitiesGiveBothFeatureAndSynthStagesDedicatedPrimeCoresWithoutOverlap() {
        val prioritized = listOf(6, 7, 0, 1, 2, 3, 4, 5)
        val feat = CpuPin.ortDisjointAffinities(threadCount = 3, prioritizedCoreIds = prioritized, startOffset = 0, stride = 2)
        val syn = CpuPin.ortDisjointAffinities(threadCount = 3, prioritizedCoreIds = prioritized, startOffset = 1, stride = 2)
        // 1-based ORT IDs: cpu6->7, cpu0->1; cpu7->8, cpu1->2.
        assertEquals("7;1", feat)
        assertEquals("8;2", syn)
        val featSet = feat!!.split(";").toSet()
        val synSet = syn!!.split(";").toSet()
        assertTrue("Feature and synth ORT worker cores must not overlap", featSet.intersect(synSet).isEmpty())
    }

    @Test
    fun stageCoreSubsetSplitsFlagshipCoresCleanlyWithoutOverlap() {
        val prioritized = listOf(6, 7, 0, 1, 2, 3, 4, 5)
        val featSubset = CpuPin.stageCoreSubset(prioritized, startOffset = 0, stride = 2)
        val synSubset = CpuPin.stageCoreSubset(prioritized, startOffset = 1, stride = 2)
        assertEquals(listOf(6, 0, 2, 4), featSubset)
        assertEquals(listOf(7, 1, 3, 5), synSubset)
        assertTrue(featSubset.intersect(synSubset.toSet()).isEmpty())
    }

    @Test
    fun prioritizedAutoTunerGivesEightCoreFlagshipThreePlusThreeAndDimensity1080OnePlusOne() {
        val sm8750Plan = DeviceTierAutoTuner.recommendForPrioritizedCores(
            logicalCores = 8,
            prioritizedBigCoreIds = listOf(6, 7, 0, 1, 2, 3, 4, 5),
        )
        assertEquals(3, sm8750Plan.featureThreads)
        assertEquals(3, sm8750Plan.synthThreads)
        assertEquals(6, sm8750Plan.totalThreads)
        assertEquals(listOf(6, 7, 0, 1, 2, 3, 4, 5), sm8750Plan.bigCoreIds)

        val dimensity1080Plan = DeviceTierAutoTuner.recommendForPrioritizedCores(
            logicalCores = 8,
            prioritizedBigCoreIds = listOf(6, 7),
        )
        assertEquals(1, dimensity1080Plan.featureThreads)
        assertEquals(1, dimensity1080Plan.synthThreads)
        assertEquals(listOf(6, 7), dimensity1080Plan.bigCoreIds)
    }

    @Test
    fun adpfInferenceTargetIsEightyFivePercentOfActiveBlockBudget() {
        assertEquals(255_000_000L, AdpfHint.inferenceTargetNanos(300))
        assertEquals(212_500_000L, AdpfHint.inferenceTargetNanos(250))
        assertEquals(425_000_000L, AdpfHint.inferenceTargetNanos(500))
    }

    @Test
    fun adaptiveNoiseFloorCalibratesQuietRoomAndCapsBelowSpeech() {
        val tracker = AdaptiveNoiseFloorTracker()
        // Before 3 blocks, returns configured base gateDb unchanged.
        assertEquals(-60f, tracker.effectiveThresholdDb(-60f), 0.001f)
        tracker.observeBlockPeakDb(-48f)
        tracker.observeBlockPeakDb(-47.5f)
        assertEquals(-60f, tracker.effectiveThresholdDb(-60f), 0.001f)
        tracker.observeBlockPeakDb(-48f)

        val threshold = tracker.effectiveThresholdDb(-60f)
        // ~(-48 + 6) = -42 dBFS: cleanly gates -48 dB ambient floor while preserving speech at -30..-10 dB.
        assertTrue("Expected threshold in [-43, -41], got $threshold", threshold in -43f..-41f)
    }

    @Test
    fun adaptiveNoiseFloorIgnoresLoudSpeechSpikesAndAdaptsDownFast() {
        val tracker = AdaptiveNoiseFloorTracker()
        // Start with loud speech on first 5 blocks: floor must stay capped at -42 dB (threshold <= -36 dB).
        repeat(5) { tracker.observeBlockPeakDb(-15f) }
        assertTrue(tracker.effectiveThresholdDb(-60f) <= AdaptiveNoiseFloorTracker.MAX_ADAPTIVE_GATE_DB)

        // When user pauses in a quiet -56 dB room, floor drops rapidly.
        repeat(10) { tracker.observeBlockPeakDb(-56f) }
        assertTrue("Floor should drop below -52 dB, was ${tracker.currentFloorDb()}", tracker.currentFloorDb() < -52f)
        assertTrue("Effective threshold should drop below -46 dB", tracker.effectiveThresholdDb(-60f) < -46f)
    }

    @Test
    fun adaptiveNoiseFloorNeverDropsBelowConfiguredBaseGateDb() {
        val tracker = AdaptiveNoiseFloorTracker()
        repeat(10) { tracker.observeBlockPeakDb(-72f) }
        assertEquals(-60f, tracker.effectiveThresholdDb(-60f), 0.001f)
        assertEquals(-45f, tracker.effectiveThresholdDb(-45f), 0.001f)
    }

    @Test
    fun adaptiveNoiseFloorResetsCleanly() {
        val tracker = AdaptiveNoiseFloorTracker()
        repeat(5) { tracker.observeBlockPeakDb(-44f) }
        assertTrue(tracker.effectiveThresholdDb(-60f) > -50f)
        tracker.reset()
        assertEquals(-60f, tracker.effectiveThresholdDb(-60f), 0.001f)
    }

    @Test
    fun disjointAffinitiesPreserveFallbackOnSmallCoreLists() {
        assertNull(CpuPin.ortDisjointAffinities(threadCount = 1, prioritizedCoreIds = listOf(6, 7)))
        assertEquals("7", CpuPin.ortDisjointAffinities(threadCount = 2, prioritizedCoreIds = listOf(6, 7), startOffset = 0, stride = 2))
        assertEquals("8", CpuPin.ortDisjointAffinities(threadCount = 2, prioritizedCoreIds = listOf(6, 7), startOffset = 1, stride = 2))
        assertEquals(listOf(6, 7), CpuPin.stageCoreSubset(listOf(6, 7), startOffset = 0, stride = 2))
    }
}
