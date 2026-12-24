/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.AcousticTuning
import com.rvc.app.nativeengine.HotPathSignals.allocatedBytes
import com.rvc.app.nativeengine.HotPathSignals.assertSameBits
import com.rvc.app.nativeengine.UvbSignals.toFloats
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** T-134 ①：三路混合在引擎里的接线——取的是正在播的那一段、开关平滑、关着时什么都不做、默认关、报告如实。 */
class UvbEngineTest {
    private val tiers = NativeEngineConfig.Tier.entries

    @Before fun switchOn() {
        HostNativeBuild.load()
        UvbBlend.enabled = true
    }

    @After fun switchOff() {
        UvbBlend.enabled = false
    }

    private fun stage(tier: NativeEngineConfig.Tier) =
        UvbBlend(tier.blockSamples, tier.emittedStart * NativeRvcEngine.UPP) { HostNativeBuild.load() }

    /** 像引擎那样走一块：特征线程从 1.02 秒的窗口里取真声，合成线程先拼接、再混。 */
    private inner class Pipeline(private val tier: NativeEngineConfig.Tier, private val voice: FloatArray) {
        val uvb = stage(tier)
        val block = tier.blockSamples
        private val sola = NativeSola(reuseBuffers = true)
        private val fade = NativeSola.equalGainIn(NativeRvcEngine.XF)
        private var tail: FloatArray? = null

        fun window(b: Int) = FloatArray(NativeRvcEngine.WIN48) { voice.getOrElse(b * block - tier.emittedStart * NativeRvcEngine.UPP + it) { 0f } }

        fun play(generated: FloatArray, real: FloatArray?, search: Boolean = false): FloatArray {
            val last = tail
            val spliced = when {
                search -> sola.splice(last, generated, block)
                last == null -> sola.passthrough(generated, block)
                else -> sola.fixedFade(last, generated, block, fade)
            }
            tail = spliced.nextTail
            uvb.blend(spliced.pcm, generated, block + spliced.shift, real)
            return spliced.pcm.copyOf()
        }
    }

    /** 生成器每块多给 50 ms，和下一块开头是同一段声音；[late] = 这一块整体偏了几个样本。 */
    private fun generated(model: FloatArray, block: Int, b: Int, late: Int = 0) =
        FloatArray(block + NativeRvcEngine.XF) { model.getOrElse(b * block + it - late) { 0f } }

    private fun assertClose(what: String, expected: FloatArray, actual: FloatArray, tolerance: Float) {
        assertEquals(what, expected.size, actual.size)
        val worst = expected.indices.maxOf { abs(expected[it] - actual[it]) }
        assertTrue("$what：最大差 $worst", worst <= tolerance)
    }

    @Test fun everyTierBlendsTheStretchOfTimeItIsPlaying() {
        val s = UvbSignals.sentence(11L, 130.0, 2.0)
        for (tier in tiers) {
            val expected = UvbSignals.blend(s.voice, s.model, tier.blockSamples).out
            val p = Pipeline(tier, s.voice)
            val out = FloatArray(expected.size)
            for (b in 0 until expected.size / p.block) p.play(generated(s.model, p.block, b), p.uvb.capture(p.window(b))).copyInto(out, b * p.block)
            assertClose("$tier", expected, out, 1e-5f)
            assertTrue("真的换过", (0 until out.size).count { out[it] != s.model[it] } > out.size / 5)
        }
    }

    /** SOLA 会把一块前后挪几毫秒：看块后那 1 ms 时也要跟着挪，否则每个接缝都会多出一声轻响。 */
    @Test fun aShiftedSpliceStillLooksAheadAtTheRightPlace() {
        val s = UvbSignals.sentence(12L, 210.0, 0.67)
        val expected = UvbSignals.blend(s.voice, s.model).out
        val p = Pipeline(NativeEngineConfig.Tier.STANDARD, s.voice)
        val out = FloatArray(expected.size)
        val late = listOf(0, 120, 313, 37, 250, 390)
        for (b in 0 until expected.size / p.block) {
            p.play(generated(s.model, p.block, b, late[b]), p.uvb.capture(p.window(b)), search = true).copyInto(out, b * p.block)
        }
        assertClose("每块偏移 $late", expected, out, 1e-4f)
    }

