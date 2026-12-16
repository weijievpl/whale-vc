/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.AcousticTuning
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 声学 A3：按相位锁定是否生效自动选拼接、SOLA 搜索覆盖 60Hz、相关度自适应淡化消除约 3dB 凹陷。 */
class SplicePolicyTest {

    private val block = 1920
    private val xf = NativeRvcEngine.XF
    private val mode = NativeEngineConfig.SpliceMode::class.java

    private fun noise(count: Int, seed: Long): FloatArray {
        var x = seed
        return FloatArray(count) {
            x = (1103515245L * x + 12345L) and 0x7fffffffL
            ((x.toDouble() / 2147483648.0) * 2.0 - 1.0).toFloat()
        }
    }

    private fun rms(v: FloatArray, from: Int, to: Int): Double = sqrt((from until to).sumOf { v[it].toDouble() * v[it] } / (to - from))

    @Test
    fun autoUsesFixedFadeOnlyWhenPhaseLockIsReallyActive() {
        val auto = NativeEngineConfig.SpliceMode.AUTO
        assertEquals(NativeEngineConfig.SpliceMode.FIXED_FADE, SplicePolicy.effective(auto, phaseLocked = true))
        assertEquals("相位锁定回退的模型改用 SOLA2", NativeEngineConfig.SpliceMode.SOLA, SplicePolicy.effective(auto, phaseLocked = false))
        assertEquals("手动选择照旧", NativeEngineConfig.SpliceMode.FIXED_FADE,
            SplicePolicy.effective(NativeEngineConfig.SpliceMode.FIXED_FADE, phaseLocked = false))
        assertEquals(NativeEngineConfig.SpliceMode.SOLA, SplicePolicy.effective(NativeEngineConfig.SpliceMode.SOLA, phaseLocked = true))
        assertEquals("默认是 AUTO", auto, mode.enumConstants.first())
        val state = SpliceState()
        assertEquals("未开始（自动 · 无相位锁定）", state.label())
        state.effective = NativeEngineConfig.SpliceMode.FIXED_FADE
        state.phaseLocked = true
        assertEquals("固定淡化（自动 · 相位锁定）", state.label())
    }

    @Test
    fun widerSearchAlignsASixtyHertzVoiceTheOldRangeCouldNot() {
        val base = FloatArray(20_000) { sin(2 * PI * 60 * it / 48_000).toFloat() }
        val first = base.copyOfRange(2_000, 2_000 + block + xf)
        val second = base.copyOfRange(2_000 + block - 350, 2_000 + block - 350 + block + xf)
        val sola = NativeSola()
        val head = sola.splice(null, first, block)
        val out = sola.splice(head.nextTail, second, block)
        assertTrue("60Hz 偏移 350 样本被找到：${out.shift}", out.shift in 348..352)
        val old = NativeSola(fadeSamples = 1920, searchSamples = 480)
        val oldHead = old.splice(null, first, block)
        assertTrue("旧的 ±5ms 搜不到", old.splice(oldHead.nextTail, second, block).shift <= 240)
        assertTrue("新参数：F+S 正好用满重叠区", sola.fadeSamples + sola.searchSamples <= xf && sola.searchSamples / 2 * 2 >= 48_000 / 60)
    }

    @Test
    fun adaptiveFadeRemovesTheThreeDbDipOnUncorrelatedContent() {
        val fadeIn = FloatArray(xf) { i -> (0.5 - 0.5 * kotlin.math.cos(PI * (i + 0.5) / xf)).toFloat() }
        val prevTail = noise(xf, 11)
        val y = noise(block + xf, 29)
        val sola = NativeSola()
        val adaptive = sola.fixedFade(prevTail, y, block, fadeIn, adaptive = true).pcm
        val legacy = sola.fixedFade(prevTail, y, block, fadeIn, adaptive = false).pcm
        val ref = rms(y, 1_000, 1_400)
        val adaptiveDb = 20 * log10(rms(adaptive, 1_000, 1_400) / ref)
        val legacyDb = 20 * log10(rms(legacy, 1_000, 1_400) / ref)
        assertTrue("自适应：中段凹陷 ≤ 0.5dB（$adaptiveDb）", abs(adaptiveDb) <= 0.5)
        assertTrue("旧等增益：约 −3dB（$legacyDb）", legacyDb < -2.5)
    }

