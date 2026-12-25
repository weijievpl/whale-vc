/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第一波 1b：一键变声启动期的进度只写页内状态行，警告 / 失败与运行期事件照常弹全局提示。 */
class EngineStartNoticeGateTest {

    private val inline = EngineStartNoticeGate.Route.INLINE
    private val toast = EngineStartNoticeGate.Route.TOAST

    @Test
    fun startupProgressStaysInlineUntilPipelineReady() {
        val gate = EngineStartNoticeGate()
        gate.begin(nowMs = 1_000L)
        val progress = listOf(
            "正在加载原生 48kHz 角色引擎…",
            "原生角色就绪：派蒙 · 300ms",
            "轻度降噪已启用",
            "实时机架就绪（参数可无缝更新）",
            "输出走耳机 → 已关闭系统 AGC/降噪/回声消除（保留原始麦克风信号）",
            "原生 48 kHz 角色试听已启动（300 ms hop）",
        )
        progress.forEachIndexed { i, msg -> assertEquals(msg, inline, gate.route(msg, 1_100L + i * 300L)) }
        assertTrue(gate.isStarting(3_000L))
        assertEquals(inline, gate.route(EngineStartNoticeGate.PIPELINE_READY_MARKER, 3_100L))
        assertFalse("管线就绪即结束启动期", gate.isStarting(3_100L))
    }

    @Test
    fun warningsAndFailuresAlwaysToastEvenDuringStartup() {
        val gate = EngineStartNoticeGate()
        gate.begin(nowMs = 0L)
        assertEquals(toast, gate.route("机架引擎创建失败，本次不启用机架", 200L))
        assertEquals(toast, gate.route("轻度降噪创建失败，本次不启用", 300L))
        assertEquals(toast, gate.route("诊断自检还没结束，请等它完成再开启变声", 10L))
        assertEquals(toast, gate.route("上一轮引擎仍在收敛（2 个 NPU 调用未返回），请稍等几秒再开启", 20L))
        assertEquals(toast, gate.route("试听启动失败：IllegalStateException", 400L))
        assertTrue("警告 / 失败不提前结束启动期", gate.isStarting(500L))
    }

    @Test
    fun runtimeEventsAfterStartupToastAgain() {
        val gate = EngineStartNoticeGate()
        gate.begin(nowMs = 0L)
        gate.route(EngineStartNoticeGate.PIPELINE_READY_MARKER, 1_500L)
        assertEquals(toast, gate.route("输入设备已变化，已自动切换到可用麦克风", 5_000L))
        assertEquals(toast, gate.route("检测到外放声音被麦克风录回（自激）。已自动降低播放音量。", 6_000L))
        assertEquals(toast, gate.route("麦克风连续 5 秒读到全零 —— 已自动关闭注入并恢复原始麦克风。", 7_000L))
    }

    @Test
    fun startupWindowExpiresWithoutReadyMarker() {
        val gate = EngineStartNoticeGate(windowMs = 15_000L)
        gate.begin(nowMs = 100L)
        assertTrue(gate.isStarting(100L + 15_000L))
        assertFalse(gate.isStarting(100L + 15_001L))
        assertEquals("超时后不再吞掉信息类提示", toast, gate.route("正在加载原生 48kHz 角色引擎…", 100L + 15_001L))
        assertFalse("时钟回拨也不算启动期", gate.isStarting(50L))
    }

    @Test
    fun idleOrEndedGateToastsEverything() {
        val gate = EngineStartNoticeGate()
        assertFalse(gate.isStarting(0L))
        assertEquals(toast, gate.route("原生角色就绪：派蒙 · 300ms", 0L))
        gate.begin(nowMs = 0L)
        gate.end()
        assertFalse(gate.isStarting(10L))
        assertEquals(toast, gate.route("实时机架就绪（参数可无缝更新）", 10L))
    }

