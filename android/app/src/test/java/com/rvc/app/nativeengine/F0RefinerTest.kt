/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.AcousticTuning
import java.io.File
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 声学 A2：F0 后处理（八度纠错 / 清浊滞回 / 孤立跳变 / 中值 / 跨块连续）与 FCPE 阈值可配置。 */
class F0RefinerTest {

    private val t = NativeRvcEngine.T

    private fun st(a: Float, b: Float) = 12f * abs(log2(a / b))

    private fun flips(f0: FloatArray): Int = (1 until f0.size).count { (f0[it] > 0f) != (f0[it - 1] > 0f) }

    @Test
    fun isolatedOctaveErrorsAreFoldedBack() {
        val f0 = FloatArray(t) { 200f }
        for (i in 70..73) f0[i] = 400f
        f0[80] = 100f
        val r = F0Refiner(t)
        r.refine(f0, seq = 1, shiftFrames = 30, anchorFrames = 65)
        for (i in 0 until t) assertTrue("帧 $i = ${f0[i]}", st(f0[i], 200f) < 0.1f)
        assertEquals(5L, r.octaveFixes)
    }

    @Test
    fun aSustainedOctaveLeapIsKept() {
        val f0 = FloatArray(t) { if (it < 50) 150f else 300f }
        F0Refiner(t).refine(f0, 1, 30, 65)
        for (i in 0 until 50) assertEquals("交界帧也不被提前折过去", 150f, f0[i], 0.01f)
        for (i in 50 until t) assertEquals("持续一个八度的真实变化保留", 300f, f0[i], 0.01f)
    }

    @Test
    fun voicingChatterIsFilledBlipsRemovedAndRealPausesKept() {
        val f0 = FloatArray(t) { 180f }
        f0[30] = 0f
        f0[40] = 0f; f0[41] = 0f
        for (i in 55..62) f0[i] = 0f
        f0[58] = 180f; f0[59] = 180f
        for (i in 85..87) f0[i] = 0f
        val before = flips(f0)
        val r = F0Refiner(t)
        r.refine(f0, 1, 30, 65)
        assertTrue("1–2 帧空洞补上", f0[30] > 0f && f0[40] > 0f && f0[41] > 0f)
        assertTrue("停顿里 2 帧的碎浊音去掉", (55..62).all { f0[it] == 0f })
        assertTrue("3 帧以上的真实停顿保留", (85..87).all { f0[it] == 0f })
        assertEquals(10, before)
        assertEquals("只剩两段真实停顿的 4 个边界", 4, flips(f0))
        assertEquals(2L, r.gapsFilled)
        assertEquals(1L, r.blipsRemoved)
        val chatter = FloatArray(t) { if (it % 5 == 0) 0f else 180f }
        val chatterBefore = flips(chatter)
        F0Refiner(t).refine(chatter, 1, 30, 65)
        assertTrue("单帧清浊抖动的翻转减少 ≥ 80%：$chatterBefore → ${flips(chatter)}", flips(chatter) * 5 <= chatterBefore)
    }

    @Test
    fun isolatedJumpsAreSmoothedButASentenceFinalFallIsUntouched() {
        val spiky = FloatArray(t) { 220f }
        spiky[50] = 220f * 2f.pow(6f / 12f)
        F0Refiner(t).refine(spiky, 1, 30, 65)
        assertTrue("6 半音的单帧跳变被拉回", st(spiky[50], 220f) < 0.1f)
        val fall = FloatArray(t) { 220f * 2f.pow(-2f * it / (12f * (t - 1))) }
        val original = fall.copyOf()
        F0Refiner(t).refine(fall, 1, 30, 65)
        assertArrayEquals("2 半音的句尾滑降逐位不变", original, fall, 0f)
    }

    @Test
    fun emittedFramesAreCarriedExactlyAcrossBlocksAndBreaksDropTheCarry() {
        val r = F0Refiner(t)
        val a = FloatArray(t) { 150f + it }
        r.refine(a, 7, 30, 65)
        val refinedA = a.copyOf()
        val b = FloatArray(t) { if (it % 2 == 0) 0f else 400f }
        r.refine(b, 8, 30, 65)
        for (i in 0 until 65) assertEquals("已播出帧原样承接", refinedA[i + 30], b[i], 0f)
        val c = FloatArray(t) { 123f }
        r.refine(c, 10, 30, 65)
        assertTrue("块序号断开不承接", c.all { it == 123f })
        r.invalidate()
        val d = FloatArray(t) { 321f }
        r.refine(d, 11, 30, 65)
        assertTrue("失效后不承接", d.all { it == 321f })
    }

