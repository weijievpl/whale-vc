/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 性能 P6：HuBERT 与音高真正并行，汇合安全（异常 / 中断路径）、拓扑分核、热切换与停机收口。 */
class ParallelF0Test {

    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun withoutAnExecutorTheOldSerialOrderIsKept() {
        val order = Collections.synchronizedList(mutableListOf<String>())
        val (p, s) = ParallelFeature.run(null, Callable { order += "f0"; 2 }) { order += "hubert"; 1 }
        assertEquals(1, p)
        assertEquals(2, s)
        assertEquals(listOf("hubert", "f0"), order)
    }

    @Test
    fun withAnExecutorBothStagesReallyRunAtTheSameTime() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val hubertStarted = CountDownLatch(1)
            val f0Started = CountDownLatch(1)
            // 两边互相等对方已开始：串行执行必然超时失败，只有真并行才能双双完成。
            val (p, s) = ParallelFeature.run(pool, Callable {
                f0Started.countDown()
                assertTrue(hubertStarted.await(5, TimeUnit.SECONDS))
                "f0"
            }) {
                hubertStarted.countDown()
                assertTrue(f0Started.await(5, TimeUnit.SECONDS))
                "hubert"
            }
            assertEquals("hubert", p)
            assertEquals("f0", s)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun aHubertFailureWaitsForTheF0TaskBeforeLeaving() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val f0Finished = AtomicBoolean(false)
            try {
                ParallelFeature.run(pool, Callable {
                    Thread.sleep(150)
                    f0Finished.set(true)
                    0
                }) { throw IllegalStateException("HuBERT 会话已关闭") }
                fail("应抛出 HuBERT 的异常")
            } catch (e: IllegalStateException) {
                assertEquals("HuBERT 会话已关闭", e.message)
                assertTrue("离开前音高任务必须已经跑完（不再读输入缓冲）", f0Finished.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun anF0FailureSurfacesWithItsOriginalType() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            try {
                ParallelFeature.run(pool, Callable<Int> { throw IllegalStateException("基频输出无效") }) { 1 }
                fail("应抛出音高异常")
            } catch (e: IllegalStateException) {
                assertEquals("基频输出无效", e.message)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun sm8750GetsSameClusterF0CoresAndOtherSocsFallBackToSerial() {
        val sm8750 = (0..5).map { CpuCore(it, 3_532_800L) } + listOf(CpuCore(6, 4_320_000L), CpuCore(7, 4_320_000L))
        val plan = CpuTopology.planHomogeneousStages(sm8750)
        val aux = CpuTopology.planAuxStages(sm8750)
        assertEquals(listOf(0, 1), plan.featCores)
        assertEquals(listOf(2, 3), aux.f0Cores)
        assertEquals(listOf(4, 5), aux.synAltCores)
        assertTrue("音高核与特征 / 合成核互不重叠", aux.f0Cores.intersect((plan.featCores + plan.synCores).toSet()).isEmpty())
        assertTrue(InferenceSchedulePolicy.parallelF0Effective(InferenceSchedule(), aux.f0Cores))
        assertFalse(InferenceSchedulePolicy.parallelF0Effective(InferenceSchedule(parallelF0 = false), aux.f0Cores))
        val onePlusThreePlusFour = (0..3).map { CpuCore(it, 1_800_000L) } + (4..6).map { CpuCore(it, 2_800_000L) } + CpuCore(7, 3_200_000L)
        val small = CpuTopology.planAuxStages(onePlusThreePlusFour)
        assertFalse("凑不出同簇 2 核就回退串行", InferenceSchedulePolicy.parallelF0Effective(InferenceSchedule(), small.f0Cores))
        assertTrue(InferenceSchedulePolicy.summary(InferenceSchedule(), null, null, null, f0Cores = small.f0Cores).contains("已回退串行"))
        assertTrue(InferenceSchedulePolicy.summary(InferenceSchedule(), null, null, null, f0Cores = listOf(2, 3)).contains("P6 并行音高=开"))
    }

    @Test
    fun engineJoinsInsideTheFeatureTaskAndShutsDownTheF0ThreadBeforeClosingSessions() {
        val engine = source("nativeengine/NativeRvcEngine.kt")
        val feature = engine.substringAfter("fun submitHop(").substringAfter("featExec.execute {").substringBefore("synExec.execute {")
        assertTrue(feature.contains("ParallelFeature.run(\n                    executor = if (parallelF0Active) f0Exec else null,"))
        assertTrue("汇合在 protect 之前", feature.indexOf("ParallelFeature.run(") < feature.indexOf("NativeProtect.applyFlat("))
        assertEquals("每块只读一次参数快照", 1, Regex("= generatorAtFeature\\.voice\\.value\\b").findAll(feature).count())
        for (model in listOf("fcpeFile", "rmvpeFile")) {
            assertTrue("音高会话的工作线程跟音高线程走", engine.contains("inferenceThreads.creating(InferenceStage.PITCH) { NativeOrtLoad.create(env, $model)"))
        }
        assertTrue(engine.contains("InferenceStage.PITCH -> if (parallelF0Active) f0StageCores else featStageCores"))
        val close = engine.substringAfter("private fun closeSessionsWhenWorkersExit()").substringBefore("\n    }\n")
        assertTrue("三个执行线程都退出后才关会话", close.contains("featExec.isTerminated && f0Exec.isTerminated && synExec.isTerminated") &&
            close.contains("f0Exec.awaitTermination(1, TimeUnit.SECONDS)"))
        assertEquals("停机两条路径都关音高线程", 2, Regex(Regex.escape("f0Exec.shutdownNow()")).findAll(engine).count())
        assertTrue("音高热切换仍在特征线程上换会话（此时音高线程空闲）",
            engine.contains("featExec.execute {\n                    synchronized(f0SwapLock) {"))
        assertTrue(source("GlassSettingsScreen.kt").contains("InferenceSchedulePolicy.KEY_PARALLEL_F0, on"))
    }
}
