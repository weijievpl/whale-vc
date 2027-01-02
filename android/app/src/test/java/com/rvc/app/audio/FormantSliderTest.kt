/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.BusHomeCopy
import com.rvc.app.VoiceParamText
import com.rvc.app.nativeengine.HostNativeBuild
import com.rvc.app.nativeengine.HotPathSignals
import com.rvc.app.nativeengine.LiveVoiceParams
import com.rvc.app.nativeengine.NativeEngineConfig
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** T-133：每个音色自己的共振峰滑杆。共振峰整体跟着走、音高和响度不动、拖动没有爆音、回到 0 就逐位还原。 */
class FormantSliderTest {
    private val rate = 48_000.0
    private val block = 14_400
    private val ahead = 2_400
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    /** 三个共振峰的元音，谐波到 6 kHz。 */
    private fun vowel(f0: Double): FloatArray {
        val formants = listOf(700.0 to 130.0, 1_220.0 to 150.0, 2_600.0 to 220.0)
        val harmonics = (6_000 / f0).toInt()
        val level = DoubleArray(harmonics + 1) { h -> 0.02 + formants.sumOf { (center, width) -> exp(-((h * f0 - center) / width).pow(2)) } }
        return FloatArray(block * 3 + ahead) { i ->
            var sum = 0.0
            for (h in 1..harmonics) sum += level[h] * sin(2 * PI * h * f0 * i / rate + 0.7 * h * h)
            (0.06 * sum).toFloat()
        }
    }

    private class Played(val audio: FloatArray, val handled: List<Boolean>, val shifter: FormantShifter)

    /** 每块一个滑杆值，连着播。 */
    private fun play(x: FloatArray, vararg shifts: Float): Played {
        val shifter = FormantShifter(block)
        val audio = FloatArray(shifts.size * block)
        val handled = shifts.toList().mapIndexed { b, st ->
            val end = (b + 1) * block
            val buffer = x.copyOfRange(end - block, end)
            val done = shifter.process(buffer, block, x.copyOfRange(end, end + ahead), st)
            buffer.copyInto(audio, end - block)
            done
        }
        return Played(audio, handled, shifter)
    }

    private fun power(x: FloatArray, from: Int, hz: Double, len: Int = 9_600): Double {
        var re = 0.0
        var im = 0.0
        for (i in 0 until len) {
            val v = x[from + i] * (0.5 - 0.5 * cos(2 * PI * i / (len - 1)))
            re += v * cos(2 * PI * hz * i / rate)
            im -= v * sin(2 * PI * hz * i / rate)
        }
        return re * re + im * im
    }

    /** [lo]–[hi] Hz 内各次谐波的功率重心，也就是这个共振峰现在在哪。 */
    private fun center(x: FloatArray, from: Int, f0: Double, lo: Double, hi: Double): Double {
        var moment = 0.0
        var total = 0.0
        for (h in ceil(lo / f0).toInt()..floor(hi / f0).toInt()) {
            val p = power(x, from, h * f0)
            moment += p * h * f0
            total += p
        }
        return moment / total
    }

    private fun energy(x: FloatArray, from: Int, len: Int = 9_600): Double {
        var sum = 0.0
        for (i in from until from + len) sum += x[i].toDouble() * x[i]
        return sum
    }

    @Test fun everyFormantFollowsTheSliderAndPitchAndLoudnessStay() {
        val bands = listOf(420.0 to 950.0, 950.0 to 1_500.0, 2_000.0 to 3_300.0)
        for ((f0, st) in listOf(110.0 to -2f, 110.0 to -1f, 110.0 to 1f, 110.0 to 2f, 140.0 to -2f, 140.0 to 2f)) {
            val x = vowel(f0)
            val y = play(x, st, st).audio
            val alpha = 2.0.pow(st / 12.0)
            for ((index, band) in bands.withIndex()) {
                val (lo, hi) = band
                val moved = 12 * log2(center(y, block, f0, lo * alpha, hi * alpha) / center(x, block, f0, lo, hi))
                assertTrue("基频 $f0、滑杆 $st：第 ${index + 1} 共振峰动了 $moved 半音", moved / st in 0.6..1.1)
            }
            assertTrue("音高不变：谐波之间没有长出东西", power(y, block, 1.5 * f0) / power(y, block, f0) < 1e-3)
            assertEquals("响度不变", 0.0, 10 * log10(energy(y, block) / energy(x, block)), 0.5)
        }
    }

