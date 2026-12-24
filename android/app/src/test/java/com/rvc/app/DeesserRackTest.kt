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

/** 声学 B2：原生机架头文件内的分频动态高架去齿音（后级），JSON / 偏好 / 界面联动。 */
class DeesserRackTest {

    private fun src(rel: String) = File("src/main/$rel").readText().replace("\r\n", "\n")

    @Test
    fun jsonCarriesTheDeesserAndOnlyThePostStageUsesIt() {
        val p = EchidnaRack.Params(deesserOn = true, deesserThresholdDb = -26f)
        val expected = "\"deesser\":{\"enabled\":true,\"threshold_db\":-26.0,\"frequency_hz\":6500.0,\"max_cut_db\":10.0}"
        assertTrue(p.toJson().contains(expected))
        assertTrue("后级带去齿音", p.toPostJson().contains(expected))
        assertTrue("前级不去齿音（变声前处理齿音没意义）", p.toPreJson().contains("\"deesser\":{\"enabled\":false"))
        assertTrue("默认关闭", EchidnaRack.Params().toJson().contains("\"deesser\":{\"enabled\":false,\"threshold_db\":-30.0"))
    }

    @Test
    fun nativeHeaderParsesClampsAndRunsTheSplitBandBeforeTheCompressor() {
        val hpp = src("cpp/whale_dsp_rack.hpp")
        val config = hpp.substringAfter("struct RackConfig {").substringBefore("\n};")
        assertTrue(config.contains("bool deesserEnabled = false;") && config.contains("float deesserMaxCutDb = 10.0f;"))
        val parse = hpp.substringAfter("inline bool parseConfig(").substringBefore("} // namespace detail")
        assertTrue(parse.contains("findObject(json, end, \"deesser\", &object)"))
        assertTrue("解析后钳制范围", parse.contains("config->deesserFrequencyHz = clampFinite(config->deesserFrequencyHz, 2000.0f, 12000.0f, 5500.0f);"))
        val process = hpp.substringAfter("int process(const float* input, float* output, std::size_t frames) {").substringBefore("uint32_t channels() const")
        // T-130：逐级整块处理，先后次序就是这几行调用的次序。
        val order = listOf(
            "if (config_.highpassEnabled || config_.eqEnabled || config_.gateEnabled) runFront(lane, state);",
            "if (config_.deesserEnabled) runDeesser(lane, state);",
            "if (config_.compressorEnabled) runCompressor(lane, state);",
            "if (config_.reverbEnabled) runReverb(lane, state);",
            "detail::limitBlock(output, samples);",
        ).map { process.indexOf(it) }
        assertTrue("EQ 之后、压缩之前；限幅在最后：$order", order.first() >= 0 && order == order.sorted() && order.distinct().size == order.size)
        assertTrue("runFront 里 0 号是高通、后面依次是均衡各段，噪声门在它们之后",
            hpp.contains("filters_[0] = detail::makeHighpass(config_.highpassHz, sampleRate_);") &&
                hpp.contains("filters_[1 + i] = detail::makePeaking(") &&
                hpp.substringAfter("inline void runCascade(").substringBefore("\n}\n").let {
                    it.indexOf("sample = runBiquad(") in 0 until it.indexOf("lane[i] = step(sample);")
                })
        val stage = hpp.substringAfter("void runDeesser(const detail::Lane& lane, ChannelState& state) const {").substringBefore("\n    }\n")
        assertTrue("只压高频带，未触发时逐样本重建原信号", stage.contains("lane[i] = (sample - applyBand) + applyBand * gain;"))
        assertTrue("4:1，最多压 maxCut", stage.contains("const float maxCutDb = config_.deesserMaxCutDb;") && stage.contains("std::min(maxCutDb, overDb * 0.75f)"))
        assertTrue(hpp.contains("deesserBand_ = detail::makeHighpass(config_.deesserFrequencyHz, sampleRate_);"))
        assertFalse("整个机架都不在处理时分配", hpp.contains("new ") || hpp.contains("std::vector") || hpp.contains("std::unique_ptr"))
        assertFalse("不改 CMake：没有新增源文件", src("cpp/CMakeLists.txt").contains("deess"))
    }

    @Test
    fun rackScreenVmAndPresetsExposeTheDeesser() {
        val screen = src("java/com/rvc/app/GlassRackScreen.kt")
        val section = screen.substringAfter("kind = \"deess\",").substringBefore("RackDivider()")
        assertTrue(section.contains("title = \"去齿音\"") && section.contains("onToggle = { vm.setDeesserOn(it) }"))
        assertTrue(section.contains("onWrite = { vm.setDeesserThresholdDb(it) }"))
        assertTrue("链路条显示去齿音，名字与开关按同一顺序对应",
            screen.contains("RackChain(listOf(\"高通\", \"噪声门\", \"均衡\", \"去齿音\", \"压缩\").mapIndexed { i, name -> name to (rackEnabled && rackModules[i]) })") &&
                screen.contains("val rackModules = listOf(hpOn, gateOn, eqOn, deessOn, compOn)"))
        val apply = src("java/com/rvc/app/RvcViewModel.kt").substringAfter("private fun writeRack(").substringBefore("\n    }\n")
        assertTrue("点预设同步去齿音", apply.contains("_deesserOn.value = p.deesserOn") && apply.contains(".putBoolean(\"rack_deess_on\", p.deesserOn)"))
        val vm = src("java/com/rvc/app/RvcViewModel.kt")
        assertTrue(vm.contains("deesserOn = _deesserOn.value,") && vm.contains("core.prefs.edit().putBoolean(\"rack_deess_on\", v).apply(); publishRackConfiguration()"))
        val presets = src("java/com/rvc/app/EchidnaRackPresets.kt")
        assertTrue("手动开关去齿音后预设高亮熄灭", Regex("live\\.deesserOn\\s*==\\s*p\\.deesserOn").containsMatchIn(presets))
        assertEquals("女声齿音 6–8kHz：6.5kHz 起压", 6500f, EchidnaRack.DEESSER_HZ, 0f)
    }
}
