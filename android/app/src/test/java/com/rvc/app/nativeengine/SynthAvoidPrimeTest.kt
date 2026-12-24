/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 性能 P7：合成避开超大核（默认关，开发者 A/B），以及报告头完整打印 P5 / P6 / P7 与实际优先级 / 绑核。 */
class SynthAvoidPrimeTest {

    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private val sm8750 = (0..5).map { CpuCore(it, 3_532_800L) } + listOf(CpuCore(6, 4_320_000L), CpuCore(7, 4_320_000L))

    @Test
    fun offByDefaultAndMovesSynthesisToTheSecondClusterWhenOn() {
        val plan = CpuTopology.planHomogeneousStages(sm8750)
        val aux = CpuTopology.planAuxStages(sm8750)
        assertFalse("默认关：先拿真机 A/B 数据再决定", InferenceSchedule().synthAvoidPrime)
        assertEquals(listOf(6, 7), InferenceSchedulePolicy.synthCores(InferenceSchedule(), plan.synCores, aux.synAltCores))
        val on = InferenceSchedule(synthAvoidPrime = true)
        val moved = InferenceSchedulePolicy.synthCores(on, plan.synCores, aux.synAltCores)
        assertEquals(listOf(4, 5), moved)
        val busy = (plan.featCores + aux.f0Cores).toSet()
        assertTrue("挪过去后与特征 / 音高核互不重叠", moved.none { it in busy })
        assertEquals("线程数规划不变", 2, plan.synThreads)
    }

    @Test
    fun withoutASpareSameClusterPairSynthesisStaysWhereItWas() {
        val onePlusThreePlusFour = (0..3).map { CpuCore(it, 1_800_000L) } + (4..6).map { CpuCore(it, 2_800_000L) } + CpuCore(7, 3_200_000L)
        val plan = CpuTopology.planHomogeneousStages(onePlusThreePlusFour)
        val aux = CpuTopology.planAuxStages(onePlusThreePlusFour)
        val on = InferenceSchedule(synthAvoidPrime = true)
        assertEquals(plan.synCores, InferenceSchedulePolicy.synthCores(on, plan.synCores, aux.synAltCores))
        assertTrue(InferenceSchedulePolicy.summary(on, null, null, null, synAltCores = aux.synAltCores).contains("留在原簇"))
    }

    @Test
    fun reportHeaderPrintsAllThreeSwitchesWithEffectivePriorityAndPinning() {
        val on = InferenceSchedule(lowPriorityWorkers = true, parallelF0 = true, synthAvoidPrime = true)
        val line = InferenceSchedulePolicy.summary(
            on, featNice = -4, synNice = -4, ortWorkerNice = -4,
            f0Nice = -4,
            featCores = listOf(0, 1),
            f0Cores = listOf(2, 3),
            synCores = listOf(4, 5),
            synAltCores = listOf(4, 5),
        )
        assertEquals(
            "P5 推理让出 UI=开 | nice 特征=-4 合成=-4 音高=-4 ORT工作线程(继承)=-4 | P6 并行音高=开 | " +
                "P7 合成避开超大核=开 | 绑核 特征=[0, 1] 音高=[2, 3] 合成=[4, 5]",
            line,
        )
        val legacy = InferenceSchedulePolicy.summary(
            InferenceSchedule(lowPriorityWorkers = false, parallelF0 = false, synthAvoidPrime = false),
            featNice = -19, synNice = -19, ortWorkerNice = -16,
            featCores = listOf(0, 1), f0Cores = listOf(2, 3), synCores = listOf(6, 7), synAltCores = listOf(4, 5),
        )
        assertTrue(legacy.contains("P5 推理让出 UI=关（对照）") && legacy.contains("P6 并行音高=关（对照）") && legacy.contains("P7 合成避开超大核=关"))
        assertTrue(legacy.contains("音高=随特征 合成=[6, 7]"))
    }

    @Test
    fun engineRoutesTheChosenCoresToBothTheSynThreadAndItsOrtSession() {
        val engine = source("nativeengine/NativeRvcEngine.kt")
        val plan = engine.substringAfter("    private fun effThreads() {").substringBefore("\n    }\n")
        assertTrue(plan.contains("synStageCores = InferenceSchedulePolicy.synthCores(schedule, stagePlan.synCores, auxPlan.synAltCores)"))
        assertFalse("不再无条件写死同簇规划的合成核", plan.contains("synStageCores = stagePlan.synCores"))
        assertTrue("whale-syn 线程按 synStageCores 绑核", engine.contains("val pinCores = synStageCores.firstOrNull()?.let { listOf(it) } ?: workerCpuIds"))
        assertTrue("生成器会话的 ORT 工作线程同样跟随", engine.contains("        InferenceStage.SYNTH -> synStageCores"))
        assertTrue(engine.contains("prefs.getBoolean(InferenceSchedulePolicy.KEY_SYNTH_AVOID_PRIME, false)"))
        val settings = source("GlassSettingsScreen.kt").substringAfter("private fun InferenceScheduleSwitches()")
        assertTrue(settings.contains("InferenceSchedulePolicy.KEY_SYNTH_AVOID_PRIME, on"))
    }
}