    @Test
    fun heroProgressPrefersEngineStartThenInjectOpening() {
        assertEquals("正在加载原生 48kHz 角色引擎…", BusStatusProjection.startProgress("正在加载原生 48kHz 角色引擎…", injectOpening = true))
        assertEquals(BusStatusProjection.INJECT_OPENING_PROGRESS, BusStatusProjection.startProgress(null, injectOpening = true))
        assertEquals(BusStatusProjection.INJECT_OPENING_PROGRESS, BusStatusProjection.startProgress("  ", injectOpening = true))
        assertNull(BusStatusProjection.startProgress(null, injectOpening = false))
        // 启动 / 打开通道期间不误报「通道没接通」，进度结束后如实显示。
        assertFalse(BusStatusProjection.heroFault(injectFault = true, startProgress = BusStatusProjection.INJECT_OPENING_PROGRESS))
        assertTrue(BusStatusProjection.heroFault(injectFault = true, startProgress = null))
        assertFalse(BusStatusProjection.heroFault(injectFault = false, startProgress = null))
    }

    @Test
    fun viewModelRoutesEngineStatusThroughGateAndKeepsAudioChainUntouched() {
        val vm = File("src/main/java/com/rvc/app/RvcViewModel.kt").readText()
        val start = vm.indexOf("onStatus = { msg ->")
        assertTrue("找不到 onStatus 回调", start >= 0)
        val body = vm.substring(start, vm.indexOf("refreshNativePerf()", start))
        assertTrue(body.contains("startNoticeGate.route(msg, now)"))
        assertTrue("分流看原话，上屏的是人话", body.contains("val plain = PlainWords.status(msg)"))
        assertTrue(body.contains("EngineStartNoticeGate.Route.INLINE -> if (plain != null) _engineStartStatus.value = plain"))
        assertTrue(body.contains("EngineStartNoticeGate.Route.TOAST -> if (plain != null) _notice.value = plain"))
        assertFalse("onStatus 不得再无条件弹全局提示", Regex("\\n\\s*_notice\\.value = msg\\s*\\n").containsMatchIn(body))
        assertFalse("启动成功不再弹「已启动」", vm.contains("原生 48kHz 角色试听已启动："))
        assertFalse("建立注入通道的进度改由页内显示", vm.contains("_notice.value = \"正在建立注入通道…\""))
        // T-101：启动失败统一走 reportStartFailure（全局提示 + Hero 常驻），措辞「变声启动失败：原因」。
        assertTrue("失败仍必须弹", vm.contains("_notice.value = msg") && vm.contains("reportStartFailure(reason)"))
        assertTrue("停机与启动失败都要结束启动期", Regex("startNoticeGate\\.end\\(\\)").findAll(vm).count() >= 2)
        // 字段必须在所有 init 之前声明，构造期任何路径读到它都已初始化。
        assertTrue(vm.indexOf("private val startNoticeGate = EngineStartNoticeGate()") < vm.indexOf("    init {"))

        val preview = File("src/main/java/com/rvc/app/AppAudioPreview.kt").readText()
        assertFalse("分流只在 ViewModel，不进音频主链路", preview.contains("EngineStartNoticeGate"))
        assertTrue("管线就绪标记必须与 AppAudioPreview 的最后一条启动进度一致",
            preview.contains("onStatus(\"${EngineStartNoticeGate.PIPELINE_READY_MARKER}\")"))
    }

    @Test
    fun busHeroShowsStartProgressInlineOnly() {
        val bus = File("src/main/java/com/rvc/app/GlassBusScreen.kt").readText()
        assertTrue(bus.contains("BusStatusProjection.startProgress(engineStartStatus, injectOpening)"))
        assertTrue("进度显示在示波器标签处，不改布局高度", bus.contains("val scopeModeLabel = startProgress ?: startFailureLabel ?: when"))
        assertTrue(bus.contains("HeroStatePill(running = running, fault = heroFault, starting = starting, failedLabel = startFailureLabel)"))
        assertTrue(bus.contains(".heroCtaSurface(running = running, fault = heroFault"))
        assertTrue("链路卡仍如实显示通道状态，只在启动和打开通道的那一两秒里不标红", bus.contains("injectFault = injectFault,") && bus.contains("val fault = injectFault && !starting\n"))
        val widgets = File("src/main/java/com/rvc/app/GlassWidgets.kt").readText()
        val labelIdx = widgets.indexOf("text = modeLabel ?:")
        assertTrue(labelIdx >= 0)
        assertTrue("示波器标签单行省略", widgets.substring(labelIdx, labelIdx + 600).contains("maxLines = 1"))
    }
}
