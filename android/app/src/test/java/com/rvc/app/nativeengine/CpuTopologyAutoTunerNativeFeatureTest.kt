/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.nativeengine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class CpuTopologyAutoTunerNativeFeatureTest {
    @Test fun ortAffinityUsesOneBasedCpuIds() {
        assertEquals("1;2;3", CpuPin.ortThreadAffinities(4, listOf(0, 1, 2, 3)))
    }

    @Test fun ortAffinityCanRotateWorkersAcrossCoreList() {
        assertEquals("2;3", CpuPin.ortThreadAffinities(3, listOf(0, 1, 2, 3), startOffset = 1))
    }

    @Test fun linuxAffinityMaskRemainsZeroBased() {
        assertEquals("0xd", CpuPin.affinityMask(listOf(0, 2, 3)))
    }

    @Test fun sm8750TopologyKeepsBothOryonPerformanceClasses() {
        val cores = listOf(CpuCore(0, 4_320_000L), CpuCore(1, 4_320_000L)) +
            (2..7).map { CpuCore(it, 3_530_000L) }
        assertEquals((0..7).toList(), CpuTopology.bigCoreIds(cores))
    }

    @Test fun dimensity1080TopologySelectsItsTwoFastCores() {
        val cores = listOf(CpuCore(0, 2_600_000L), CpuCore(1, 2_600_000L)) +
            (2..7).map { CpuCore(it, 2_000_000L) }
        assertEquals(listOf(0, 1), CpuTopology.bigCoreIds(cores))
    }

    @Test fun absoluteFrequencyFloorRetainsCoreAtBoundary() {
        assertEquals(listOf(0), CpuTopology.bigCoreIds(listOf(CpuCore(0, CpuTopology.BIG_CORE_MIN_KHZ))))
    }

    /** T-187：最慢的一档正好卡在 85% 也是小核；夹在中间的那档（骁龙 765G 的 2.2 GHz A76）照旧算大核。 */
    @Test fun exactEightyFivePercentKeepsAMiddleCoreButNotTheSlowestOne() {
        assertEquals(listOf(1), CpuTopology.bigCoreIds(listOf(CpuCore(0, 2_210_000L), CpuCore(1, 2_600_000L))))
        val threeSteps = listOf(CpuCore(0, 1_900_000L), CpuCore(1, 2_210_000L), CpuCore(2, 2_600_000L))
        assertEquals(listOf(1, 2), CpuTopology.bigCoreIds(threeSteps))
    }

    @Test fun belowAbsoluteAndRelativeThresholdCoreIsExcluded() {
        val cores = listOf(CpuCore(0, 2_209_999L), CpuCore(1, 2_600_000L))
        assertEquals(listOf(1), CpuTopology.bigCoreIds(cores))
    }

    @Test fun unknownFrequencyRemainsEligible() {
        assertEquals(listOf(2), CpuTopology.bigCoreIds(listOf(CpuCore(2, null))))
    }

    @Test fun allUnknownFrequenciesRemainEligibleAndSorted() {
        assertEquals(listOf(0, 3, 7), CpuTopology.bigCoreIds(listOf(CpuCore(7, null), CpuCore(3, null), CpuCore(0, null))))
    }

    @Test fun emptyTopologyProducesNoBigCoreIds() {
        assertTrue(CpuTopology.bigCoreIds(emptyList()).isEmpty())
    }

    @Test fun topologyResultIsSortedByCpuId() {
        val cores = listOf(CpuCore(4, 3_000_000L), CpuCore(0, 3_000_000L), CpuCore(2, 3_000_000L))
        assertEquals(listOf(0, 2, 4), CpuTopology.bigCoreIds(cores))
    }

    @Test fun sysfsReaderSortsCpusAndFallsBackToScalingFrequency() = withCpuRoot { root ->
        cpu(root, 2, online = "1", scaling = "2600000")
        cpu(root, 0, online = "1", maximum = "2400000")
        cpu(root, 1, online = "1", maximum = "2000000")
        assertEquals(listOf(CpuCore(0, 2_400_000L), CpuCore(1, 2_000_000L), CpuCore(2, 2_600_000L)), CpuTopology.readOnlineCores(root))
    }

    @Test fun sysfsReaderSkipsOfflineAndNonCpuDirectories() = withCpuRoot { root ->
        cpu(root, 0, online = "1", maximum = "2800000")
        cpu(root, 1, online = "0", maximum = "3000000")
        File(root, "cpufreq").mkdirs()
        File(root, "cpuX").mkdirs()
        assertEquals(listOf(CpuCore(0, 2_800_000L)), CpuTopology.readOnlineCores(root))
    }

    @Test fun malformedSysfsFrequencyStaysUnknownRatherThanDroppingCpu() = withCpuRoot { root ->
        cpu(root, 3, online = "1", maximum = "not-a-frequency")
        assertEquals(listOf(CpuCore(3, null)), CpuTopology.readOnlineCores(root))
    }

    @Test fun missingOnlineFlagDoesNotDropDiscoveredCpu() = withCpuRoot { root ->
        val dir = File(root, "cpu5/cpufreq")
        assertTrue(dir.mkdirs())
        File(dir, "cpuinfo_max_freq").writeText("1900000")
        assertEquals(listOf(CpuCore(5, 1_900_000L)), CpuTopology.readOnlineCores(root))
    }

    @Test fun flagshipFourEligibleCoresUseBalancedTwoPlusTwoPlan() {
        val plan = DeviceTierAutoTuner.recommend(8, listOf(0, 1, 2, 3))
        assertEquals(2, plan.featureThreads)
        assertEquals(2, plan.synthThreads)
        assertEquals(4, plan.totalThreads)
    }

    @Test fun threeEligibleCoresUseOneFeatureAndTwoSynthThreads() {
        val plan = DeviceTierAutoTuner.recommend(8, listOf(0, 1, 2))
        assertEquals(1, plan.featureThreads)
        assertEquals(2, plan.synthThreads)
    }

    @Test fun twoEligibleCoresUseSingleThreadPerStage() {
        val plan = DeviceTierAutoTuner.recommend(8, listOf(0, 1))
        assertEquals(1, plan.featureThreads)
        assertEquals(1, plan.synthThreads)
    }

    @Test fun unavailableTopologyFallsBackToLogicalCoreCount() {
        val plan = DeviceTierAutoTuner.recommend(8, emptyList())
        assertEquals(4, plan.totalThreads)
        assertTrue(plan.bigCoreIds.isEmpty())
    }

    @Test fun requestedThreadCountsAreClampedToSupportedRange() {
        val plan = DeviceTierAutoTuner.recommend(8, listOf(0, 1), requestedFeatureThreads = 9, requestedSynthThreads = -3)
        assertEquals(8, plan.featureThreads)
        assertEquals(1, plan.synthThreads)
        assertEquals(9, plan.totalThreads)
    }

    @Test fun partialThreadOverrideUsesDefaultsForZeroSide() {
        val plan = DeviceTierAutoTuner.recommend(4, listOf(0, 1, 2), requestedSynthThreads = 4)
        assertEquals(1, plan.featureThreads)
        assertEquals(4, plan.synthThreads)
    }

    @Test fun explicitSerialRequestIsPreserved() {
        assertTrue(DeviceTierAutoTuner.recommend(4, listOf(0, 1), requestedSerial = true).serial)
    }

    @Test fun invalidAndDuplicateCoreIdsAreFilteredAndNormalized() {
        val plan = DeviceTierAutoTuner.recommend(6, listOf(4, -1, 2, 4, 1))
        assertEquals(listOf(1, 2, 4), plan.bigCoreIds)
        assertEquals(3, plan.totalThreads)
    }

    @Test fun logicalCoreCountIsClampedToAtLeastOne() {
        assertEquals(2, DeviceTierAutoTuner.recommend(0, emptyList()).totalThreads)
    }

    @Test fun tierBoundaryAtTwoCoresIsPowerSave() {
        assertEquals(DeviceTierAutoTuner.NativeEngineTier.POWER_SAVE, DeviceTierAutoTuner.recommendTier(2))
    }

    @Test fun threeThroughFiveCoresRecommendStandardTier() {
        assertEquals(DeviceTierAutoTuner.NativeEngineTier.STANDARD, DeviceTierAutoTuner.recommendTier(3))
        assertEquals(DeviceTierAutoTuner.NativeEngineTier.STANDARD, DeviceTierAutoTuner.recommendTier(5))
    }

    @Test fun sixOrMoreCoresRecommendAdvancedTier() {
        assertEquals(DeviceTierAutoTuner.NativeEngineTier.ADVANCED, DeviceTierAutoTuner.recommendTier(6))
    }

    private fun withCpuRoot(block: (File) -> Unit) {
        val root = Files.createTempDirectory("cpu-topology-test").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }

    private fun cpu(root: File, id: Int, online: String, maximum: String? = null, scaling: String? = null) {
        val dir = File(root, "cpu$id")
        assertTrue(dir.mkdirs())
        File(dir, "online").writeText(online)
        if (maximum != null || scaling != null) {
            val cpufreq = File(dir, "cpufreq")
            assertTrue(cpufreq.mkdirs())
            maximum?.let { File(cpufreq, "cpuinfo_max_freq").writeText(it) }
            scaling?.let { File(cpufreq, "scaling_max_freq").writeText(it) }
        }
    }
}
