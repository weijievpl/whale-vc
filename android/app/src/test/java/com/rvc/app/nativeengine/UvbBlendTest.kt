/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.nativeengine.HotPathSignals.allocatedBytes
import com.rvc.app.nativeengine.HotPathSignals.assertSameBits
import com.rvc.app.nativeengine.UvbSignals.Kind
import com.rvc.app.nativeengine.UvbSignals.decibels
import com.rvc.app.nativeengine.UvbSignals.high
import com.rvc.app.nativeengine.UvbSignals.ringing
import com.rvc.app.nativeengine.UvbSignals.riseMs
import com.rvc.app.nativeengine.UvbSignals.toFloats
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * T-134 ①：三路分频混合的证伪测试。编的是出货的 C++ 源码，经出货的 JNI 桥调用；
 * 参考数字来自先写好的 Python 模型。模型输出是合成的（见 [UvbSignals]），不代表真机听感。
 */
class UvbBlendTest {
    private val tiers = NativeEngineConfig.Tier.entries.map { it.blockSamples }.distinct()

    @Before fun attachNative() = HostNativeBuild.load()

    private class Run(val out: FloatArray, val consonants: Int, val breaths: Int, val limited: Int)

    /** 像引擎那样一块一块地喂：前视取自下一段模型输出，麦克风声前后各多 50 ms。 */
    private fun run(voice: FloatArray, model: FloatArray, block: Int = 14_400, open: (Int) -> Boolean = { true }): Run {
        val margin = UvbBlend.MARGIN
        val padded = FloatArray(margin + voice.size + margin + block).also { voice.copyInto(it, margin) }
        val ahead = model.copyOf(model.size + block)
        val memory = FloatArray(UvbKernel.nativeMemoryFloats(block))
        val out = FloatArray(model.size / block * block)
        var consonants = 0
        var breaths = 0
        var limited = 0
        for (b in 0 until model.size / block) {
            val samples = model.copyOfRange(b * block, (b + 1) * block)
            val result = UvbKernel.nativeBlend(
                samples, ahead, (b + 1) * block, padded.copyOfRange(b * block, (b + 1) * block + 2 * margin), memory, b == 0, open(b),
            )
            assertTrue("第 $b 块被拒", result >= 0)
            consonants += result and 0xFF
            breaths += (result shr 8) and 0xFF
            limited += result shr 16
            samples.copyInto(out, b * block)
        }
        return Run(out, consonants, breaths, limited)
    }

    private fun note(text: String) = HostNativeBuild.note("[T-134 UVB] $text")
    private fun f(value: Double) = String.format(Locale.US, "%.2f", value)

    @Test fun consonantsKeepTheirAttackLoseTheMetallicRingAndStayAsLoud() {
        // 参考数字：Python 模型的跳数。允许差 2 跳（单精度与双精度在门限附近的取舍）。
        for ((case, counts) in listOf(Triple(11L, 130.0, 2.0) to (69 to 46), Triple(12L, 210.0, 0.67) to (68 to 45))) {
            val s = UvbSignals.sentence(case.first, case.second, case.third)
            val r = run(s.voice, s.model)
            assertEquals("清辅音跳数", counts.first.toDouble(), r.consonants.toDouble(), 2.0)
            assertEquals("呼吸跳数", counts.second.toDouble(), r.breaths.toDouble(), 2.0)
            val real = high(s.voice)
            val model = high(s.model)
            val mixed = high(r.out)

            val rise = listOf(real, model, mixed).map { riseMs(it, s.burstAt) }
            assertTrue("爆破音起音 $rise", rise[1] >= 12.0 && rise[2] <= 1.5)
            val before = listOf(real, model, mixed).map { x ->
                decibels(x) { it in s.burstAt - 960 until s.burstAt - 48 } - decibels(x) { it in s.burstAt until s.burstAt + 480 }
            }
            assertTrue("爆破之前的提前量 $before", before[1] > -8 && before[2] < -20)

            // 只看门全开的地方：离标签边界 20 ms 以上。
            val steady = { i: Int -> (s.kinds[i] == Kind.FRICATIVE || s.kinds[i] == Kind.BREATH) && s.kinds[i - 960] == s.kinds[i] && s.kinds[i + 960] == s.kinds[i] }
            val ring = listOf(real, model, mixed).map { ringing(it, steady) }
            assertTrue("金属感 $ring", ring[1] > 0.2 && ring[2] < 0.08)
            for (kind in listOf(Kind.FRICATIVE, Kind.BREATH)) {
                val change = decibels(mixed) { s.kinds[it] == kind } - decibels(model) { s.kinds[it] == kind }
                assertEquals("$kind 的响度跟着模型走", 0.0, change, 1.0)
            }
            note(
                "基频 ${case.second}：爆破起音 真声 ${f(rise[0])} / 模型 ${f(rise[1])} / 混合 ${f(rise[2])} ms；" +
                    "爆破前 20 ms 高频 ${f(before[0])} / ${f(before[1])} / ${f(before[2])} dB；" +
                    "10 ms 重复度 ${f(ring[0])} / ${f(ring[1])} / ${f(ring[2])}；清辅音 ${r.consonants} 跳，呼吸 ${r.breaths} 跳",
            )
        }
    }

