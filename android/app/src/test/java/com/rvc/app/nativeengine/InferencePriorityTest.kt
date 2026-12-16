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

/** 性能 P5：推理线程优先级归位（-19 → -4），ORT 工作线程不再继承 -16；采集 / 播放实时线程不动；可 A/B。 */
class InferencePriorityTest {

    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun lowPriorityIsTheDefaultAndLegacyStaysAvailableForAb() {
        val default = InferenceSchedule()
        assertTrue("默认即推荐值：让出界面", default.lowPriorityWorkers)
        assertEquals(-4, InferenceSchedulePolicy.workerNice(default))
        assertEquals(-4, InferenceSchedulePolicy.sessionCreationNice(default))
        val legacy = InferenceSchedule(lowPriorityWorkers = false)
        assertEquals(-19, InferenceSchedulePolicy.workerNice(legacy))
        assertNull("对照组保持建会话线程原值（旧行为）", InferenceSchedulePolicy.sessionCreationNice(legacy))
        assertTrue("推理仍高于普通后台", InferenceSchedulePolicy.WORKER_NICE_LOW < 0)
        assertTrue("但低于 UI 主线程（-10）", InferenceSchedulePolicy.WORKER_NICE_LOW > -10)
    }

    @Test
    fun reportHeaderShowsTheSwitchAndTheNiceActuallyInEffect() {
        val line = InferenceSchedulePolicy.summary(InferenceSchedule(), featNice = -4, synNice = -4, ortWorkerNice = -4)
        assertTrue(line.contains("P5 推理让出 UI=开"))
        assertTrue(line.contains("nice 特征=-4 合成=-4 音高=— ORT工作线程(继承)=-4"))
        assertTrue(InferenceSchedulePolicy.summary(InferenceSchedule(false), null, null, null).contains("关（对照）"))
        val telemetry = AudioTimelineTelemetry(capacity = 4)
        telemetry.beginSession(AudioTimelineTelemetry.SessionMeta(tierName = "STANDARD", blockMs = 300), startNanoTime = 1_000_000L)
        telemetry.updateScheduleSummary(line)
        assertTrue(telemetry.formatMarkdownReport().contains("- 推理调度: P5 推理让出 UI=开"))
    }

    @Test
    fun engineAppliesTheScheduleToWorkersAndOrtSessionCreation() {
        val engine = source("nativeengine/NativeRvcEngine.kt")
        val boost = engine.substringAfter("private fun boost(): Int? {").substringBefore("\n    }\n")
        assertTrue(boost.contains("InferenceSchedulePolicy.workerNice(schedule)"))
        assertFalse("推理线程不再写死 URGENT_AUDIO", boost.contains("THREAD_PRIORITY_URGENT_AUDIO"))
        val start = engine.substringAfter("    fun start() {").substringBefore("    private fun startEngine() {")
        val lower = start.indexOf("Process.setThreadPriority(creationNice)")
        val create = start.indexOf("startEngine()")
        val restore = start.indexOf("Process.setThreadPriority(callerNice)")
        assertTrue("建会话前降优先级、结束后在 finally 里恢复", lower in 0 until create && create < restore && start.contains("} finally {"))
        assertTrue(engine.contains("prefs.getBoolean(InferenceSchedulePolicy.KEY_LOW_PRIORITY, true)"))
        assertTrue(engine.contains("featNiceActual = boost()") && engine.contains("synNiceActual = boost()"))
    }

    @Test
    fun realtimeAudioThreadsKeepUrgentAudioAndTheSwitchIsDeveloperOnly() {
        val preview = source("AppAudioPreview.kt")
        assertEquals("采集 / 播放实时线程仍是 -19", 2, Regex("Process\\.setThreadPriority\\(Process\\.THREAD_PRIORITY_URGENT_AUDIO\\)").findAll(preview).count())
        val settings = source("GlassSettingsScreen.kt")
        val dev = settings.substringAfter("if (developerUnlocked)")
        assertTrue("开关只在开发者选项里", dev.contains("InferenceScheduleSwitches()"))
        assertTrue(settings.substringAfter("private fun InferenceScheduleSwitches()").contains("InferenceSchedulePolicy.KEY_LOW_PRIORITY, on"))
    }
}
