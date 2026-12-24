/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 声学 C3：输出侧共振峰偏移（倒谱包络弯折，零附加延迟、分块无缝、音高与响度不变；自动补偿默认关）。 */
class FormantShifterTest {

    private val sr = 48_000
    private val block = 14_400

    /** f0=100Hz 的元音：谐波幅度服从 1000Hz 处的共振峰包络。 */
    private val vowel: FloatArray by lazy {
        FloatArray(60_000) { n ->
            var s = 0.0
            for (h in 1 until 60) {
                val f = h * 100.0
                s += (exp(-((f - 1000.0) / 250.0).let { it * it }) + 0.05) * sin(2 * PI * f * n / sr)
            }
            (0.05 * s).toFloat()
        }
    }

    private fun shifted(st: Float, start: Int = 3_000): FloatArray {
        val shifter = FormantShifter(block)
        shifter.remember(vowel.copyOfRange(start - FormantShifter.HISTORY, start), FormantShifter.HISTORY)
        val out = vowel.copyOfRange(start, start + block)
        shifter.process(out, block, vowel.copyOfRange(start + block, start + block + 2_400), st)
        return out
    }

    private fun power(x: FloatArray, from: Int, len: Int, hz: Double): Double {
        var re = 0.0
        var im = 0.0
        for (i in 0 until len) {
            val w = 0.5 - 0.5 * cos(2 * PI * i / (len - 1))
            val v = x[from + i] * w
            re += v * cos(2 * PI * hz * i / sr)
            im -= v * sin(2 * PI * hz * i / sr)
        }
        return re * re + im * im
    }

    private fun centroid(x: FloatArray, from: Int = 2_048, len: Int = 9_600): Double {
        var num = 0.0
        var den = 0.0
        var hz = 300.0
        while (hz < 2_500.0) {
            val p = power(x, from, len, hz)
            num += p * hz; den += p
            hz += 25.0
        }
        return num / den
    }

    private fun rmsDb(x: FloatArray, from: Int, to: Int) = 10 * log10((from until to).sumOf { x[it].toDouble() * x[it] } / (to - from))

    @Test
    fun autoAmountFollowsThePitchShiftWithinThreeSemitones() {
        assertEquals(0f, FormantShifter.autoShiftSt(1.5f), 0f)
        assertEquals(3f, FormantShifter.autoShiftSt(12f), 0f)
        assertEquals(-2.5f, FormantShifter.autoShiftSt(-8f), 0f)
        assertEquals(1.5f, FormantShifter.autoShiftSt(5f), 0f)
        assertEquals(0f, FormantShifter.autoShiftSt(Float.NaN), 0f)
    }

    @Test
    fun zeroShiftIsBitExactAndANearZeroShiftReconstructs() {
        val original = vowel.copyOfRange(3_000, 3_000 + block)
        val untouched = original.copyOf()
        assertFalse(FormantShifter(block).process(untouched, block, null, 0f))
        assertArrayEquals("0 半音不处理", original, untouched, 0f)
        val near = shifted(1e-4f)
        var err = 0f
        for (i in near.indices) err = maxOf(err, abs(near[i] - original[i]))
        assertTrue("√Hann 分析 + 合成、75% 重叠：完整重建（误差 $err）", err < 1e-3f)
    }

    @Test
    fun formantsMoveUpAndDownWhileLoudnessStays() {
        val original = vowel.copyOfRange(3_000, 3_000 + block)
        val c0 = centroid(original)
        val up = shifted(3f)
        val down = shifted(-3f)
        assertTrue("+3 半音：包络质心上移 > 10%（${centroid(up) / c0}）", centroid(up) / c0 > 1.10)
        assertTrue("−3 半音：包络质心下移 > 9%（${centroid(down) / c0}）", centroid(down) / c0 < 0.91)
        assertEquals("响度不变（±0.5dB）", rmsDb(original, 2_048, block), rmsDb(up, 2_048, block), 0.5)
        assertEquals(rmsDb(original, 2_048, block), rmsDb(down, 2_048, block), 0.5)
    }