    @Test fun voicedSoundIsNeverTouched() {
        for ((seed, f0) in listOf(11L to 90.0, 12L to 130.0, 13L to 210.0, 14L to 420.0)) {
            val s = UvbSignals.sentence(seed, f0, 1.5)
            val out = run(s.voice, s.model).out
            var checked = 0
            for (i in 1_200 until out.size - 1_200) {
                val voiced = { at: Int -> s.kinds[at] == Kind.VOWEL || s.kinds[at] == Kind.VOICED_FRICATIVE }
                if (!voiced(i) || !voiced(i - 1_200) || !voiced(i + 1_200)) continue
                assertEquals("基频 $f0 第 $i 个样本", s.model[i].toRawBits(), out[i].toRawBits())
                checked++
            }
            assertTrue(checked > 20_000)
        }
    }

    /** 最坏情形：模型把真声原样晚一点说了一遍，两路完全相关。直接相加会出一排深谷，分频替换不会。 */
    @Test fun thereIsNoCombFilterEvenWhenTheModelEchoesTheVoice() {
        val n = 86_400
        val hiss = UvbSignals.bandPass(UvbSignals.noise(n + 1_024, 5L), 3_000.0, 15_500.0).copyOfRange(512, 512 + n)
        val rms = sqrt(hiss.sumOf { it * it } / n)
        val shape = UvbSignals.ramps(9_600, 480, 480)
        for (i in 0 until n) hiss[i] *= if (i % 14_400 in 2_880 until 12_480) 0.05 / rms * shape[i % 14_400 - 2_880] else 0.0
        val voice = hiss.toFloats()
        for (delay in listOf(14, 48, 144, 336)) {
            val echo = FloatArray(n) { if (it < delay) 0f else voice[it - delay] }
            val summed = ripple(voice, FloatArray(n) { 0.5f * (voice[it] + echo[it]) })
            val blended = ripple(voice, run(voice, echo).out)
            assertTrue("晚 $delay：直接相加本来就该有深谷 $summed", summed.second < -10)
            assertTrue("晚 $delay：分频混合 $blended", blended.first < 0.1 && blended.second > -0.3)
            note("模型晚 ${f(delay / 48.0)} ms：直接相加 起伏 ${f(summed.first)} dB、最深 ${f(summed.second)} dB；分频混合 起伏 ${f(blended.first)} dB、最深 ${f(blended.second)} dB")
        }
    }

