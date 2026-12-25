package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 审查 C01 / C02 / C10 / C11：照片背景导入、预设门限释放时间、机架模块计数与预设徽标与真实状态一致。 */
class SettingsRackTruthTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }
            .replace("\r\n", "\n")

    @Test fun photoImportDoesNotTreatTheBoundsProbeAsFailure() {
        val store = src("theme/CustomThemeStore.kt")
        val import = store.substringAfter("fun import(uri:Uri):ImportResult {").substringBefore("\n    }\n")
        assertFalse("尺寸探测的 null 返回值不能当失败", import.contains("decodeStream(it,null,opts) } ?: return"))
        assertTrue(import.contains("if (opts.outWidth<=0 || opts.outHeight<=0) return ImportResult.Failed("))
        assertTrue(import.contains("ImportResult.Ok(extracted)"))
        val settings = src("GlassSettingsScreen.kt")
        assertTrue("成功与失败都有反馈", settings.contains("\"照片背景已更新\"") && settings.contains("照片背景导入失败："))
    }

    @Test fun presetGateReleaseReachesTheDspAndPersists() {
        val vm = src("RvcViewModel.kt")
        // T-107 R1：热下发与冷启动共用 EchidnaRack 的同一解码口径。
        assertTrue(vm.contains("_gateReleaseMs.value = EchidnaRack.decodeGateReleaseMs(p.gateReleaseMs)"))
        assertTrue(vm.contains(".putFloat(\"rack_gate_rel\", p.gateReleaseMs)"))
        assertTrue(vm.contains("MutableStateFlow(EchidnaRack.readGateReleaseMs(core.prefs))"))
        val params = vm.substringAfter("private fun rackParams(): EchidnaRack.Params {").substringBefore("\n    }\n")
        assertTrue("交给 DSP 的参数里带上释放时间", params.contains("gateReleaseMs = _gateReleaseMs.value,"))
        // 最终 JSON 真带上预设的 300 ms（深夜轻声）。
        val night = EchidnaRackPresets.all.first { it.id == EchidnaRackPresets.Id.NIGHT }
        assertEquals(300f, night.params.gateReleaseMs, 0f)
        assertTrue(EchidnaRack.captureJson(night.params.copy(masterEnabled = true)).contains("\"release_ms\":300.0"))
    }

    /** 效果链上亮几个，就是真有几个模块在工作：名字和开关同一个顺序，机架关着时一个都不亮。 */
    @Test fun theChainLightsExactlyTheModulesThatWork() {
        val rack = src("GlassRackScreen.kt")
        assertTrue(rack.contains("val rackModules = listOf(hpOn, gateOn, eqOn, deessOn, compOn)"))
        assertTrue(rack.contains("RackChain(listOf(\"高通\", \"噪声门\", \"均衡\", \"去齿音\", \"压缩\").mapIndexed { i, name -> name to (rackEnabled && rackModules[i]) })"))
        val sections = Regex("title = \"([^\"]+)\",\\n\\s+sub = ").findAll(rack).map { it.groupValues[1] }.toList()
        assertEquals("专业参数里的五个模块与效果链同序", listOf("高通滤波", "噪声门", "均衡器", "去齿音", "压缩器"), sections)
    }

    @Test fun changingDeesserThresholdShowsCustom() {
        val withDeesser = EchidnaRackPresets.all.first { it.params.deesserOn }
        assertEquals(withDeesser.id, EchidnaRackPresets.activeId(withDeesser.params))
        val tweaked = withDeesser.params.copy(deesserThresholdDb = withDeesser.params.deesserThresholdDb + 3f)
        assertNull("只改去齿音门限也算自定义", EchidnaRackPresets.activeId(tweaked))
    }
}
