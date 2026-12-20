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
    fun ortStageAffinitiesAssignSameClusterWorkerCoreAndRejectOversubscribedManualThreads() {
        // Caller pins to stageCores[0], ORT intra-op worker pins to stageCores[1] (1-based ID).
        val featAff = CpuPin.ortStageAffinities(threadCount = 2, stageCoreIds = listOf(0, 1))
        val synAff = CpuPin.ortStageAffinities(threadCount = 2, stageCoreIds = listOf(6, 7))
        assertEquals("2", featAff)
        assertEquals("8", synAff)
        assertNull(CpuPin.ortStageAffinities(threadCount = 1, stageCoreIds = listOf(6, 7)))
        // Manual 3..8 threads on a 2-core stage must return null instead of pinning two workers to the same CPU.
        assertNull(CpuPin.ortStageAffinities(threadCount = 3, stageCoreIds = listOf(6, 7)))
        assertNull(CpuPin.ortStageAffinities(threadCount = 8, stageCoreIds = listOf(0, 1)))
        // Distinct 4-core cluster supports 4 threads with zero duplicate IDs and no collision with caller core 0.
        val four = CpuPin.ortStageAffinities(threadCount = 4, stageCoreIds = listOf(0, 1, 2, 3))
        assertEquals("2;3;4", four)
        assertEquals(3, four!!.split(";").toSet().size)
    }

    @Test
    fun homogeneousStagePlanReadsAndPrefersRealSysfsL2SharedCacheClusters() {
        val tmpRoot = java.nio.file.Files.createTempDirectory("whale-cpu-l2-").toFile()
        try {
            fun addCpu(id: Int, maxKhz: Long, l2List: String) {
                val cpu = File(tmpRoot, "cpu$id")
                File(cpu, "cpufreq").mkdirs()
                File(cpu, "cache/index2").mkdirs()
                File(cpu, "cpufreq/cpuinfo_max_freq").writeText("$maxKhz\n")
                File(cpu, "cache/index2/shared_cpu_list").writeText("$l2List\n")
            }
            for (i in 0..5) addCpu(i, 3_532_800L, "0-5")
            for (i in 6..7) addCpu(i, 4_320_000L, "6-7")
            val cores = CpuTopology.readOnlineCores(tmpRoot)
            assertEquals("l2:0-5", cores[0].l2ClusterKey)
            assertEquals("l2:6-7", cores[6].l2ClusterKey)
            val plan = CpuTopology.planHomogeneousStages(cores)
            assertEquals(listOf(6, 7), plan.synCores)
            assertEquals(listOf(0, 1), plan.featCores)

            // Even if two distinct L2 clusters report the same frequency, L2 key keeps them separate.
            val sameFreqTwoL2 = listOf(
                CpuCore(0, 3_000_000L, "l2:0-1"),
                CpuCore(1, 3_000_000L, "l2:0-1"),
                CpuCore(2, 3_000_000L, "l2:2-3"),
                CpuCore(3, 3_000_000L, "l2:2-3"),
            )
            val sep = CpuTopology.planHomogeneousStages(sameFreqTwoL2)
            assertEquals(listOf(0, 1), sep.synCores)
            assertEquals(listOf(2, 3), sep.featCores)
        } finally {
            tmpRoot.deleteRecursively()
        }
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
        // 审查 B07：闭包内用局部长度 adv（不再引用调用方的 hop 数组），门限语义不变。
        assertTrue(engine.contains("speechGate.inspect(win48, adv, config.gateDb)"))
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