    /** 稳定段里 [y] 对 [x] 的传递函数在 5–15 kHz 的（标准差，最深处比中位低多少），单位 dB。 */
    private fun ripple(x: FloatArray, y: FloatArray): Pair<Double, Double> {
        val size = 1_024
        val window = DoubleArray(size) { 0.5 - 0.5 * cos(2 * PI * (it + 0.5) / size) }
        val cosine = DoubleArray(size) { cos(2 * PI * it / size) }
        val sine = DoubleArray(size) { sin(2 * PI * it / size) }
        val levels = (107 until 320).map { bin ->
            var re = 0.0
            var im = 0.0
            var power = 0.0
            for (b in 1..5) for (q in 0 until 4) {
                val from = b * 14_400 + 4_800 + q * 1_280
                var xr = 0.0
                var xi = 0.0
                var yr = 0.0
                var yi = 0.0
                for (i in 0 until size) {
                    val c = cosine[bin * i % size] * window[i]
                    val s = sine[bin * i % size] * window[i]
                    xr += x[from + i] * c
                    xi -= x[from + i] * s
                    yr += y[from + i] * c
                    yi -= y[from + i] * s
                }
                re += xr * yr + xi * yi
                im += xr * yi - xi * yr
                power += xr * xr + xi * xi
            }
            20 * log10(hypot(re, im) / power + 1e-9)
        }
        val mean = levels.average()
        return sqrt(levels.sumOf { (it - mean) * (it - mean) } / levels.size) to levels.min() - levels.sorted()[levels.size / 2]
    }

    @Test fun theConsonantLevelFollowsTheModelNotTheMicrophone() {
        val s = UvbSignals.sentence(11L, 130.0, 2.0)
        val unvoiced = { i: Int -> s.kinds[i] == Kind.FRICATIVE }
        for ((micGain, modelGain) in listOf(1f to 0.1f, 0.1f to 1f, 0.3f to 1.5f)) {
            val model = FloatArray(s.model.size) { s.model[it] * modelGain }
            val out = run(FloatArray(s.voice.size) { s.voice[it] * micGain }, model).out
            val change = decibels(high(out), unvoiced) - decibels(high(model), unvoiced)
            assertEquals("麦克风 ×$micGain 模型 ×$modelGain", 0.0, change, 1.5)
        }
    }

    @Test fun steadyBackgroundNoiseNeverOpensTheGate() {
        val n = 86_400
        val hum = FloatArray(n) { (0.004 * sin(2 * PI * 100 * it / 48_000) + 0.002 * sin(2 * PI * 150 * it / 48_000)).toFloat() }
        val hiss = UvbSignals.noise(n, 3L)
        val model = UvbSignals.noise(n, 4L).let { x -> FloatArray(n) { (x[it] * 0.01).toFloat() } }
        assertSameBits("麦克风全是零", model, run(FloatArray(n), model).out)
        for (level in listOf(0.0005, 0.003, 0.01)) {
            val noise = FloatArray(n) { (hiss[it] * level).toFloat() + hum[it] }
            assertSameBits("一直有底噪 $level", model, run(noise, model).out)
            // 说话检测会把停顿写成真零：之后的底噪可能被当成呼吸，那也只能换音色，不能变响，更不能漏进停顿里。
            val gated = FloatArray(n) { if (it % 28_800 in 9_600 until 19_200) 0f else noise[it] }
            val out = run(gated, model).out
            val change = decibels(high(out)) { it % 28_800 !in 7_200 until 21_600 } - decibels(high(model)) { it % 28_800 !in 7_200 until 21_600 }
            assertEquals("停顿写成真零，底噪 $level", 0.0, change, 1.0)
            for (at in 12_000 until n step 28_800) assertSameBits("停顿里 $at", model.copyOfRange(at, at + 4_800), out.copyOfRange(at, at + 4_800))
        }
    }

