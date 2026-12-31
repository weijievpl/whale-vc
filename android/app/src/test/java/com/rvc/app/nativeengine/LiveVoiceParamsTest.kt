/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.nativeengine

import com.rvc.app.ModelPreset
import com.rvc.app.VoiceParamText
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveVoiceParamsTest {
    @Test fun unifiedDefaultsMatchTheAgreedValues() {
        assertEquals(0f, VoiceParamDefaults.PITCH)
        assertEquals(0.3f, VoiceParamDefaults.INDEX_RATE)
        assertEquals(1f, VoiceParamDefaults.RMS_MIX)
        assertEquals(0.33f, VoiceParamDefaults.PROTECT)
        assertEquals("默认不动共振峰", 0f, VoiceParamDefaults.FORMANT)
        val p = ModelPreset.DEFAULT
        assertEquals(VoiceParamDefaults.INDEX_RATE, p.idx)
        assertEquals(VoiceParamDefaults.RMS_MIX, p.rms)
        assertEquals(VoiceParamDefaults.PROTECT, p.prot)
    }

    @Test fun clampKeepsEveryValueInsideEngineContract() {
        val p = LiveVoiceParams.clamped(99f, 3f, -1f, 0.9f, 7f)
        assertEquals(24f, p.pitchShift)
        assertEquals(1f, p.indexRate)
        assertEquals(0f, p.rmsMix)
        assertEquals(0.5f, p.protect)
        assertEquals(2f, p.formantShift)
        assertEquals(-2f, LiveVoiceParams.clamped(0f, 0f, 1f, 0.33f, -2.01f).formantShift)
    }

    @Test fun nonFiniteInputsFallBackToDefaults() {
        val p = LiveVoiceParams.clamped(Float.NaN, Float.POSITIVE_INFINITY, Float.NaN, Float.NaN, Float.NEGATIVE_INFINITY)
        assertEquals(LiveVoiceParams(0f, 0.3f, 1f, 0.33f, 0f), p)
    }

    private fun sine(n: Int, amp: Float) = FloatArray(n) { (amp * sin(2 * PI * 220.0 * it / 48_000.0)).toFloat() }
    private fun rms(x: FloatArray, from: Int = 0, to: Int = x.size): Float {
        var a = 0.0; for (i in from until to) a += x[i].toDouble() * x[i]
        return sqrt(a / (to - from)).toFloat()
    }

    @Test fun bypassIsAZeroWorkIdentity() {
        val out = sine(14_400, 0.3f)
        val copy = out.copyOf()
        val env = RmsEnvelopeMix.envelope(sine(14_400, 0.05f), 0, 14_400)
        assertSame(out, RmsEnvelopeMix.apply(out, env, 1f))
        assertSame(out, RmsEnvelopeMix.apply(out, env, 0.9995f))
        assertArrayEquals(copy, out, 0f)
        assertTrue(RmsEnvelopeMix.isBypass(Float.NaN))
    }

    @Test fun rateZeroFollowsTheInputEnvelope() {
        val n = 14_400
        val input = sine(n, 0.05f)
        val out = sine(n, 0.4f)
        RmsEnvelopeMix.apply(out, RmsEnvelopeMix.envelope(input, 0, n), 0f)
        assertEquals(rms(input), rms(out), 0.004f)
    }

    @Test fun halfRateIsTheGeometricMeanOfBothLoudnesses() {
        val n = 14_400
        val out = sine(n, 0.4f)
        RmsEnvelopeMix.apply(out, RmsEnvelopeMix.envelope(sine(n, 0.1f), 0, n), 0.5f)
        val expected = sqrt(0.1f * 0.4f) / sqrt(2f)
        assertEquals(expected, rms(out), 0.004f)
    }

    @Test fun gainIsCappedSoQuietModelOutputIsNotBlownUp() {
        val g = RmsEnvelopeMix.gains(floatArrayOf(0.5f), floatArrayOf(1e-5f), 0f)
        assertEquals(RmsEnvelopeMix.MAX_GAIN, g[0])
    }

    @Test fun envelopeUsesTenMillisecondFramesIncludingPartialTail() {
        val env = RmsEnvelopeMix.envelope(FloatArray(1_000) { 1f }, 0, 1_000)
        assertEquals(3, env.size)
        env.forEach { assertEquals(1f, it, 1e-6f) }
    }

    @Test fun envelopeOffsetReadsOnlyTheLatestHop() {
        val win = FloatArray(2_000) { if (it < 1_040) 0f else 0.5f }
        val env = RmsEnvelopeMix.envelope(win, 1_040, 960)
        assertEquals(2, env.size)
        env.forEach { assertEquals(0.5f, it, 1e-6f) }
    }

    @Test fun gainIsInterpolatedWithoutStepsBetweenFrames() {
        val n = 4_800
        val out = FloatArray(n) { 0.2f }
        val input = FloatArray(n) { if (it < n / 2) 0.05f else 0.2f }
        RmsEnvelopeMix.apply(out, RmsEnvelopeMix.envelope(input, 0, n), 0f)
        var maxStep = 0f
        for (i in 1 until n) maxStep = maxOf(maxStep, abs(out[i] - out[i - 1]))
        assertTrue("相邻采样增益跳变 $maxStep 过大", maxStep < 0.002f)
    }

    @Test fun voiceParamTextIsLocaleSafe() {
        assertEquals("0.25", VoiceParamText.format(0.25f))
        assertEquals("-3", VoiceParamText.format(-3.2f, 0))
        assertEquals(0.25f, VoiceParamText.parse("0,25", 1f))
        assertEquals(0.3f, VoiceParamText.parse("abc", 0.3f))
        assertEquals(0.3f, VoiceParamText.parse("NaN", 0.3f))
        assertEquals(12, VoiceParamText.parseKey("12"))
        assertEquals(3, VoiceParamText.parseKey("3.0"))
        assertEquals(0, VoiceParamText.parseKey(null))
    }

    private fun src(rel: String): String = listOf(File("src/main/java"), File("app/src/main/java"), File("android/app/src/main/java"))
        .first { it.isDirectory }.resolve(rel).readText()

    /** 实时、文件、试衣间都用 [NativeEngineConfig.with] 把整份参数交给引擎：一项不少，也不动别的设置。 */
    @Test fun theWholeSetReachesTheEngineAndNothingElseMoves() {
        val voice = LiveVoiceParams(-7f, 0.41f, 0.62f, 0.21f, 0.55f, vitality = 63, formantExact = true)
        val base = NativeEngineConfig(File("role"), tier = NativeEngineConfig.Tier.POWER_SAVE, f0Kind = 1, gateDb = -50f)
        assertEquals(voice, LiveVoiceParams.from(base.with(voice)))
        assertEquals(base, base.with(voice).with(LiveVoiceParams.from(base)))
        assertEquals("默认都是关的", 0 to false, LiveVoiceParams.from(base).let { it.vitality to it.formantExact })
        assertEquals("越界的收回来", listOf(0, 100), listOf(-3, 400).map { LiveVoiceParams.clamped(0f, 0f, 0f, 0f, vitality = it).vitality })
        for (entrance in listOf("AppAudioPreview.kt", "OfflineAudioConverter.kt", "fitting/FittingEngine.kt")) {
            val text = src("com/rvc/app/$entrance")
            assertTrue(entrance, Regex("\\)\\.with\\((?:params|voice)\\)").containsMatchIn(text))
            assertFalse("$entrance 没有漏网的单项", Regex("(?:indexRate|rmsMix|pitchShift|formantShift) = ").containsMatchIn(text))
        }
    }

    /** T-217：点了档位或推荐以后，共振峰就是那个数；开发者开关的自动补偿不再叠一层。 */
    @Test fun anExactFormantIsNotCompensatedAgain() {
        val slider = LiveVoiceParams.clamped(12f, 0.3f, 1f, 0.33f, 0.55f)
        assertEquals("开关关着，就是滑杆", 0.55f, slider.formant(auto = false), 0f)
        assertTrue("开关开着，原来的叠加还在", slider.formant(auto = true) > 2f)
        assertEquals(0.55f, slider.copy(formantExact = true).formant(auto = true), 0f)
        assertEquals(0f, LiveVoiceParams.clamped(0f, 0.3f, 1f, 0.33f).formant(auto = false), 0f)
    }

    @Test fun rmsMixRunsOnSynthesisThreadBeforeOnOutputOnly() {
        val engine = src("com/rvc/app/nativeengine/NativeRvcEngine.kt")
        val emit = engine.substringAfter("private fun emit(").substringBefore("private fun rememberOutputTail(")
        val mix = emit.indexOf("RmsEnvelopeMix.applyWith(output, inputEnvelope, rmsMix, synthOutEnv, synthGains)")
        assertTrue(mix in 0 until emit.indexOf("onOutput(output)"))
        val feature = engine.substringAfter("fun submitHop(").substringAfter("featExec.execute {").substringBefore("synExec.execute {")
        assertEquals("每块只读一次参数快照", 1, Regex("= generatorAtFeature\\.voice\\.value\\b").findAll(feature).count())
        assertFalse(listOf("indexRate", "protect", "pitchShift", "formantShift").any { feature.contains("config.$it") })
        // Oboe 回调与输出环写者完全不认识实时参数。
        listOf("com/rvc/app/OboeAudioBridge.kt", "com/rvc/app/AudioRingBuffers.kt").forEach { rel ->
            val s = src(rel)
            assertFalse(rel, s.contains("RmsEnvelopeMix") || s.contains("LiveVoiceParams"))
        }
    }

    @Test fun voiceSlidersUpdateLiveInsteadOfStoppingPreview() {
        val vm = src("com/rvc/app/RvcViewModel.kt")
        listOf("Rms", "Idx", "Prot", "Formant").forEach { name ->
            assertTrue(name, vm.contains("fun setDebug$name(v: String) { _debug$name.value = v; persistParams(); onVoiceParamsChanged() }"))
        }
        val key = vm.substringAfter("fun setDebugKey(v: String) {").substringBefore("}\n")
        assertTrue("音调多记一笔「亲手定过」，其余同一个次序", key.trim().startsWith("_debugKey.value = v;") && key.trim().endsWith("persistParams(); onVoiceParamsChanged()"))
        val live = vm.substringAfter("private fun onVoiceParamsChanged()").substringBefore("private fun onParamsChanged()")
        assertTrue(live.contains("AppAudioPreview.updateLiveParams("))
        assertFalse(live.contains("AppAudioPreview.stop()"))
    }

    @Test fun legacyInertRmsAndIdxPrefsAreNotRestored() {
        val vm = src("com/rvc/app/RvcViewModel.kt")
        val restore = vm.substringAfter("private fun restoreParams(").substringBefore("private fun onVoiceParamsChanged()")
        assertTrue(restore.contains("VoiceParamText.RMS_MIX_KEY") && restore.contains("VoiceParamText.INDEX_RATE_KEY"))
        assertFalse(restore.contains("paramPrefKey(mid, \"rms\")") || restore.contains("paramPrefKey(mid, \"idx\")"))
    }
}