    @Test fun blocksInFlightEachKeepTheirOwnVoice() {
        val s = UvbSignals.sentence(11L, 130.0, 2.0)
        val expected = UvbSignals.blend(s.voice, s.model).out
        val p = Pipeline(NativeEngineConfig.Tier.STANDARD, s.voice)
        // 特征线程可以领先合成线程：在途块数到上限时，三块的真声都还没用上。
        val waiting = ArrayDeque<FloatArray?>()
        val out = FloatArray(expected.size)
        val blocks = expected.size / p.block
        for (b in 0 until blocks) {
            waiting.addLast(p.uvb.capture(p.window(b)))
            if (b >= NativeRvcEngine.MAX_IN_FLIGHT - 1) {
                val at = b - NativeRvcEngine.MAX_IN_FLIGHT + 1
                p.play(generated(s.model, p.block, at), waiting.removeFirst()).copyInto(out, at * p.block)
            }
        }
        for (at in blocks - waiting.size until blocks) p.play(generated(s.model, p.block, at), waiting.removeFirst()).copyInto(out, at * p.block)
        assertClose("在途 ${NativeRvcEngine.MAX_IN_FLIGHT} 块", expected, out, 1e-5f)
        assertNotSame(p.uvb.capture(p.window(0)), p.uvb.capture(p.window(1)))
    }

    /** 第一块安静，之后一直是「嘶——」：门在每个块界都开着，开关、静音的影响看得最清楚。 */
    private class Hiss {
        val tier = NativeEngineConfig.Tier.STANDARD
        val block = tier.blockSamples
        val voice = UvbSignals.noise(9 * block, 5L).let { x -> FloatArray(x.size) { if (it < block) 0f else (x[it] * 0.1).toFloat() } }
        val model = UvbSignals.noise(9 * block, 6L).let { x -> FloatArray(x.size) { (x[it] * 0.1).toFloat() } }
        fun own(b: Int) = model.copyOfRange(b * block, (b + 1) * block)
    }

    @Test fun switchingOffMidSentenceClosesTheGateSmoothlyAndThenCostsNothing() {
        val h = Hiss()
        val p = Pipeline(h.tier, h.voice)
        fun step(b: Int): Pair<FloatArray?, FloatArray> = p.uvb.capture(p.window(b)).let { it to p.play(generated(h.model, h.block, b), it) }
        repeat(3) { step(it) }
        UvbBlend.enabled = false
        val (closingVoice, closing) = step(3)
        assertNotNull("关掉后的第一块还要有真声，门才能平滑地收回来", closingVoice)
        assertTrue("块首还是真声", abs(closing[0] - h.model[3 * h.block]) > 1e-4f)
        assertClose("2.5 ms 后全是模型的", h.own(3).copyOfRange(120, h.block), closing.copyOfRange(120, h.block), 1e-6f)
        val (offVoice, off) = step(4)
        assertNull("之后不再取真声", offVoice)
        assertClose("也不再改动", h.own(4), off, 1e-6f)
        val used = p.uvb.stats.describe(false)
        assertTrue(used, used.startsWith("已关 · 清辅音 "))
        UvbBlend.enabled = true
        val (_, reopened) = step(5)
        assertClose("再打开时从关着的状态淡入", floatArrayOf(h.model[5 * h.block]), floatArrayOf(reopened[0]), 1e-6f)
        assertTrue("随后又是真声", (240 until h.block).any { abs(reopened[it] - h.model[5 * h.block + it]) > 0.01f })
    }

    @Test fun silenceMakesTheNextBlockStartClosed() {
        val h = Hiss()
        val p = Pipeline(h.tier, h.voice)
        for (b in 0..2) p.play(generated(h.model, h.block, b), p.uvb.capture(p.window(b)))
        assertTrue("没有静音时门接着开", abs(p.play(generated(h.model, h.block, 3), p.uvb.capture(p.window(3)))[0] - h.model[3 * h.block]) > 1e-4f)
        p.uvb.silence()
        assertEquals("静音之后从关着开始", h.model[4 * h.block], p.play(generated(h.model, h.block, 4), p.uvb.capture(p.window(4)))[0], 1e-6f)
    }

    @Test fun offMeansNoMemoryNoLoadingAndNoChange() {
        UvbBlend.enabled = false
        val uvb = UvbBlend(14_400, 31_200) { throw AssertionError("关着时不该去碰 C++ 库") }
        val block = UvbSignals.noise(14_400, 1L).toFloats()
        val before = block.copyOf()
        assertNull(uvb.capture(FloatArray(NativeRvcEngine.WIN48)))
        uvb.blend(block, FloatArray(16_800), 14_400, null)
        assertSameBits("关着", before, block)
        assertEquals("没用过就不出现在报告里", "", uvb.stats.describe(false))
    }

    @Test fun aLibraryThatWillNotLoadLeavesTheModelAloneAndIsReported() {
        var attempts = 0
        val broken = UvbBlend(14_400, 31_200) { attempts++; throw UnsatisfiedLinkError("没有这个库") }
        val window = FloatArray(NativeRvcEngine.WIN48)
        repeat(3) { assertNull(broken.capture(window)) }
        assertEquals("只试一次，不在每一块上重试", 1, attempts)
        assertTrue("设置页据此如实显示", UvbBlend.unavailable)
        assertEquals("没能启用（C++ 库打不开：UnsatisfiedLinkError），全部用模型的声音", broken.stats.describe(true))
        val odd = UvbBlend(14_401, 31_200) { HostNativeBuild.load() }
        assertNull(odd.capture(window))
        assertEquals("没能启用（块长 14401 不支持），全部用模型的声音", odd.stats.describe(true))
        val fine = UvbBlend(14_400, 31_200) { HostNativeBuild.load() }
        assertNotNull(fine.capture(window))
        assertFalse(UvbBlend.unavailable)
        assertEquals("开，还没有处理过声音", fine.stats.describe(true))
    }