    @Test fun draggingTheSliderNeverClicks() {
        val x = vowel(140.0)
        // 二阶差分盯的是块边界上的折角与跳变，和两端各自稳定播放时比。
        fun roughness(audio: FloatArray): Float {
            var worst = 0f
            for (i in block - 600 until block + 598) worst = maxOf(worst, abs(audio[i + 2] - 2 * audio[i + 1] + audio[i]))
            return worst
        }
        for ((from, to) in listOf(0f to 2f, 2f to 0f, -2f to 2f, 0f to 0.1f)) {
            val steady = maxOf(roughness(play(x, from, from).audio), roughness(play(x, to, to).audio))
            val moved = roughness(play(x, from, to).audio)
            assertTrue("$from → $to：接缝 $moved，稳定时 $steady", moved < steady * 1.15f)
        }
    }

    @Test fun aNewValueIsFullyInAfterTwentyMillisecondsAndZeroGivesTheVoiceBack() {
        val x = vowel(140.0)
        val settled = block + FormantShifter.N
        val up = play(x, 0f, 2f)
        assertEquals("0 半音的块不处理", listOf(false, true), up.handled)
        assertArrayEquals("约 21 ms 后与一直是 +2 时逐位相同",
            play(x, 2f, 2f).audio.copyOfRange(settled, 2 * block), up.audio.copyOfRange(settled, 2 * block), 0f)

        val back = play(x, 2f, 0f, 0f)
        assertEquals("回到 0 的那一块再过一次，把旧帧收完，之后完全不碰", listOf(true, true, false), back.handled)
        assertFalse(back.shifter.active)
        assertArrayEquals(x.copyOfRange(settled, 2 * block), back.audio.copyOfRange(settled, 2 * block), 1e-6f)
        assertArrayEquals("再下一块逐位等于原声", x.copyOfRange(2 * block, 3 * block), back.audio.copyOfRange(2 * block, 3 * block), 0f)
    }

    @Test fun afterReturningToZeroTheNextShiftFadesInAgain() {
        val x = vowel(140.0)
        val shifter = FormantShifter(block)
        val voiced = FloatArray(35) { 1f }
        fun next(b: Int, st: Float): FloatArray {
            val buffer = x.copyOfRange(b * block, (b + 1) * block)
            shifter.processBlend(buffer, block, x.copyOfRange((b + 1) * block, (b + 1) * block + ahead), st, voiced, 30, 0)
            return buffer
        }
        next(0, 2f)
        assertEquals(1f, shifter.lastWet, 0f)
        next(1, 0f)
        assertEquals("块末已经是干声，湿度从零再来", 0f, shifter.lastWet, 0f)
        assertEquals("第一个采样仍是原声", x[2 * block], next(2, 2f)[0], 0f)
        shifter.reset()
        assertFalse("静音之后从没有偏移开始", shifter.active)
    }

    /** 包络的精细度跟着音高走：旧版固定 60 个系数时，前两个共振峰几乎不动。 */
    @Test fun theEnvelopeDetailFollowsThePitchPeriod() {
        fun order(scale: Float = 1f, vararg peaks: Pair<Int, Float>): Float {
            val cepstrum = FloatArray(FormantShifter.N)
            for ((q, height) in peaks) cepstrum[q] = height * scale
            return FormantShifter.envelopeOrder(cepstrum, scale)
        }
        assertEquals("没有尖峰（清音、气声）", FormantShifter.PLAIN_ORDER, order(), 0f)
        assertEquals("太矮的不算", FormantShifter.PLAIN_ORDER, order(1f, 240 to 0.029f), 0f)
        assertEquals("200 Hz：周期 240，留七成", 168f, order(1f, 240 to 0.2f), 1e-3f)
        assertEquals("两倍周期上的尖峰更高也认第一个", 168f, order(1f, 240 to 0.2f, 480 to 0.22f), 1e-3f)
        assertEquals("没除掉的倍数不影响判断", 168f, order(1_024f, 240 to 0.2f, 480 to 0.22f), 1e-3f)
        assertEquals("很高的嗓音守住下限", FormantShifter.MIN_ORDER, order(1f, 62 to 0.3f), 0f)
        assertEquals("很低的嗓音守住上限", FormantShifter.MAX_ORDER, order(1f, 500 to 0.1f), 0f)
        assertEquals("非有限值按没有尖峰算", FormantShifter.PLAIN_ORDER, FormantShifter.envelopeOrder(FloatArray(FormantShifter.N) { Float.NaN }), 0f)
    }