    @Test
    fun correlatedContentStaysEqualGainSoIdenticalSignalsPassUnchanged() {
        val fadeIn = FloatArray(xf) { i -> (0.5 - 0.5 * kotlin.math.cos(PI * (i + 0.5) / xf)).toFloat() }
        val y = noise(block + xf, 5)
        val out = NativeSola().fixedFade(y.copyOfRange(0, xf), y, block, fadeIn).pcm
        for (i in 0 until block) assertEquals("i=$i", y[i], out[i], 1e-5f)
        assertEquals(1f, NativeSola.adaptiveAlpha(1.2), 0f)
        assertEquals(0f, NativeSola.adaptiveAlpha(-0.3), 0f)
    }

    @Test
    fun switchingIntoSolaPrimesTheReferenceBlock() {
        val sola = NativeSola()
        assertFalse(sola.hasPrior())
        val y = noise(block + xf, 3)
        sola.prime(y)
        assertTrue(sola.hasPrior())
        val next = noise(block + xf, 4)
        assertEquals(block, sola.splice(y.copyOfRange(block, block + xf), next, block).pcm.size)
        sola.reset()
        assertFalse(sola.hasPrior())
    }

    @Test
    fun engineVmAndSettingsWireAutoSplice() {
        val engine = File("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        assertTrue(engine.contains("private val ortPhaseLocked = PhaseLock.INPUT in ort.inputNames"))
        val emit = engine.substringAfter("private fun emit(").substringBefore("private fun rememberOutputTail(")
        assertTrue(emit.contains("val mode = SplicePolicy.effective(config.splice, phaseLocked)"))
        assertTrue("刚切到 SOLA 先固定淡化再预热", emit.contains("sola.fixedFade(tail, yFit, blockSamples, fadeIn, adaptive).also { sola.prime(yFit) }"))
        assertTrue(engine.contains("prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_ADAPTIVE_CROSSFADE, true)"))
        val config = File("src/main/java/com/rvc/app/nativeengine/NativeEngineConfig.kt").readText()
        assertTrue(config.contains("val splice: SpliceMode = SpliceMode.AUTO,"))
        assertFalse("KDoc 不再自相矛盾", config.contains("SOLA（默认）或 FIXED_FADE"))
        val vm = File("src/main/java/com/rvc/app/RvcViewModel.kt").readText()
        assertTrue("旧默认一次性迁移到自动", vm.contains("prefs.getBoolean(\"splice_auto_migrated\", false)"))
        assertTrue(vm.contains("if (value !in setOf(\"AUTO\", \"FIXED_FADE\", \"SOLA\")) return"))
        val preview = File("src/main/java/com/rvc/app/AppAudioPreview.kt").readText().replace("\r\n", "\n")
        assertTrue(preview.contains("else -> NativeEngineConfig.SpliceMode.AUTO"))
        val settings = File("src/main/java/com/rvc/app/GlassSettingsScreen.kt").readText()
        assertTrue(settings.contains("M3EngineChoice(\"AUTO\", \"自动\", \"默认 · 按模型\", spliceMode, vm::setSpliceMode"))
        assertTrue(settings.contains("AcousticTuning.KEY_ADAPTIVE_CROSSFADE, on"))
        val line = AcousticTuning.engineSummary(AcousticTuning.EngineSwitches(), 0, 0, 0, 0, spliceLabel = "固定淡化（自动 · 相位锁定）")
        assertTrue(line, line.contains("| A3 拼接=固定淡化（自动 · 相位锁定） · 淡化=相关度自适应"))
    }
}
