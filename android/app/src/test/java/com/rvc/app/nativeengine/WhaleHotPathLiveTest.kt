/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.RvcResampler
import com.rvc.app.audio.AcousticTuning
import com.rvc.app.nativeengine.HotPathSignals.assertSameBits
import com.rvc.app.nativeengine.HotPathSignals.noise
import com.rvc.app.nativeengine.HotPathSignals.voice
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * T-122：接线之后的实时链路。同一组类在「全走 C++ / 全走 Kotlin / 逐块切换 / 被 C++ 拒绝」四种情形下必须给出同样的声音。
 * 用完把开关拨回关：同一个 JVM 里的其余单测仍只跑 Kotlin 参考实现。
 */
class WhaleHotPathLiveTest {
    private enum class Route { KOTLIN, CPP, ALTERNATING }

    private val xf = NativeRvcEngine.XF
    private val block = 14_400
    private val frames = RmsEnvelopeMix.frames(block)
    private val fadeIn = NativeSola.equalGainIn(xf)
    private val input = noise(block, 5L, 0.2f)

    /** 40 kHz 角色连续 8 次推理的输出：每次 14,000 个样本，相邻两次重叠并带一点漂移，SOLA 要真的去找位移。 */
    private val outputs = voice(140_000, 140.0, 3L).let { stream ->
        val drift = intArrayOf(0, 30, 250, 0, 120, 300, 10, 77)
        List(drift.size) { k -> stream.copyOfRange(k * 12_000 + drift[k], k * 12_000 + drift[k] + 14_000) }
    }

    @Before fun attachNative() {
        WhaleHotPath.prepare { HostNativeBuild.load() }
        WhaleHotPath.enabled = true
        assertTrue(WhaleHotPath.verdict(), WhaleHotPath.active)
    }

    @After fun backToKotlin() {
        WhaleHotPath.enabled = false
    }

    /** 与引擎 emit 同一条链：重采样 → 拼接 → 音量包络；跨块状态全在被测的类里。 */
    private inner class Chain(private val sola: Boolean, private val smooth: Boolean) {
        private val resampler = FloatResampler()
        private val splicer = NativeSola(reuseBuffers = true)
        private val smoothed = SmoothedEnvelopeGain(maxFrames = frames)
        private val inputEnvelope = FloatArray(frames)
        private val outputEnvelope = FloatArray(frames)
        private val gains = FloatArray(frames)
        private val rates = FloatArray(frames) { 0.35f }
        private var tail: FloatArray? = null

        fun next(y: FloatArray): FloatArray {
            val y48 = resampler.process(y, 40_000)
            val fit = if (y48.size == block + xf) y48 else y48.copyOf(block + xf)
            val before = tail
            val spliced = when {
                sola -> splicer.splice(before, fit, block)
                before == null -> splicer.passthrough(fit, block)
                else -> splicer.fixedFade(before, fit, block, fadeIn)
            }
            tail = spliced.nextTail
            RmsEnvelopeMix.envelopeInto(input, 0, block, inputEnvelope)
            if (smooth) {
                smoothed.apply(spliced.pcm, inputEnvelope, rates)
            } else {
                RmsEnvelopeMix.applyWith(spliced.pcm, inputEnvelope, 0.35f, outputEnvelope, gains)
            }
            return spliced.pcm
        }
    }

    private fun render(route: Route, sola: Boolean, smooth: Boolean): List<FloatArray> {
        val chain = Chain(sola, smooth)
        return outputs.mapIndexed { k, y ->
            WhaleHotPath.enabled = route == Route.CPP || (route == Route.ALTERNATING && k % 2 == 1)
            chain.next(y).copyOf()
        }
    }

    @Test fun theShippedKernelsPassTheirSelfCheckBitForBit() {
        assertEquals("C++（自检逐位一致）", WhaleHotPath.verdict())
    }

    @Test fun theLiveChainSoundsTheSameOnCppOnKotlinAndWhenSwitchedEveryBlock() {
        for (sola in listOf(true, false)) {
            for (smooth in listOf(false, true)) {
                val name = "SOLA=$sola 平滑增益=$smooth"
                val handled = WhaleHotPath.handledCalls
                val rejected = WhaleHotPath.rejectedCalls
                val kotlin = render(Route.KOTLIN, sola, smooth)
                assertEquals("$name：关掉后一次都不跨 JNI", handled, WhaleHotPath.handledCalls)
                val cpp = render(Route.CPP, sola, smooth)
                // 每块 5 次：重采样、拼接、输入包络、输出包络、逐样本增益；第一块没有上一块，不拼接。
                assertEquals("$name：全部由 C++ 处理", handled + 5 * outputs.size - 1, WhaleHotPath.handledCalls)
                assertEquals("$name：没有一次被拒", rejected, WhaleHotPath.rejectedCalls)
                val mixed = render(Route.ALTERNATING, sola, smooth)
                for (k in outputs.indices) {
                    if (smooth) {
                        // dB 斜坡允许末位差异，其余各级逐位一致。
                        assertArrayEquals("$name 第 $k 块", kotlin[k], cpp[k], 1e-6f)
                        assertArrayEquals("$name 逐块切换 第 $k 块", kotlin[k], mixed[k], 1e-6f)
                    } else {
                        assertSameBits("$name 第 $k 块", kotlin[k], cpp[k])
                        assertSameBits("$name 逐块切换 第 $k 块", kotlin[k], mixed[k])
                    }
                }
            }
        }
    }