    @Test fun nothingClips() {
        val s = UvbSignals.sentence(12L, 210.0, 0.67)
        val top = s.model.maxOf { abs(it) }
        val loud = FloatArray(s.model.size) { s.model[it] / top * 0.97f }
        val shout = FloatArray(s.voice.size) { s.voice[it] * 3f }
        val r = run(shout, loud)
        assertTrue("峰值 ${r.out.maxOf { abs(it) }}", r.out.all { it.isFinite() && abs(it) <= 0.98f })
        // 模型自己的清音就顶到头：换进来的高频只能用剩下的余量。
        val hot = FloatArray(s.model.size) { if (s.kinds[it] == Kind.FRICATIVE) (0.9 * sin(2 * PI * 300 * it / 48_000)).toFloat() + 6 * s.model[it] else s.model[it] }
        val squeezed = run(shout, FloatArray(hot.size) { hot[it].coerceIn(-0.97f, 0.97f) })
        assertTrue("收窄过", squeezed.limited > 0)
        assertTrue("峰值 ${squeezed.out.maxOf { abs(it) }}", squeezed.out.all { it.isFinite() && abs(it) <= 0.98f + 1e-6f })
        note("湿声峰值 0.97：输出峰值 ${f(r.out.maxOf { abs(it) }.toDouble())}；清音顶满时 ${f(squeezed.out.maxOf { abs(it) }.toDouble())}，收窄 ${squeezed.limited} 块")
    }