    @Test fun extremeInputStaysFiniteAndBounded() {
        val n = block * 2 + ahead
        val noise = HotPathSignals.noise(n, 11L, 1f)
        val square = FloatArray(n) { if (sin(2 * PI * 173 * it / rate) >= 0) 1f else -1f }
        for (st in listOf(-5f, -2f, 2f, 5f)) {
            for ((name, x, limit) in listOf(Triple("满幅噪声", noise, 2f), Triple("满幅方波", square, 3.5f), Triple("直流", FloatArray(n) { 1f }, 1.1f))) {
                val y = play(x, st, st).audio
                assertTrue("$name $st 半音：都是有限值", y.all { it.isFinite() })
                val peak = y.maxOf { abs(it) }
                assertTrue("$name $st 半音：峰值 $peak", peak < limit)
            }
            assertTrue("静音仍是静音", play(FloatArray(n), st, st).audio.all { it == 0f })
            assertTrue("极小信号不会被放大", play(FloatArray(n) { 1e-30f }, st, st).audio.all { abs(it) < 1e-28f })
        }
        assertArrayEquals("超出范围按最大值算", play(noise, 6f, 6f).audio, play(noise, 99f, 99f).audio, 0f)
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY)) {
            val y = play(noise, bad)
            assertFalse(y.handled.single())
            assertArrayEquals("非有限值当作 0", noise.copyOfRange(0, block), y.audio, 0f)
        }
        val shifter = FormantShifter(16)
        assertFalse("空块", shifter.process(FloatArray(0), 0, null, 2f))
        assertFalse("比预定的块还长", shifter.process(FloatArray(32) { 0.1f }, 32, null, 2f))
    }

    @Test fun movingTheSliderAllocatesNothing() {
        val shifter = FormantShifter(block)
        val x = HotPathSignals.voice(block, 140.0, 5L)
        val next = HotPathSignals.voice(ahead, 140.0, 6L)
        val buffer = FloatArray(block)
        val voiced = FloatArray(35) { 1f }
        fun turn(i: Int) {
            System.arraycopy(x, 0, buffer, 0, block)
            shifter.processBlend(buffer, block, next, (i % 5 - 2).toFloat(), voiced, 30, 0)
        }
        repeat(30) { HotPathSignals.allocatedBytes() }
        repeat(20) { turn(it) }
        val before = HotPathSignals.allocatedBytes()
        val started = System.nanoTime()
        repeat(40) { turn(it) }
        val ms = (System.nanoTime() - started) / 40 / 1e6
        val perBlock = (HotPathSignals.allocatedBytes() - before) / 40
        HostNativeBuild.note(String.format(Locale.US, "[T-133] 共振峰偏移每 300 ms 块 %.2f ms（CI 主机 JVM，不代表手机）", ms))
        assertTrue("每块分配 $perBlock 字节", perBlock < 16)
    }

    @Test fun theValueReachesTheEngineFromEveryEntrance() {
        val config = NativeEngineConfig(File("role"), formantShift = -1.5f)
        assertEquals(-1.5f, LiveVoiceParams.from(config).formantShift, 0f)
        assertEquals("默认不动", 0f, NativeEngineConfig(File("role")).formantShift, 0f)
        for (bad in listOf(2.1f, -2.1f, Float.NaN)) {
            try { NativeEngineConfig(File("role"), formantShift = bad); fail("配置层拒绝 $bad") } catch (_: IllegalArgumentException) {}
        }
        val vm = src("RvcViewModel.kt")
        assertTrue("实时与文件变声都传整份", vm.contains("\n                params = p,\n") && vm.contains("\n                        voice = p,\n"))
        assertTrue("变声中拖动", vm.contains("AppAudioPreview.updateLiveParams(currentRoleDir(), if (_vitalityPlain.value) p.copy(vitality = 0, prosody = com.rvc.app.audio.Prosody.PLAIN) else p)"))
        val engine = src("nativeengine/NativeRvcEngine.kt")
        assertTrue("回到 0 的那一块还要再过一次", engine.contains("val formantShift = formantSt != 0f || lastFormantSt != 0f"))
        assertTrue("滑杆在 0 时整段跳过", engine.contains("val formant = formantSt != 0f || formantShifter.active\n"))
        assertTrue("缓冲随引擎建好，变声中不临时分配", engine.contains("private val formantShifter = com.rvc.app.audio.FormantShifter(config.tier.blockSamples)"))
    }

    @Test fun eachVoiceRemembersItsOwnValue() {
        val vm = src("RvcViewModel.kt")
        fun body(start: String) = vm.substringAfter(start).substringBefore("\n    }\n")
        assertTrue(body("private fun persistParams(").contains("ledger.save(e, mid, currentTuning(),"))
        val restore = body("private fun restoreParams(")
        val prefs = com.rvc.app.rack.MemoryPrefs()
        prefs.edit().putString("rvc_par_old_formant", "-1.5").apply()
        val ledger = TuningLedger(prefs)
        assertEquals("没有记录就是 0，不沿用上一个音色的", TuningLedger.Kept(0f, false, 0), ledger.load("new", setOf("n")))
        assertEquals("以前存的一位小数照读，补偿方式还是原来的", TuningLedger.Kept(-1.5f, false, 0), ledger.load("old", setOf("o")))
        assertTrue("在手动记录提前返回之前就载入", restore.indexOf("_debugFormant.value =") < restore.indexOf("return\n        }"))
        assertTrue("恢复默认一并归零", body("fun resetVoiceParams() {").contains("_debugFormant.value = "))
        for (hundredths in -200..200) (hundredths / 100f).let {
            assertEquals("一百分之一半音，存了再读一格不差", it, VoiceParamText.parse(VoiceParamText.formant(it), 0f), 0f)
        }
    }

    @Test fun theNumberReadsPlainly() {
        assertEquals("0.00", BusHomeCopy.signedHundredths(0f))
        assertEquals("0.00", BusHomeCopy.signedHundredths(-0.004f))
        assertEquals("0.00", BusHomeCopy.signedHundredths(Float.NaN))
        assertEquals("+0.55", BusHomeCopy.signedHundredths(0.55f))
        assertEquals("-2.00", BusHomeCopy.signedHundredths(-2f))
        val sheet = src("GlassModelLibrary.kt").substringAfter("internal fun VoiceParamsSheet(").substringBefore("internal fun ImportChooserDialog(")
        assertTrue(sheet.contains("-formantLimit..formantLimit, { vm.setDebugFormant(VoiceParamText.formant(it)) }, step = VoiceParamText.FORMANT_STEP)"))
        assertTrue("文件变声页只在动过时才写", src("GlassOfflineConvert.kt").contains("if (formant != 0f) \" · 共振峰 \${BusHomeCopy.signedHundredths(formant)}\" else \"\""))

        fun summary(auto: Boolean, slider: Float) = AcousticTuning.engineSummary(AcousticTuning.EngineSwitches(formantShift = auto), 0, 0, 0, 0, formantSt = slider)
        assertTrue(summary(false, 0f).contains("| C3 共振峰偏移=关"))
        assertTrue(summary(false, -1.5f).contains("| C3 共振峰偏移=滑杆 -1.50 半音"))
        assertTrue(summary(true, 1f).contains("| C3 共振峰偏移=滑杆 +1.00 半音 + 自动补偿（移调 × 0.3，±3 半音内）"))
        val exact = AcousticTuning.engineSummary(AcousticTuning.EngineSwitches(formantShift = true), 0, 0, 0, 0, formantSt = 0.55f, formantExact = true)
        assertTrue("不叠加时也不写成叠加", exact.contains("| C3 共振峰偏移=滑杆 +0.55 半音 | "))
    }
}
