/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.audio.AcousticTuning
import com.rvc.app.nativeengine.NativeEngineConfig
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 声学 B1：机架拆成前级（高通 + 门）与后级（EQ / 压缩 / 混响，作用在变声后）。 */
class PostRackSplitTest {

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private val full = EchidnaRack.Params(
        masterEnabled = true, gateOn = true, eqOn = true, eqGains = listOf(2f, 0f, -1f, 1.5f, 1.5f),
        compOn = true, highpassOn = true, reverbOn = true,
    )

    private fun enabled(json: String, module: String): Boolean =
        Regex("\"$module\":\\{\"enabled\":(true|false)").find(json)?.groupValues?.get(1) == "true"

    @Test
    fun preStageKeepsOnlyHighpassAndGate() {
        val pre = full.toPreJson()
        assertTrue(enabled(pre, "gate") && enabled(pre, "highpass"))
        assertFalse(enabled(pre, "eq") || enabled(pre, "compressor") || enabled(pre, "reverb"))
        assertTrue("总开关照旧", pre.contains("\"master_enabled\":true"))
    }

    @Test
    fun postStageCarriesEqCompressorAndReverbWithTheSameValues() {
        val post = full.toPostJson()
        assertTrue(enabled(post, "eq") && enabled(post, "compressor") && enabled(post, "reverb"))
        assertFalse("门不在后级重复", enabled(post, "gate"))
        // 【听感 P0】前级高通最多 60Hz（不切男低音基频），高出的部分（这里 80Hz）挪到后级。
        assertTrue(enabled(post, "highpass") && post.contains("\"frequency_hz\":80.0") && full.toPreJson().contains("\"frequency_hz\":60.0"))
        assertTrue("同一组 EQ 数值原样沿用（旧预设无需迁移）", post.contains("\"gain_db\":1.5") && post.contains("\"gain_db\":-1.0"))
        val legacy = full.toJson()
        assertTrue("旧的全量配置仍含全部模块（开关关闭时的对照）",
            listOf("gate", "highpass", "eq", "compressor", "reverb").all { enabled(legacy, it) })
    }

    @Test
    fun postEngineCanTakeTheLargestTierInOneCall() {
        val largest = NativeEngineConfig.Tier.entries.maxOf { it.blockSamples }
        assertTrue("后级一次处理整块：$largest ≤ ${EchidnaRack.POST_MAX_FRAMES}", largest <= EchidnaRack.POST_MAX_FRAMES)
        assertTrue("原生上限 65536", EchidnaRack.POST_MAX_FRAMES <= 65_536)
    }

    @Test
    fun captureJsonFollowsTheSessionSplitAndPostIsAppliedOnTheSynthesisThread() {
        val before = EchidnaRack.splitStages
        try {
            EchidnaRack.splitStages = true
            assertEquals(full.toPreJson(), EchidnaRack.captureJson(full))
            EchidnaRack.splitStages = false
            assertEquals("对照：全部在前级", full.toJson(), EchidnaRack.captureJson(full))
            assertFalse("拆分关闭时后级不处理", EchidnaRack.processPost(FloatArray(4), 4))
        } finally {
            EchidnaRack.splitStages = before
        }
        val rack = src("EchidnaRack.kt")
        val apply = rack.substringAfter("private fun applyPendingPost(handle: Long) {").substringBefore("\n    }")
        assertTrue(apply.indexOf("postPending.getAndSet(null)") in 0 until apply.indexOf("nativeConfigure(handle, json)"))
        // T-130：整块输出有两个入口（单独过后级 / 与音量包络合成一次），挂起的配置都要先用上。
        for ((entry, native) in listOf(
            "fun processPost(buffer: FloatArray, frames: Int): Boolean {" to "nativeProcess(h, buffer, buffer, frames, null)",
            "fun finishPost(buffer: FloatArray, frames: Int, inputEnvelope: FloatArray, rate: Float): Boolean {" to
                "nativeFinish(h, buffer, frames, inputEnvelope, rate, RmsEnvelopeMix.FRAME)",
        )) {
            val process = rack.substringAfter(entry).substringBefore("\n    }")
            assertTrue("$entry 挂起的配置在处理前、同一线程上应用", process.indexOf("applyPendingPost(h)") in 0 until process.indexOf(native))
            assertTrue("拆分关闭时后级不处理", process.contains("if (!splitStages || frames <= 0 || frames > POST_MAX_FRAMES) return false"))
        }
        assertTrue("会话结束一并释放后级", rack.substringAfter("fun release() {").substringBefore("\n    }\n").contains("postEngine.clear()"))
    }

    @Test
    fun engineSessionAndVmWireBothStages() {
        val engine = src("nativeengine/NativeRvcEngine.kt")
        val emit = engine.substringAfter("private fun emit(").substringBefore("private fun rememberOutputTail(")
        val post = emit.indexOf("com.rvc.app.EchidnaRack.processPost(output, output.size)")
        assertTrue("包络混合之后、交给输出环之前", post > emit.indexOf("RmsEnvelopeMix.applyWith(output, inputEnvelope, rmsMix, synthOutEnv, synthGains)") && post < emit.indexOf("onOutput(output)"))
        val silence = engine.substringAfter("val output = NativeSola.fadeOutToSilence(").substringBefore("onOutput(output)")
        assertTrue("静音块也过后级，混响尾巴自然收尾", silence.contains("com.rvc.app.EchidnaRack.processPost(output, output.size)"))
        val preview = src("AppAudioPreview.kt")
        val split = preview.indexOf("EchidnaRack.splitStages = core.prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_POST_RACK, true)")
        assertTrue("先定拆分再取前级配置", split in 0 until preview.indexOf("val rackJson = core.rackJsonSafe()"))
        assertTrue(preview.contains("EchidnaRack.ensurePostEngine(OUTPUT_RATE, core.rackPostJsonSafe())"))
        val vm = src("RvcViewModel.kt")
        assertTrue(vm.substringAfter("private fun publishRackConfiguration() {").substringBefore("\n    }")
            .contains("EchidnaRack.requestPostConfiguration(rackParams().toPostJson())"))
        assertTrue(src("RvcCore.kt").contains("EchidnaRack.captureJson(EchidnaRack.fromPreferences(prefs))"))
        assertTrue(src("GlassSettingsScreen.kt").contains("AcousticTuning.KEY_POST_RACK, on"))
        assertTrue(AcousticTuning.engineSummary(AcousticTuning.EngineSwitches(), 0, 0, 0, 0).contains("| B1 后级机架=开"))
    }
}