    @Test fun aBlockAllocatesNothing() {
        val s = UvbSignals.sentence(11L, 130.0, 2.0)
        val uvb = stage(NativeEngineConfig.Tier.STANDARD)
        val window = s.voice.copyOf(NativeRvcEngine.WIN48)
        val block = s.model.copyOf(14_400)
        val step = {
            s.model.copyInto(block, 0, 0, block.size) // 每遍都是新的一块，不把上一遍的输出再喂回去
            uvb.blend(block, s.model, 14_400, uvb.capture(window))
            uvb.silence()
        }
        repeat(2_000) { step() }
        repeat(30) { allocatedBytes() }
        val before = allocatedBytes()
        repeat(500) { step() }
        assertTrue("每块零分配", (allocatedBytes() - before) / 500 < 16)
        val used = uvb.stats.describe(true)
        assertTrue(used, Regex("开 · 清辅音 [\\d.]+ 秒 · 呼吸 [\\d.]+ 秒换成真声 · 每块 [\\d.]+ ms，最长 [\\d.]+ ms").matches(used))
    }

    private fun source(rel: String) = HostNativeBuild.appFile("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test fun theEngineBlendsFirstAndForgetsAfterSilence() {
        val engine = source("nativeengine/NativeRvcEngine.kt")
        assertTrue(engine.contains("private val uvbBlend = UvbBlend(config.tier.blockSamples, config.tier.emittedStart * UPP)"))
        assertEquals("每块只取一次", 1, Regex("uvbBlend\\.capture\\(").findAll(engine).count())
        val feature = engine.substringAfter("val realVoice = uvbBlend.capture(win48)").substringBefore("reportInferenceAdpf(synAdpfSession, t1, t3)")
        assertTrue("真声随自己的块进合成线程", feature.indexOf("synExec.execute {") in 0 until feature.indexOf("realVoice = realVoice"))
        val emit = engine.substringAfter("    private fun emit(").substringBefore("\n    }\n")
        val blend = emit.indexOf("uvbBlend.blend(output, yFit, blockSamples + spliced.shift, realVoice)")
        assertTrue("拼接之后", blend > emit.indexOf("val output = spliced.pcm"))
        for (later in listOf("smoothedGain.applyBlock(", "finishInOneCall(", "formantShifter.process", "EchidnaRack.processPost(")) {
            assertTrue("在 $later 之前", blend < emit.indexOf(later))
        }
        val silence = engine.substringAfter("    private fun emitSilence(").substringBefore("telemetry?.recordBlock(")
        assertTrue(silence.contains("uvbBlend.silence()"))
        assertTrue("报告在生成时才读开关", engine.contains("uvb = uvbStats.describe(UvbBlend.enabled),"))
    }

    @Test fun itIsADeveloperExperimentThatIsOffByDefaultAndSaysWhatItDoes() {
        assertEquals("acoustic_uvb", AcousticTuning.KEY_UVB)
        val restore = source("RvcViewModel.kt").substringAfter("private fun restoreAcousticTuning() {").substringBefore("\n    }\n")
        assertTrue("默认关", restore.contains("UvbBlend.enabled =\n            core.prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_UVB, false)"))
        val settings = source("GlassSettingsScreen.kt")
        val switches = settings.substringAfter("private fun AcousticTuningSwitches() {")
        assertTrue("默认关", switches.contains("prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_UVB, false)"))
        val row = switches.substringAfter("title = \"辅音与呼吸用真声（T-134 实验）\"").substringBefore("SettingsSwitchRow(")
        assertTrue(row.contains("!realConsonants -> \"默认：全部由模型合成\""))
        assertTrue("没能启用时如实说", row.contains("UvbBlend.unavailable -> \"C++ 在这台手机上没能启用"))
        assertTrue("当场生效", row.contains("UvbBlend.enabled = on"))
        assertTrue("记住选择", row.contains("putBoolean(com.rvc.app.audio.AcousticTuning.KEY_UVB, on).apply()"))
        assertEquals("只有这一个开关", 1, Regex("UvbBlend\\.enabled = on").findAll(settings).count())
        fun summary(uvb: String) = AcousticTuning.engineSummary(AcousticTuning.EngineSwitches(), 0, 0, 0, 0, uvb = uvb)
        assertFalse("没用过就不占报告的地方", summary("").contains("真声"))
        assertTrue(summary("开，还没有处理过声音").endsWith(" | 辅音用真声=开，还没有处理过声音"))
    }
}