    @Test
    fun pitchIsUntouchedHarmonicsStayOnTheHundredHertzGrid() {
        val up = shifted(3f)
        val between = power(up, 2_048, 9_600, 150.0)
        val onGrid = power(up, 2_048, 9_600, 100.0)
        assertTrue("谐波之间几乎没有能量：${between / onGrid}", between / onGrid < 0.01)
    }

    @Test
    fun blockSplitsAreSeamlessBecauseTheHopGridIsGlobal() {
        val start = 3_000
        val whole = FormantShifter(block * 2)
        whole.remember(vowel.copyOfRange(start - FormantShifter.HISTORY, start), FormantShifter.HISTORY)
        val wholeOut = vowel.copyOfRange(start, start + block * 2)
        whole.process(wholeOut, block * 2, vowel.copyOfRange(start + block * 2, start + block * 2 + 2_400), 3f)
        val split = FormantShifter(block)
        split.remember(vowel.copyOfRange(start - FormantShifter.HISTORY, start), FormantShifter.HISTORY)
        val a = vowel.copyOfRange(start, start + block)
        val b = vowel.copyOfRange(start + block, start + block * 2)
        split.process(a, block, b.copyOfRange(0, 2_400), 3f)
        split.process(b, block, vowel.copyOfRange(start + block * 2, start + block * 2 + 2_400), 3f)
        var diff = 0f
        for (i in 0 until block) {
            diff = maxOf(diff, abs(a[i] - wholeOut[i]), abs(b[i] - wholeOut[block + i]))
        }
        assertTrue("分块与整段逐样本一致（差 $diff）", diff < 1e-4f)
        val bigShifter = FormantShifter(10)
        val tooLong = FloatArray(20) { 0.1f }
        assertFalse("超过容量的块不处理", bigShifter.process(tooLong, 20, null, 3f))
    }

    @Test
    fun hotPathDoesNotAllocateAndTheEngineKeepsItOffByDefault() {
        val src = File("src/main/java/com/rvc/app/audio/FormantShifter.kt").readText().replace("\r\n", "\n")
        val hot = src.substringAfter("fun process(buffer: FloatArray").substringBefore("\n}\n")
        for (alloc in listOf("FloatArray(", "DoubleArray(", "IntArray(", "copyOf", "listOf(")) {
            assertFalse("合成线程热路径不分配：$alloc", hot.contains(alloc))
        }
        assertFalse("默认关闭", AcousticTuning.EngineSwitches().formantShift)
        val engine = File("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        val emit = engine.substringAfter("private fun emit(").substringBefore("private fun rememberOutputTail(")
        // T-107 A3：C3 改为按清浊渐变（processBlend），位置仍在包络混合之后、后级机架之前。
        val shift = emit.indexOf("formantShifter.processBlend(output, output.size, spliced.nextTail, formantSt, voicing, config.tier.block, spliced.shift)")
        assertTrue("包络混合之后、后级机架之前", shift > emit.indexOf("RmsEnvelopeMix.applyWith(output, inputEnvelope, rmsMix, synthOutEnv, synthGains)") &&
            shift < emit.indexOf("com.rvc.app.EchidnaRack.processPost(output, output.size)"))
        assertTrue("静音块重置历史", engine.substringAfter("val output = NativeSola.fadeOutToSilence(").substringBefore("onOutput(output)")
            .contains("\n                    formantShifter.reset()\n"))
        // T-133：音色自己的滑杆永远算数，开发者开关只是另加一份自动量。
        assertTrue(engine.contains("val formantSt = params.formantShift + if (acoustic.formantShift) com.rvc.app.audio.FormantShifter.autoShiftSt(params.pitchShift) else 0f"))
        assertTrue(File("src/main/java/com/rvc/app/GlassSettingsScreen.kt").readText().contains("AcousticTuning.KEY_FORMANT_SHIFT, on"))
    }
}
