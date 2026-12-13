/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrBCpuAndNoiseFloorTest {

    private fun src(rel: String): String {
        val candidates = listOf(File("src/main/java/com/rvc/app/$rel"), File("android/app/src/main/java/com/rvc/app/$rel"))
        return candidates.firstOrNull { it.isFile }?.readText() ?: error("missing $rel")
    }

    @Test
    fun sm8750FrequencyDescOrderingPlaces4320MHzPrimeCoresFirst() {
        // Real Xiaomi 15 Pro (sm8750) sysfs topology captured in PR-A telemetry.
        val sm8750 = (0..5).map { CpuCore(it, 3_532_800L) } +
            listOf(CpuCore(6, 4_320_000L), CpuCore(7, 4_320_000L))
        assertEquals(listOf(6, 7, 0, 1, 2, 3, 4, 5), CpuTopology.bigCoreIdsByFrequencyDesc(sm8750))
    }

    @Test
    fun sm8750HomogeneousStagePlanKeepsSynthOnPrimeClusterAndFeatureOnPerfCluster() {
        val sm8750 = (0..5).map { CpuCore(it, 3_532_800L) } +
            listOf(CpuCore(6, 4_320_000L), CpuCore(7, 4_320_000L))
        val plan = CpuTopology.planHomogeneousStages(sm8750)
        assertEquals(listOf(6, 7), plan.synCores)
        assertEquals(listOf(0, 1), plan.featCores)
        assertEquals(2, plan.synThreads)
        assertEquals(2, plan.featThreads)
        assertTrue("Feature and synth stages must not share cores", plan.featCores.intersect(plan.synCores.toSet()).isEmpty())
    }

    @Test
    fun homogeneousStagePlanHandlesOnePlusThreePlusFourAndDimensity1080Cleanly() {
        val onePlusThreePlusFour = listOf(
            CpuCore(0, 1_800_000L),
            CpuCore(1, 1_800_000L),
            CpuCore(2, 1_800_000L),
            CpuCore(3, 1_800_000L),
            CpuCore(4, 2_800_000L),
            CpuCore(5, 2_800_000L),
            CpuCore(6, 2_800_000L),
            CpuCore(7, 3_200_000L),
        )
        val p134 = CpuTopology.planHomogeneousStages(onePlusThreePlusFour)
        assertEquals(listOf(7), p134.featCores)
        assertEquals(listOf(4, 5), p134.synCores)
        assertEquals(1, p134.featThreads)
        assertEquals(2, p134.synThreads)

        val dimensity1080 = (0..5).map { CpuCore(it, 2_000_000L) } +
            listOf(CpuCore(6, 2_600_000L), CpuCore(7, 2_600_000L))
        val p1080 = CpuTopology.planHomogeneousStages(dimensity1080)
        assertEquals(1, p1080.featThreads)
        assertEquals(1, p1080.synThreads)
        assertEquals(listOf(6, 7), p1080.synCores)
    }

    @Test
    fun ortStageAffinitiesAssignSameClusterWorkerCoreWithoutCrossClusterOverlap() {
        // Caller pins to stageCores[0], ORT intra-op worker pins to stageCores[1] (1-based ID).
        val featAff = CpuPin.ortStageAffinities(threadCount = 2, stageCoreIds = listOf(0, 1))
        val synAff = CpuPin.ortStageAffinities(threadCount = 2, stageCoreIds = listOf(6, 7))
        assertEquals("2", featAff)
        assertEquals("8", synAff)
        assertNull(CpuPin.ortStageAffinities(threadCount = 1, stageCoreIds = listOf(6, 7)))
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
    fun rnNoiseDefaultsEnabledAndEngineUsesDirectGateDbWithoutHardAdaptiveCut() {
        val core = src("RvcCore.kt")
        assertTrue(
            "RNNoise should default ON so built-in librnnoise.so filters static without hard-muting soft speech",
            core.contains("fun rnNoiseEnabled(): Boolean = prefs.getBoolean(\"rnnoise_enabled\", true)"),
        )
        val engine = src("nativeengine/NativeRvcEngine.kt")
        assertTrue(engine.contains("CpuTopology.planHomogeneousStages(onlineCores)"))
        assertTrue(engine.contains("CpuPin.ortStageAffinities(threads, stageCores.ifEmpty { workerCpuIds })"))
        assertTrue(engine.contains("speechGate.inspect(win48, pcm48.size, config.gateDb)"))
        assertFalse(engine.contains("AdaptiveNoiseFloorTracker"))
    }

    @Test
    fun disjointAffinitiesPreserveFallbackOnSmallCoreLists() {
        assertNull(CpuPin.ortDisjointAffinities(threadCount = 1, prioritizedCoreIds = listOf(6, 7)))
        assertEquals("7", CpuPin.ortDisjointAffinities(threadCount = 2, prioritizedCoreIds = listOf(6, 7), startOffset = 0, stride = 2))
        assertEquals("8", CpuPin.ortDisjointAffinities(threadCount = 2, prioritizedCoreIds = listOf(6, 7), startOffset = 1, stride = 2))
        assertEquals(listOf(6, 7), CpuPin.stageCoreSubset(listOf(6, 7), startOffset = 0, stride = 2))
    }
}