    @Test fun badSamplesAreSkippedAndLeaveNoTrace() {
        val s = UvbSignals.sentence(11L, 130.0, 2.0)
        val block = 14_400
        val margin = UvbBlend.MARGIN
        val voice = FloatArray(margin + s.voice.size + margin + block).also { s.voice.copyInto(it, margin) }
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, 1e30f)) {
            val memory = FloatArray(UvbKernel.nativeMemoryFloats(block))
            val poisoned = voice.copyOfRange(0, block + 2 * margin).also { it[5_000] = bad }
            val samples = s.model.copyOf(block)
            assertTrue(UvbKernel.nativeBlend(samples, s.model, block, poisoned, memory, true, true) < 0)
            assertSameBits("$bad：这一块原样", s.model.copyOf(block), samples)
            val clean = FloatArray(memory.size)
            val after = s.model.copyOfRange(block, 2 * block)
            val expected = after.copyOf()
            val next = voice.copyOfRange(block, 2 * block + 2 * margin)
            val result = UvbKernel.nativeBlend(after, s.model, 2 * block, next, memory, true, true)
            assertEquals(UvbKernel.nativeBlend(expected, s.model, 2 * block, next, clean, true, true), result)
            assertSameBits("$bad：下一块像刚开始一样", expected, after)
        }
    }

    @Test fun theSwitchTakesEffectWithoutAClick() {
        val s = UvbSignals.sentence(12L, 210.0, 0.67)
        val always = run(s.voice, s.model).out
        assertSameBits("一直关着", s.model, run(s.voice, s.model, open = { false }).out)
        val opened = { b: Int -> b % 2 == 0 }
        val out = run(s.voice, s.model, open = opened).out
        val change = FloatArray(out.size) { out[it] - s.model[it] }
        val usual = FloatArray(out.size) { always[it] - s.model[it] }
        fun jump(x: FloatArray, from: Int, to: Int) = (from + 2 until to).maxOf { abs(x[it] - 2 * x[it - 1] + x[it - 2]) }
        val limit = jump(usual, 0, usual.size)
        for (b in 1 until out.size / 14_400) {
            val seam = jump(change, b * 14_400 - 240, b * 14_400 + 480)
            assertTrue("第 $b 块开头的突变 $seam，正常说话最大 $limit", seam <= limit * 1.01f)
            if (!opened(b)) assertSameBits("关掉 2.5 ms 后就是模型原样", s.model.copyOfRange(b * 14_400 + 120, (b + 1) * 14_400), out.copyOfRange(b * 14_400 + 120, (b + 1) * 14_400))
        }
    }

    @Test fun everyTierGivesTheSameResultAndNoSeams() {
        val long = List(3) { UvbSignals.sentence(20L + it, 130.0 + 40 * it, 1.5) }
        val voice = long.map { it.voice }.reduce { a, b -> a + b }
        val model = long.map { it.model }.reduce { a, b -> a + b }
        val runs = tiers.associateWith { run(voice, model, it) }
        val kinds = long.flatMap { it.kinds.asList() }
        val reference = high(runs.getValue(14_400).out)
        for ((block, r) in runs) {
            val mixed = high(r.out)
            val size = minOf(mixed.size, reference.size) - 960
            val gap = decibels(DoubleArray(size) { mixed[it] - reference[it] }) { kinds[it] == Kind.FRICATIVE || kinds[it] == Kind.BURST } -
                decibels(reference.copyOf(size)) { kinds[it] == Kind.FRICATIVE || kinds[it] == Kind.BURST }
            assertTrue("块长 $block 与标准档差 ${f(gap)} dB（只该差在跨块平滑的音量上）", gap < -12)
            val change = FloatArray(r.out.size) { r.out[it] - model[it] }
            val bends = DoubleArray(change.size) { if (it < 2) 0.0 else abs(change[it] - 2.0 * change[it - 1] + change[it - 2]) }
            val usual = bends.max()
            for (at in block until change.size step block) {
                val seam = (at - 2..at + 2).maxOf { bends[it] }
                assertTrue("块长 $block 在 $at 的接缝 $seam，全句最大 $usual", seam <= usual * 0.9)
            }
        }
    }

    @Test fun oneBlockCostsFarLessThanTheBudget() {
        val s = UvbSignals.sentence(11L, 130.0, 2.0)
        val margin = UvbBlend.MARGIN
        for (block in tiers) {
            val voice = s.voice.copyOf(block + 2 * margin)
            val model = s.model.copyOf(block)
            val memory = FloatArray(UvbKernel.nativeMemoryFloats(block))
            val samples = FloatArray(block)
            val times = LongArray(400) {
                model.copyInto(samples)
                val start = System.nanoTime()
                val result = UvbKernel.nativeBlend(samples, s.model, block, voice, memory, false, true)
                val spent = System.nanoTime() - start
                assertTrue(result > 0)
                spent
            }.also { it.sort() }
            val median = times[200] / 1e3
            note("块长 ${block / 48} ms：每块中位 ${f(median)} µs，p95 ${f(times[380] / 1e3)} µs（CI 主机，单线程，不代表手机）")
            assertTrue("块长 $block 中位 $median µs", median < 1_500)
        }
    }

    @Test fun aBlockAllocatesNothing() {
        val s = UvbSignals.sentence(11L, 130.0, 2.0)
        val stats = UvbStats()
        val blend = requireNotNull(UvbBlend.create(14_400, stats) { HostNativeBuild.load() })
        val window = FloatArray(48_000).also { s.voice.copyInto(it, 0, 0, 48_000) }
        val block = s.model.copyOf(14_400)
        val step = {
            blend.blend(block, s.model, 14_400, blend.capture(window, 31_200), true)
            blend.silence()
        }
        repeat(2_000) { step() }
        repeat(30) { allocatedBytes() }
        val before = allocatedBytes()
        repeat(500) { step() }
        assertTrue("每块零分配", (allocatedBytes() - before) / 500 < 16)
        assertTrue(stats.describe(), Regex("清辅音 [\\d.]+ 秒 · 呼吸 [\\d.]+ 秒换成真声 · 每块 [\\d.]+ ms，最长 [\\d.]+ ms.*").matches(stats.describe()))
    }

    @Test fun itStaysOffAndSaysWhyWhenTheLibraryIsMissing() {
        val stats = UvbStats()
        assertEquals("没用过就不出现在报告里", "", stats.describe())
        assertNull(UvbBlend.create(14_400, stats) { throw UnsatisfiedLinkError("没有这个库") })
        assertTrue(UvbBlend.unavailable)
        assertEquals("没能启用（C++ 库不可用：UnsatisfiedLinkError），全部用模型的声音", stats.describe())
        assertNull("块长不是整跳", UvbBlend.create(14_401, stats) { HostNativeBuild.load() })
        assertEquals("没能启用（块长 14401 不支持），全部用模型的声音", stats.describe())
        assertNotNull(UvbBlend.create(14_400, stats) { HostNativeBuild.load() })
        assertFalse(UvbBlend.unavailable)
        assertEquals("修好之后不留旧原因", "", stats.describe())
        for (tier in tiers) assertTrue("块长 $tier 要支持", UvbKernel.nativeMemoryFloats(tier) > 2 * tier)
    }

    @Test fun wrongSizesAreRefusedBeforeAnythingIsWritten() {
        val block = 14_400
        val margin = UvbBlend.MARGIN
        val samples = UvbSignals.noise(block, 1L).toFloats()
        val copy = samples.copyOf()
        val memory = FloatArray(UvbKernel.nativeMemoryFloats(block))
        val voice = FloatArray(block + 2 * margin)
        val next = FloatArray(48)
        fun call(pcm: FloatArray = samples, following: FloatArray = next, at: Int = 0, mic: FloatArray = voice, state: FloatArray = memory) =
            UvbKernel.nativeBlend(pcm, following, at, mic, state, true, true)
        assertTrue(call(following = FloatArray(47)) < 0)
        assertTrue(call(at = 1) < 0)
        assertTrue(call(at = -1) < 0)
        assertTrue(call(at = Int.MAX_VALUE) < 0)
        assertTrue(call(mic = FloatArray(voice.size - 1)) < 0)
        assertTrue(call(mic = FloatArray(voice.size + 1)) < 0)
        assertTrue(call(state = FloatArray(memory.size - 1)) < 0)
        assertTrue(call(pcm = FloatArray(block - 1)) < 0)
        assertTrue(call(pcm = FloatArray(240 * 129), mic = FloatArray(240 * 129 + 2 * margin), state = FloatArray(200_000)) < 0)
        assertTrue("同一个数组不能又当输入又当输出", call(following = samples) < 0)
        assertSameBits("被拒的都没有动过", copy, samples)
        assertTrue(call() >= 0)
    }

    @Test fun sanitizersFindNothingInTheBlendKernel() {
        val (exit, log) = HostNativeBuild.runSanitizedUvbSelfTest()
        assertEquals("ASan / UBSan / LSan 自测：\n$log", 0, exit)
        assertTrue(log, log.contains("uvb selftest OK"))
        note("${log.trim()}（AddressSanitizer + UBSan + LeakSanitizer）")
    }

    @Test fun theKernelLivesInTheExistingLibraryAndMatchesTheKotlinDeclarations() {
        fun code(rel: String) = HostNativeBuild.appFile(rel).readText().replace("\r\n", "\n")
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), "").replace(Regex("//[^\\n]*"), "")
        val kernel = code("src/main/cpp/whale_uvb_blend.hpp")
        for (banned in listOf("malloc", "calloc", "std::vector", "std::string", "std::unique_ptr", "std::function", "std::mutex", "throw ", "jni.h", "whale_hotpath")) {
            assertFalse("内核不得使用 $banned", kernel.contains(banned))
        }
        assertFalse(Regex("\\bnew\\b").containsMatchIn(kernel))
        assertTrue("前后多看的长度两边一致", kernel.contains("kMargin = ${UvbBlend.MARGIN};"))
        val bridge = code("src/main/cpp/whale_audio_hotpath_jni.cpp")
        assertTrue(bridge.contains("#include \"whale_uvb_blend.hpp\""))
        val externals = Regex("external fun (\\w+)\\(").findAll(code("src/main/java/com/rvc/app/nativeengine/UvbBlend.kt")).map { it.groupValues[1] }.toList()
        assertEquals(listOf("nativeMemoryFloats", "nativeBlend"), externals)
        assertEquals(externals, Regex("Java_com_rvc_app_nativeengine_UvbKernel_(\\w+)\\(").findAll(bridge).map { it.groupValues[1] }.toList())
    }
}