    @Test
    fun garbageIsSanitizedAndTheHotPathDoesNotAllocate() {
        val f0 = FloatArray(t) { 200f }
        f0[10] = Float.NaN; f0[11] = -5f; f0[12] = Float.POSITIVE_INFINITY; f0[13] = 5_000f
        F0Refiner(t).refine(f0, 1, 30, 65)
        assertTrue(f0.all { it.isFinite() && it >= 0f })
        val src = File("src/main/java/com/rvc/app/nativeengine/F0Refiner.kt").readText().replace("\r\n", "\n")
        val body = src.substringAfter("fun refine(").substringBefore("\n    companion object")
        for (alloc in listOf("FloatArray(", "BooleanArray(", "listOf(", "sorted", "toList", "copyOf")) {
            assertFalse("特征线程上不得分配：$alloc", body.contains(alloc))
        }
    }

    @Test
    fun fcpeThresholdIsConfigurableAndStrictDropsBreathyFrames() {
        val sal = FloatArray(Fcpe.N_CLASS)
        sal[180] = 0.01f
        assertTrue("旧阈值 0.006：气声被判成浊音", Fcpe.decode(sal, 1, AcousticTuning.FCPE_THRESHOLD_LEGACY)[0] > 0f)
        assertEquals("严格阈值 0.02：判清音", 0f, Fcpe.decode(sal, 1, AcousticTuning.FCPE_THRESHOLD_STRICT)[0], 0f)
        assertEquals("默认与 RVC / w-okada 一致", 0.006f, AcousticTuning.EngineSwitches().fcpeThreshold, 0f)
        assertEquals("严格阈值为可选 A/B", 0.02f, AcousticTuning.EngineSwitches(fcpeStrict = true).fcpeThreshold, 0f)
        val line = AcousticTuning.engineSummary(AcousticTuning.EngineSwitches(), 3, 4, 5, 6)
        assertTrue(line, line.startsWith("A2 F0 后处理=开（八度纠错 3 · 清音补洞 4 · 碎浊音 5 · 孤立跳变 6） | FCPE 阈值=0.006"))
    }

    @Test
    fun engineRefinesBeforeProtectAndPitchAndInvalidatesOnSilence() {
        val engine = File("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        val feature = engine.substringAfter("fun submitHop(").substringAfter("featExec.execute {").substringBefore("synExec.execute {")
        val refine = feature.indexOf("if (acoustic.f0Refine) f0Refiner.refine(f0, id, config.tier.block, config.tier.emittedStart, if (acoustic.octaveEar) a16 else null)")
        assertTrue(refine > feature.indexOf("val f0 = f0Scratch"))
        assertTrue("protect 与 f0ToPitch 用修正后的 F0", refine in 0 until feature.indexOf("NativeProtect.applyFlat(") &&
            refine < feature.indexOf("Rmvpe.f0ToPitch(f0"))
        val quiet = feature.substringAfter("if (decision == NativeSpeechGate.Decision.QUIET || zeroTail) {").substringBefore("return@execute")
        assertTrue("静音跳块后不承接", quiet.contains("f0Refiner.invalidate()"))
        assertTrue(engine.contains("core.run(x16, advance, confidence, acoustic.fcpeThreshold)"))
        assertTrue(engine.contains("prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_F0_REFINE, true)"))
        val settings = File("src/main/java/com/rvc/app/GlassSettingsScreen.kt").readText().replace("\r\n", "\n")
        val switches = settings.substringAfter("private fun AcousticTuningSwitches()")
        assertTrue(switches.contains("AcousticTuning.KEY_F0_REFINE, on") && switches.contains("AcousticTuning.KEY_FCPE_STRICT, on"))
        val telemetry = File("src/main/java/com/rvc/app/nativeengine/AudioTimelineTelemetry.kt").readText()
        assertTrue(telemetry.contains("sb.append(\"- 声学处理: \")"))
    }
}
