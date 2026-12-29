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
        // 最终 JSON 真带上预设的 300 ms（深夜轻声）。
        val night = EchidnaRackPresets.all.first { it.id == EchidnaRackPresets.Id.NIGHT }
        assertEquals(300f, night.params.gateReleaseMs, 0f)
        assertTrue(EchidnaRack.captureJson(night.params.copy(masterEnabled = true)).contains("\"release_ms\":300.0"))
    }

    /** 效果链上亮几个，就是真有几个模块在工作：机架关着时一个都不亮，开着但什么都没加的混响也不算。 */
    @Test fun theChainLightsExactlyTheModulesThatWork() {
        val none = EchidnaRack.Params(highpassOn = false)
        fun lit(p: EchidnaRack.Params) = RackWords.chain(p).filter { it.second }.map { it.first }
        assertEquals("声音走过的次序", listOf("收麦", "高通", "均衡", "去齿音", "压缩", "混响"), RackWords.chain(none).map { it.first })
        assertEquals(emptyList<String>(), lit(none))
        val each = mapOf(
            "收麦" to listOf(none.copy(gateOn = true), none.copy(captureHighpassHz = 40f), none.copy(highpassOn = true, highpassHz = 60f)),
            "高通" to listOf(none.copy(captureHighpassHz = 0f, highpassOn = true, highpassHz = 100f)),
            "均衡" to listOf(none.copy(eqOn = true)), "去齿音" to listOf(none.copy(deesserOn = true)),
            "压缩" to listOf(none.copy(compOn = true)), "混响" to listOf(none.copy(reverbOn = true, reverbWetPercent = 5f)),
        )
        for ((name, racks) in each) for (p in racks) {
            assertEquals(listOf(name), lit(p))
            assertEquals("机架关着", emptyList<String>(), lit(p.copy(masterEnabled = false)))
        }
        assertEquals("混响拉到 0 就是没有", emptyList<String>(), lit(none.copy(reverbOn = true, reverbWetPercent = 0f)))
        val sections = Regex("title = \"([^\"]+)\",\\n\\s+sub = ").findAll(src("GlassRackScreen.kt")).map { it.groupValues[1] }.toList()
        assertEquals("专业参数按同一个次序排", listOf("噪声门", "收麦低切", "高通滤波", "均衡器", "去齿音", "压缩器", "混响"), sections)
    }

    @Test fun changingDeesserThresholdShowsCustom() {
        val withDeesser = EchidnaRackPresets.all.first { it.params.deesserOn }
        assertEquals(withDeesser.id, EchidnaRackPresets.activeId(withDeesser.params))
        val tweaked = withDeesser.params.copy(deesserThresholdDb = withDeesser.params.deesserThresholdDb + 3f)
        assertNull("只改去齿音门限也算自定义", EchidnaRackPresets.activeId(tweaked))
    }
}
