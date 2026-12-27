package com.rvc.app

import com.rvc.app.nativeengine.NativeEngineConfig
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 审查 C04 / C06 / C07 / F05：显示与按钮名副其实。 */
class UiTruthfulLabelsTest {
    private fun src(rel: String): String =
        File("src/main/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/$rel").readText() }
            .replace("\r\n", "\n")

    @Test fun latencyPanelShowsTheRealTierStep() {
        assertEquals(NativeEngineConfig.Tier.STANDARD, NativeEngineConfig.Tier.fromPref(null))
        assertEquals(NativeEngineConfig.Tier.POWER_SAVE, NativeEngineConfig.Tier.fromPref("power_save"))
        assertEquals(NativeEngineConfig.Tier.ADVANCED, NativeEngineConfig.Tier.fromPref("ADVANCED"))
        assertEquals(NativeEngineConfig.Tier.LONG_CONTEXT, NativeEngineConfig.Tier.fromPref("long_context"))
        // 每次推进的就是 blockSamples：标准 300 / 省电 500 / 高级 250 ms（此前面板显示 200 / 400 / 150）/ 高音质 400。
        val tiers = listOf(NativeEngineConfig.Tier.STANDARD, NativeEngineConfig.Tier.POWER_SAVE, NativeEngineConfig.Tier.ADVANCED, NativeEngineConfig.Tier.LONG_CONTEXT)
        assertEquals("新加的档位也要在这里核对", NativeEngineConfig.Tier.entries.toSet(), tiers.toSet())
        assertEquals(listOf(300, 500, 250, 400), tiers.map { it.blockMs })
        assertEquals(listOf(350, 550, 350, 550), tiers.map { it.windowMs })
        val settings = src("java/com/rvc/app/GlassSettingsScreen.kt")
        assertFalse("不再把步进算成块长减 0.10 s", settings.contains("blkSec - 0.10") || settings.contains("blockMs - 100f"))
        assertTrue(settings.contains("LatencyTimeline(blockMs = tierSpec.blockMs, lastBlockMs = { lastBlockMs })"))
        val timeline = settings.substringAfter("private fun LatencyTimeline(").substringBefore("\n}\n")
        assertTrue("没有实测时写「—」，不画一个假数字", timeline.contains("valueLabel = if (measuredMs > 0f) \"\${measuredMs.toInt()} ms\" else \"—\","))
        // 引擎启动时用的是同一个档位映射，不另写一份。
        val preview = src("java/com/rvc/app/AppAudioPreview.kt")
        assertTrue(preview.contains("val tier = NativeEngineConfig.Tier.fromPref(core.prefs.getString(\"tier\", \"standard\"))"))
    }

    @Test fun communityImportWithoutWeightsExplainsInsteadOfDoingNothing() {
        val screen = src("java/com/rvc/app/GlassRealModelScreen.kt")
        assertTrue("不能下的理由（见 CommunityFitTest）要写到弹窗里", screen.contains("if (refusal != null) filesError = refusal else confirmCommunity = true"))
    }

    @Test fun debugPageNoLongerOffersRetiredPythonActions() {
        val debug = src("java/com/rvc/app/DebugScreen.kt")
        listOf(
            "runOfflineBlocks(", "runStageProbe(", "runGammaAbProbe(", "runGenContractProbe(",
            "runBenchmarkSingle(", "runBenchmarkThree(", "runBenchmarkDevelopment(",
            "runAllModels(", "runRoute2(", "runRoute2Istft(", "runLiveIo(", "vm.runSim(", "vm.runLive(", "runFullChain(",
            "runF0Ab(", "runF0AbOnRawCapture(", "runF0RawTensorDump(", "runContentVecRawTensorDump(",
        ).forEach { assertFalse("调试页仍调用已退役接口 $it", debug.contains(it)) }
        assertTrue("保留仍然真实可用的项", debug.contains("vm.runBenchmarkMinimal()") && debug.contains("vm.runQnnProbe()") && debug.contains("vm.runLatencyTest()"))
        assertTrue(debug.contains("item(key = \"retired-debug-note\")"))
    }

    @Test fun manifestDropsThePermissionNoSupportedVersionCanUse() {
        val manifest = src("AndroidManifest.xml")
        assertFalse("minSdk 29 下 maxSdkVersion=28 的声明不适用于任何版本", manifest.contains("WRITE_EXTERNAL_STORAGE"))
    }
}
