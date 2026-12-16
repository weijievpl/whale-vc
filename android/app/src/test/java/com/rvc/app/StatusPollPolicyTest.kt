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

/** 性能 P2：1Hz 状态循环主线程减负 + 切后台降频，不刷不可见界面的状态。 */
class StatusPollPolicyTest {

    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun foregroundPollsEverySecondBackgroundEveryFiveSeconds() {
        assertEquals(1_000L, StatusPollPolicy.intervalMs(uiVisible = true))
        assertEquals(5_000L, StatusPollPolicy.intervalMs(uiVisible = false))
        assertEquals(3_600L, StatusPollPolicy.snapshotWritesPerHour(uiVisible = true))
        assertEquals("后台挂一小时只写 720 次状态文件", 720L, StatusPollPolicy.snapshotWritesPerHour(uiVisible = false))
        assertTrue(StatusPollPolicy.publishesUiOnlyState(true))
        assertFalse(StatusPollPolicy.publishesUiOnlyState(false))
    }

    @Test
    fun loopGatesUiOnlyStateAndBuildsTheSnapshotOffTheMainThread() {
        val vm = source("RvcViewModel.kt")
        val loop = vm.substringAfter("fun startInjectStats()").substringBefore("fun stopInjectStats()")
        assertTrue(loop.contains("kotlinx.coroutines.delay(StatusPollPolicy.intervalMs(uiVisible))"))
        assertFalse("不再固定每秒一次", loop.contains("kotlinx.coroutines.delay(1000)"))
        val levels = loop.substringAfter("if (visible) {").substringBefore("}")
        assertTrue("电平 / 延迟只在界面可见时发布", levels.contains("_inputLevel.value") && levels.contains("_lagP50Ms.value"))
        val perf = loop.substringAfter("rawInfo = info").substringBefore("} else if")
        assertTrue("引擎详情只在可见时发布", perf.trimStart().startsWith("if (visible) {"))
        val io = loop.substringAfter("withContext(Dispatchers.IO) {\n                    val threading")
        assertTrue("线程指标与 JSON 在 IO 线程拼装", io.contains("val statusJson = \"\"\"") &&
            io.indexOf("val statusJson") < io.indexOf("StatusSnapshot.writeRunningIf("))
        assertTrue("快照里的吞吐文本在主线程先取一次", loop.contains("val engineRateText = _engineStats.value"))
        val beforeIo = loop.substringBefore("withContext(Dispatchers.IO) {\n                    val threading")
        assertFalse("主线程不再拼 JSON", beforeIo.contains("val statusJson"))
        assertTrue("停机迁移仍每次都检查（不受可见性影响）", loop.contains("if (_halActive.value) {\n                        _halActive.value = false"))
    }

    @Test
    fun activityReportsVisibility() {
        val activity = source("RvcComposeActivity.kt")
        val stop = activity.substringAfter("override fun onStop()").substringBefore("override fun onStart()")
        assertTrue(stop.contains("vm.setUiVisible(false)"))
        val start = activity.substringAfter("override fun onStart()").substringBefore("\n    }\n")
        assertTrue(start.contains("vm.setUiVisible(true)"))
    }
}