    @Test fun aRejectedBlockIsRecomputedByKotlinWithoutLosingASample() {
        // 淡化比原生侧的栈上窗口还长、倍率超出原生侧范围：C++ 都会拒绝，Kotlin 照算。
        val overlap = 4_200
        val hop = 1_920
        val stream = noise(40_000, 9L)
        fun render(native: Boolean): List<FloatArray> {
            WhaleHotPath.enabled = native
            val splicer = NativeSola(fadeSamples = overlap, searchSamples = 0, overlap = overlap, reuseBuffers = true)
            var tail: FloatArray? = null
            val spliced = List(4) { k ->
                val result = splicer.splice(tail, stream.copyOfRange(k * hop, k * hop + hop + overlap), hop)
                tail = result.nextTail
                result.pcm.copyOf()
            }
            val resampler = RvcResampler.Core()
            val out = FloatArray(300)
            val resampled = List(3) { k ->
                out.copyOf(resampler.processInto(stream.copyOfRange(k * 13_000, (k + 1) * 13_000), 13_000, 48_000 * 65, out, true))
            }
            return spliced + resampled
        }
        val expected = render(native = false)
        val rejected = WhaleHotPath.rejectedCalls
        val actual = render(native = true)
        assertEquals("3 次拼接 + 3 次重采样被拒", rejected + 6, WhaleHotPath.rejectedCalls)
        assertTrue("被拒不是出错，C++ 继续可用", WhaleHotPath.active)
        for (k in expected.indices) assertSameBits("第 $k 段", expected[k], actual[k])
    }

    @Test fun theEngineResamplerReusesOneBufferPerLength() {
        val resampler = FloatResampler()
        val reference = RvcResampler.Core().apply { allowNative = false }
        val expected = FloatArray(reference.maxOutputFor(14_000, 40_000))
        var last: FloatArray? = null
        for ((k, y) in outputs.withIndex()) {
            val count = reference.processInto(y, y.size, 40_000, expected, RvcResampler.cubicEnabled)
            val got = resampler.process(y, 40_000)
            assertSameBits("第 $k 块", expected.copyOf(count), got)
            if (k >= 2) assertSame("第 $k 块长度没变，不再分配", last, got)
            last = got
        }
    }

    /** 稳态每块只剩一个 [NativeSola.Spliced] 小对象；最短的数组（30 帧包络）也有 136 字节，漏掉任何一个都会超线。 */
    @Test fun steadyStateAllocatesNoArraysOnEitherPath() {
        repeat(30) { allocatedBytes() }
        for (native in listOf(true, false)) {
            WhaleHotPath.enabled = native
            for (sola in listOf(true, false)) {
                for (smooth in listOf(false, true)) {
                    val chain = Chain(sola, smooth)
                    for (y in outputs) chain.next(y)
                    val before = allocatedBytes()
                    repeat(40) { chain.next(outputs[it % outputs.size]) }
                    val perBlock = (allocatedBytes() - before) / 40
                    assertTrue("C++=$native SOLA=$sola 平滑增益=$smooth：每块分配 $perBlock 字节", perBlock < 100)
                }
            }
        }
    }

    /** 不做快慢断言（共享 runner 抖动大），只把标准档一块的主机实测写进 CI 日志，供审查对照。 */
    @Test fun hostTimingsAreLoggedForTheReviewer() {
        class Stage(val name: String, val run: (Int) -> Unit)
        val y48 = List(outputs.size) { k -> voice(block + xf, 140.0, k + 1L) }
        val tail = y48[0].copyOfRange(block, block + xf)
        val out = FloatArray(block)
        val envelope = FloatArray(frames)
        val gains = FloatArray(frames)
        val scratch = FloatArray(frames)
        val rates = FloatArray(frames) { 0.35f }
        val resampler = FloatResampler()
        val splicer = NativeSola(reuseBuffers = true).also { it.prime(y48[0]) }
        val smoothed = SmoothedEnvelopeGain(maxFrames = frames)
        RmsEnvelopeMix.envelopeInto(input, 0, block, envelope)
        val stages = listOf(
            Stage("重采样 40k→48k") { k -> resampler.process(outputs[k % outputs.size], 40_000) },
            Stage("SOLA 搜索+拼接") { k -> splicer.splice(tail, y48[k % y48.size], block) },
            Stage("固定淡化") { k -> splicer.fixedFade(tail, y48[k % y48.size], block, fadeIn) },
            Stage("音量包络") { RmsEnvelopeMix.envelopeInto(input, 0, block, scratch) },
            Stage("包络+帧增益") { RmsEnvelopeMix.applyWith(input.copyInto(out), envelope, 0.35f, scratch, gains) },
            Stage("包络+dB 平滑增益") { smoothed.apply(input.copyInto(out), envelope, rates) },
        )
        for (stage in stages) {
            val (kotlin, cpp) = listOf(false, true).map { native ->
                WhaleHotPath.enabled = native
                val micros = DoubleArray(300) { k ->
                    val start = System.nanoTime()
                    stage.run(k)
                    (System.nanoTime() - start) / 1e3
                }
                micros.sliceArray(150 until 300).sorted()[75]
            }
            HostNativeBuild.note("[T-122] 主机实测 ${stage.name}：Kotlin/HotSpot %.1f µs → C++ %.1f µs".format(kotlin, cpp))
            assertTrue(kotlin > 0 && cpp > 0)
        }
    }

