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

/** 遥测里的机架状态必须区分“引擎常驻就绪”与 rack_enabled 总开关，不能再打印 Rack=true 误导排查。 */
class RackTelemetryLabelTest {

    @Test
    fun masterOffReportsBypassInsteadOfRackTrue() {
        val label = RackTelemetryLabel.format(engineReady = true, masterEnabled = false, modules = listOf("高通"))
        assertTrue(label, label.contains("Rack引擎=就绪"))
        assertTrue(label, label.contains("Rack总开关=关(旁路)"))
        assertTrue("总开关关闭时，模块开关不代表在处理音频：$label", label.contains("Rack生效模块=无(旁路直通)"))
        assertFalse(label.contains("Rack=true"))
    }

    @Test
    fun masterOnListsActiveModulesInChainOrder() {
        val modules = RackTelemetryLabel.modules(
            highpassOn = true,
            gateOn = false,
            eqOn = true,
            compOn = true,
            reverbOn = false,
        )
        assertEquals(listOf("高通", "均衡", "压缩"), modules)
        val label = RackTelemetryLabel.format(engineReady = true, masterEnabled = true, modules = modules)
        assertTrue(label, label.contains("Rack总开关=开"))
        assertTrue(label, label.contains("Rack生效模块=高通+均衡+压缩"))
    }

    @Test
    fun unsyncedMasterIsReportedExplicitlyInsteadOfGuessed() {
        val label = RackTelemetryLabel.format(engineReady = true, masterEnabled = null, modules = emptyList())
        assertTrue(label, label.contains("Rack总开关=${RackTelemetryLabel.UNSYNCED}"))
        assertTrue(label, label.contains("Rack生效模块=${RackTelemetryLabel.UNSYNCED}"))
    }

    @Test
    fun engineNotLoadedNeverClaimsEffectiveModules() {
        val label = RackTelemetryLabel.format(engineReady = false, masterEnabled = true, modules = listOf("均衡"))
        assertTrue(label, label.contains("Rack引擎=未加载"))
        assertTrue(label, label.contains("Rack生效模块=无(引擎未加载)"))
        val empty = RackTelemetryLabel.format(engineReady = true, masterEnabled = true, modules = emptyList())
        assertTrue(empty, empty.contains("Rack生效模块=无"))
    }

    @Test
    fun runtimeRackFlagsFlowIntoMarkdownReport() {
        val telemetry = AudioTimelineTelemetry(capacity = 8)
        // 会话开始前的同步是空操作，不会凭空造出会话元数据。
        telemetry.updateSessionRuntimeFlags(rackMasterEnabled = true, rackModules = listOf("均衡"))
        assertTrue(telemetry.formatMarkdownReport().contains("未启动过原生音频会话"))

        telemetry.beginSession(AudioTimelineTelemetry.SessionMeta(tierName = "STANDARD", blockMs = 300, rackReady = true))
        val unsynced = telemetry.formatMarkdownReport()
        assertTrue(unsynced, unsynced.contains("Rack总开关=${RackTelemetryLabel.UNSYNCED}"))

        telemetry.updateSessionRuntimeFlags(rackMasterEnabled = false, rackModules = listOf("高通"))
        val bypass = telemetry.formatMarkdownReport()
        assertTrue(bypass, bypass.contains("Rack引擎=就绪 Rack总开关=关(旁路) Rack生效模块=无(旁路直通)"))
        assertFalse(bypass, bypass.contains("Rack=true"))

        // 只更新别的运行时标志时，已同步的机架状态保持不变。
        telemetry.updateSessionRuntimeFlags(earbackEnabled = false)
        assertTrue(telemetry.formatMarkdownReport().contains("Rack总开关=关(旁路)"))

        telemetry.updateSessionRuntimeFlags(rackMasterEnabled = true, rackModules = listOf("高通", "压缩"))
        assertTrue(telemetry.formatMarkdownReport().contains("Rack生效模块=高通+压缩"))
    }

    @Test
    fun viewModelSyncsRackMasterOffTheRealtimeThreads() {
        val vm = File("src/main/java/com/rvc/app/RvcViewModel.kt").readText()
        val syncCalls = Regex("rackMasterEnabled = _rackEnabled\\.value").findAll(vm).count()
        assertEquals("1 Hz 统计循环与导出报告前各同步一次总开关", 2, syncCalls)
        assertTrue(vm.contains("rackModules = rackTelemetryModules()"))
        val preview = File("src/main/java/com/rvc/app/AppAudioPreview.kt").readText()
        assertFalse("机架总开关的同步不得进入音频主链路", preview.contains("rackMasterEnabled"))
    }
}