    @Test fun theInjectionStreamStaysOnKotlin() {
        val before = WhaleHotPath.handledCalls + WhaleHotPath.rejectedCalls
        assertTrue(RvcResampler.Stream().process(noise(4_800, 2L), 40_000).isNotEmpty())
        assertEquals("硬实时的注入口不跨 JNI", before, WhaleHotPath.handledCalls + WhaleHotPath.rejectedCalls)
    }

    @Test fun onlyEngineWorkersUseTheKernelsAndLoadingHappensAtEngineStart() {
        val main = HostNativeBuild.appFile("src/main/java/com/rvc/app")
        val sources = main.walkTopDown().filter { it.extension == "kt" }
            .associate { it.relativeTo(main).invariantSeparatorsPath to it.readText().replace("\r\n", "\n") }
        val audio = sources.filterValues { Regex("WhaleHotPath\\.(resample|solaSplice|fixedFade|frameRms|frameGains|decibelRamp)\\(").containsMatchIn(it) }
        assertEquals(setOf("RvcResampler.kt", "nativeengine/LiveVoiceParams.kt", "nativeengine/NativeSola.kt"), audio.keys)
        assertEquals("只在一处加载", listOf("nativeengine/NativeRvcEngine.kt"), sources.filterValues { it.contains("WhaleHotPath.prepare(") }.keys.toList())
        val start = sources.getValue("nativeengine/NativeRvcEngine.kt").substringAfter("    fun start() {").substringBefore("    private fun startEngine() {")
        assertTrue("建会话之前就绪", start.indexOf("WhaleHotPath.prepare()") in 0 until start.indexOf("startEngine()"))
        val emit = sources.getValue("nativeengine/NativeRvcEngine.kt").substringAfter("    private fun emit(").substringBefore("\n    }\n")
        assertTrue(emit.contains("System.arraycopy(y48, cutSamples, cutBuf, 0, kept)"))
        assertFalse("高级档裁掉开头也写进复用缓冲，不逐块新建", emit.contains("copyOf"))
        val stream = sources.getValue("RvcResampler.kt").substringAfter("class Stream {").substringBefore("class Core {")
        assertTrue("注入口固定走 Kotlin", stream.contains("private val core = Core().apply { allowNative = false }"))
    }

    @Test fun theComparisonSwitchIsDeveloperOnlyDefaultsToCppAndSurvivesARestart() {
        fun source(rel: String) = HostNativeBuild.appFile("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")
        assertEquals("acoustic_native_hotpath", AcousticTuning.KEY_NATIVE_HOTPATH)
        val restore = source("RvcViewModel.kt").substringAfter("private fun restoreAcousticTuning() {").substringBefore("\n    }\n")
        assertTrue(
            restore.contains(
                "com.rvc.app.nativeengine.WhaleHotPath.enabled =\n            core.prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_NATIVE_HOTPATH, true)",
            ),
        )
        val settings = source("GlassSettingsScreen.kt")
        assertTrue("开关只在开发者选项", settings.substringAfter("if (developerUnlocked)").contains("AcousticTuningSwitches()"))
        val row = settings.substringAfter("private fun AcousticTuningSwitches() {").substringAfter("title = \"逐样本计算交给 C++（T-122）\"").substringBefore("SettingsSwitchRow(")
        assertTrue("C++ 没能启用时如实说", row.contains("WhaleHotPath.unavailable -> \"C++ 在这台手机上没能启用"))
        assertTrue("当场生效", row.contains("WhaleHotPath.enabled = on"))
        assertTrue("记住选择", row.contains("putBoolean(com.rvc.app.audio.AcousticTuning.KEY_NATIVE_HOTPATH, on).apply()"))
        assertEquals("界面上只有这一个开关", 1, Regex("WhaleHotPath\\.enabled = on").findAll(settings).count())
    }

    /** 本线程至今分配的字节数。android.jar 里没有 java.lang.management，单测只能反射取。 */
    private fun allocatedBytes(): Long = allocated.invoke(threads) as Long

    private val threads: Any? = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
    private val allocated = Class.forName("com.sun.management.ThreadMXBean").getMethod("getCurrentThreadAllocatedBytes")
}
