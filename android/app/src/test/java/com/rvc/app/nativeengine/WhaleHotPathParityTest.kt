/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.RvcResampler
import com.rvc.app.nativeengine.HotPathSignals.assertSameBits
import com.rvc.app.nativeengine.HotPathSignals.noise
import com.rvc.app.nativeengine.HotPathSignals.voice
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * T-122：C++ 热路径与 Kotlin 参考实现逐样本对照。被测的是出货的同一份源码（见 [HostNativeBuild]），经真实 JNI 桥调用。
 * 除 dB 斜坡允许 2 ulp 外，一律要求逐位一致。
 */
class WhaleHotPathParityTest {
    private val xf = NativeRvcEngine.XF
    private val frame = RmsEnvelopeMix.FRAME

    @Before fun loadNative() {
        HostNativeBuild.load()
        assertFalse("对照的一方必须是 Kotlin，不能两边都是 C++", WhaleHotPath.active)
    }

    /** 与 [RvcResampler.Core] 相同的跨块状态，只把每块的插值交给 C++。 */
    private class CppResampler {
        private val history = FloatArray(3)
        private val position = DoubleArray(1)
        private var blockStart = 0L
        private var primed = false

        fun process(source: FloatArray, rate: Int, cubic: Boolean, out: FloatArray): Int {
            if (!primed) {
                history.fill(source[0])
                primed = true
            }
            val count = WhaleHotPath.nativeResample(
                source, source.size, history, rate.toDouble() / 48_000, position, blockStart - 3, cubic, out,
            )
            val joined = history + source
            joined.copyInto(history, 0, joined.size - 3, joined.size)
            blockStart += source.size
            return count
        }
    }

    /** 与 [NativeSola] 相同的跨块状态，只把「搜索 + 拼接」交给 C++。 */
    private class CppSplicer(private val fade: Int, private val search: Int) {
        private val gainIn = FloatArray(fade) { (0.5 - 0.5 * cos(PI * (it + 0.5) / fade)).toFloat() }
        private val powerIn = FloatArray(fade) { (sin(0.5 * PI * (it + 0.5) / fade)).toFloat() }
        private val powerOut = FloatArray(fade) { (cos(0.5 * PI * (it + 0.5) / fade)).toFloat() }
        private var previous: FloatArray? = null
        var shift = 0
            private set

        fun splice(y: FloatArray, block: Int, adaptive: Boolean): FloatArray {
            val out = FloatArray(block)
            val prior = previous
            if (prior == null) {
                y.copyInto(out, 0, 0, block)
            } else {
                shift = WhaleHotPath.nativeSolaSplice(
                    prior, block + shift, y, out, gainIn, powerIn, powerOut, block, search / 2, adaptive,
                )
                assertTrue("C++ 拒绝了合法输入", shift != WhaleHotPath.REJECTED)
            }
            previous = y.copyOf()
            return out
        }
    }

    private fun compareSola(what: String, blocks: List<FloatArray>, block: Int, adaptive: Boolean, reference: NativeSola = NativeSola()) {
        val cpp = CppSplicer(reference.fadeSamples, reference.searchSamples)
        for ((k, y) in blocks.withIndex()) {
            val expected = reference.splice(y, block, adaptive)
            val actual = cpp.splice(y, block, adaptive)
            assertEquals("$what 第 $k 块位移", expected.shift, cpp.shift)
            assertSameBits("$what 第 $k 块", expected.pcm, actual)
        }
    }

    @Test fun resamplerMatchesKotlinBitForBitAcrossRatesKernelsAndBlockSizes() {
        val sizes = intArrayOf(14_000, 480, 1, 2, 3, 333, 960, 25, 11_200)
        // 每 97 个样本插一个异常值：C++ 四个点一组算，这样 7 种异常值会落遍四路、落遍窗口的四个位置。
        val odd = floatArrayOf(0f, -0f, 1e-42f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.MAX_VALUE)
        for (rate in listOf(40_000, 32_000, 44_100, 24_000, 16_000, 96_000)) {
            val clean = voice(90_000, 210.0, rate.toLong())
            val dirty = FloatArray(clean.size) { if (it % 97 == 50) odd[it / 97 % odd.size] else clean[it] }
            for ((stream, cubic) in listOf(clean to true, clean to false, dirty to true, dirty to false)) {
                val kotlin = RvcResampler.Core()
                val cpp = CppResampler()
                var at = 0
                var k = 0
                while (at < stream.size) {
                    val n = minOf(sizes[k % sizes.size], stream.size - at)
                    val block = stream.copyOfRange(at, at + n)
                    val a = FloatArray(kotlin.maxOutputFor(n, rate))
                    val b = FloatArray(a.size)
                    val expected = kotlin.processInto(block, n, rate, a, cubic)
                    assertEquals("rate=$rate cubic=$cubic 第 $k 块样本数", expected, cpp.process(block, rate, cubic, b))
                    assertSameBits("rate=$rate cubic=$cubic 第 $k 块", a, b)
                    at += n
                    k++
                }
            }
        }
    }

    @Test fun resamplerTruncatesAndKeepsTheTimelineExactlyLikeKotlin() {
        val kotlin = RvcResampler.Core()
        val cpp = CppResampler()
        val stream = noise(9_600, 21L)
        for (k in 0 until 10) {
            val block = stream.copyOfRange(k * 960, (k + 1) * 960)
            val cap = if (k % 2 == 0) 100 else 1_160
            val a = FloatArray(cap)
            val b = FloatArray(cap)
            assertEquals("第 $k 块", kotlin.processInto(block, 960, 40_000, a, true), cpp.process(block, 40_000, true, b))
            assertSameBits("第 $k 块", a, b)
        }
    }

    @Test fun solaPicksTheSameShiftAndWritesTheSameBitsForEveryTier() {
        val drift = intArrayOf(0, 37, -120, 408, -408, 260, -3, 77, -333, 1)
        for (block in listOf(12_000, 14_400, 24_000, 1_920)) {
            val streams = listOf(
                "噪声" to noise(300_000, 7L),
                "低沉男声" to voice(300_000, 62.0, 3L),
                "女声" to voice(300_000, 233.0, 5L),
            )
            for ((name, stream) in streams) {
                for (adaptive in listOf(true, false)) {
                    var at = 2_000
                    val blocks = List(10) { k ->
                        stream.copyOfRange(at, at + block + xf).also { at += block + drift[k] }
                    }
                    compareSola("$name block=$block adaptive=$adaptive", blocks, block, adaptive)
                }
            }
        }
        val old = noise(60_000, 9L)
        compareSola(
            "旧参数", List(8) { old.copyOfRange(it * 5_000, it * 5_000 + 1_920 + xf) }, 1_920, true,
            NativeSola(fadeSamples = 1920, searchSamples = 480),
        )
    }

    /** 静音、直流、能量门限附近、非规格化数、NaN / 无穷大：两边走同一条分支，结果逐位相同。 */
    @Test fun solaMatchesKotlinOnSilenceThresholdEnergyAndNonFiniteInput() {
        val block = 1_920
        val n = block + xf
        fun poisoned(value: Float) = noise(n, 31L).also { y -> for (i in 500 until n step 977) y[i] = value }
        val blocks = listOf(
            FloatArray(n), noise(n, 1L), FloatArray(n), FloatArray(n) { 0.25f }, FloatArray(n) { 0.25f },
            noise(n, 2L, 3.9e-8f), noise(n, 3L, 4.35e-8f), noise(n, 4L, 4.8e-8f), FloatArray(n) { 1e-42f },
            noise(n, 5L), poisoned(Float.NaN), noise(n, 6L), poisoned(Float.POSITIVE_INFINITY), noise(n, 8L), noise(n, 9L),
        )
        for (adaptive in listOf(true, false)) compareSola("退化输入 adaptive=$adaptive", blocks, block, adaptive)
    }

    /** 本块比上一块的延续晚或早几毫秒：两边都要找到那个位移，并且接出来的就是原来那段声音。 */
    @Test fun aBlockThatIsLateOrEarlyContinuesTheStreamOnBothSides() {
        val stream = noise(40_000, 13L)
        for (block in listOf(1_920, 12_000)) {
            for (late in listOf(200, 408, 9, -9, -200, -408)) {
                val y1 = stream.copyOfRange(0, block + xf)
                val y2 = stream.copyOfRange(block + late, block + late + block + xf)
                val kotlin = NativeSola().also { it.prime(y1) }
                val cpp = CppSplicer(kotlin.fadeSamples, kotlin.searchSamples).also { it.splice(y1, block, true) }
                val expected = kotlin.splice(y2, block)
                val actual = cpp.splice(y2, block, true)
                assertEquals("block=$block late=$late", -late, cpp.shift)
                assertEquals("block=$block late=$late", -late, expected.shift)
                assertSameBits("block=$block late=$late", expected.pcm, actual)
                for (i in 0 until block) assertEquals("block=$block late=$late i=$i", stream[block + i], actual[i], 1e-6f)
            }
        }
    }

    @Test fun fixedFadeMatchesKotlinBitForBit() {
        val fadeIn = FloatArray(xf) { (0.5 - 0.5 * cos(PI * (it + 0.5) / xf)).toFloat() }
        val powerIn = FloatArray(xf) { (sin(0.5 * PI * (it + 0.5) / xf)).toFloat() }
        val powerOut = FloatArray(xf) { (cos(0.5 * PI * (it + 0.5) / xf)).toFloat() }
        val sola = NativeSola()
        for (block in listOf(1_920, 12_000, 14_400, 24_000)) {
            val pairs = listOf(
                noise(xf, 11L) to noise(block + xf, 29L),
                voice(xf, 180.0, 1L) to voice(block + xf, 180.0, 2L),
                FloatArray(xf) to noise(block + xf, 4L),
                FloatArray(xf) { 0.5f } to FloatArray(block + xf) { 0.5f },
            )
            for ((k, pair) in pairs.withIndex()) {
                for (adaptive in listOf(true, false)) {
                    val (tail, y) = pair
                    val out = FloatArray(block)
                    assertEquals(0, WhaleHotPath.nativeFixedFade(tail, y, out, fadeIn, powerIn, powerOut, block, adaptive))
                    assertSameBits("block=$block 组 $k adaptive=$adaptive", sola.fixedFade(tail, y, block, fadeIn, adaptive).pcm, out)
                }
            }
        }
    }

    @Test fun envelopeAndFrameGainsMatchKotlinBitForBit() {
        for (length in listOf(14_400, 12_000, 24_000, 480, 479, 1_000, 1)) {
            val frames = RmsEnvelopeMix.frames(length)
            val input = voice(length, 130.0, 3L)
            val inEnv = RmsEnvelopeMix.envelope(input, 0, length)
            val cppEnv = FloatArray(frames)
            assertEquals(0, WhaleHotPath.nativeFrameRms(input, 0, length, frame, cppEnv))
            assertSameBits("包络 length=$length", inEnv, cppEnv)
            for (rate in listOf(0f, 0.25f, 0.6f, 0.95f)) {
                val expected = noise(length, 11L, 0.3f)
                val actual = expected.copyOf()
                RmsEnvelopeMix.applyWith(expected, inEnv, rate, FloatArray(frames), FloatArray(frames))
                val outEnv = FloatArray(frames)
                val gains = FloatArray(frames)
                assertEquals(0, WhaleHotPath.nativeFrameRms(actual, 0, length, frame, outEnv))
                val n = RmsEnvelopeMix.gainsInto(inEnv, outEnv, rate, gains)
                assertEquals(0, WhaleHotPath.nativeFrameGains(actual, gains, n, frame))
                assertSameBits("增益 length=$length rate=$rate", expected, actual)
            }
        }
        // 输入包络取自 win48 中段（A4 对齐），偏移不是 0。
        val win = noise(NativeRvcEngine.WIN48, 5L)
        val offset = 12_345
        val env = FloatArray(30)
        assertEquals(0, WhaleHotPath.nativeFrameRms(win, offset, 14_400, frame, env))
        assertSameBits("带偏移的包络", RmsEnvelopeMix.envelope(win, offset, 14_400), env)
        // 输入包络比输出短：最后一个增益一直用到块尾。
        val short = floatArrayOf(0.5f, 1.5f)
        val ones = FloatArray(5 * frame) { 1f }
        assertEquals(0, WhaleHotPath.nativeFrameGains(ones, short, 2, frame))
        assertEquals(0.5f, ones[0], 0f)
        assertEquals(1.5f, ones[ones.size - 1], 0f)
    }

    @Test fun decibelRampStaysWithinTwoUlpOfTheKotlinFormula() {
        // 与 SmoothedEnvelopeGain 同样的约束：−6..+3 dB、每帧最多变 0.5 dB；末尾 16 帧走回 0 dB 并停住。
        val steps = noise(400, 17L, SmoothedEnvelopeGain.MAX_STEP_DB)
        val db = FloatArray(steps.size)
        var walk = 0f
        for (f in db.indices) {
            walk = if (f < db.size - 16) {
                (walk + steps[f]).coerceIn(SmoothedEnvelopeGain.MIN_DB, SmoothedEnvelopeGain.MAX_DB)
            } else {
                walk - walk.coerceIn(-SmoothedEnvelopeGain.MAX_STEP_DB, SmoothedEnvelopeGain.MAX_STEP_DB)
            }
            db[f] = walk
        }
        assertEquals("末两帧停在 0 dB", 0f, abs(db[db.size - 2]) + abs(db[db.size - 1]), 0f)
        val length = db.size * frame - 100 // 末帧不满
        val actual = FloatArray(length) { 1f }
        assertEquals(0, WhaleHotPath.nativeDecibelRamp(actual, db, db.size, frame, 0f))
        var prev = 0f
        var worst = 0
        for (f in 0 until db.size - 1) {
            for (s in 0 until frame) {
                val t = (s + 1).toFloat() / frame
                val expected = 10f.pow((prev + (db[f] - prev) * t) / 20f)
                worst = maxOf(worst, abs(expected.toRawBits() - actual[f * frame + s].toRawBits()))
            }
            prev = db[f]
        }
        assertTrue("最大偏差 $worst ulp", worst <= 2)
        for (s in (db.size - 1) * frame until length) assertEquals("0 dB → 0 dB 必须原样", 1f, actual[s], 0f)
    }

    @Test fun invalidArgumentsAreRejectedBeforeAnythingIsWritten() {
        val block = 960
        val y = noise(block + xf, 1L)
        val tail = noise(xf, 2L)
        val out = FloatArray(block) { 7f }
        val table = FloatArray(1_584) { 0.5f }
        val wide = FloatArray(xf) { 0.5f }
        val position = DoubleArray(1)
        fun resample(
            sourceLength: Int = 960, history: FloatArray = FloatArray(3), ratio: Double = 40.0 / 48, at: Double = 0.0, base: Long = -3L,
            source: FloatArray = y, to: FloatArray = out,
        ): Int {
            position[0] = at
            return WhaleHotPath.nativeResample(source, sourceLength, history, ratio, position, base, true, to)
        }
        fun splice(
            start: Int = block, current: FloatArray = y, to: FloatArray = out, gain: FloatArray = table, size: Int = block, half: Int = 408,
        ) = WhaleHotPath.nativeSolaSplice(y, start, current, to, gain, table, table, size, half, true)
        val calls = listOf(
            "样本数超过数组" to resample(sourceLength = y.size + 1),
            "样本数为 0" to resample(sourceLength = 0),
            "历史长度不对" to resample(history = FloatArray(2)),
            "倍率为 0" to resample(ratio = 0.0),
            "倍率非数" to resample(ratio = Double.NaN),
            "时间轴非数" to resample(at = Double.NaN),
            "时间轴落后太多" to resample(base = 1L shl 40),
            "输出与输入同一数组" to resample(source = out, to = out),
            "输出为空" to resample(to = FloatArray(0)),
            "上一块不够长" to splice(start = y.size - 1_991),
            "起点为负" to splice(start = -1),
            "本块比淡化加搜索还短" to splice(current = FloatArray(1_991)),
            "本块往后挪就不够播" to splice(size = 1_920, to = FloatArray(1_920), current = FloatArray(2_327)),
            "输出不够长" to splice(to = FloatArray(block - 1)),
            "权重表长度不一致" to splice(gain = FloatArray(1_583)),
            "搜索范围为负" to splice(half = -1),
            "搜索范围超出上一块" to splice(half = 817),
            "块长为 0" to splice(size = 0),
            "输出就是本块" to splice(to = y),
            "固定淡化权重不够长" to WhaleHotPath.nativeFixedFade(tail, y, out, table, wide, wide, block, true),
            "固定淡化本块不够长" to WhaleHotPath.nativeFixedFade(tail, tail, out, wide, wide, wide, block, true),
            "包络越界" to WhaleHotPath.nativeFrameRms(y, y.size - 10, 480, frame, FloatArray(1)),
            "包络偏移为负" to WhaleHotPath.nativeFrameRms(y, -1, 480, frame, FloatArray(1)),
            "包络缓冲长度不对" to WhaleHotPath.nativeFrameRms(y, 0, 960, frame, FloatArray(3)),
            "帧长为 0" to WhaleHotPath.nativeFrameRms(y, 0, 960, 0, FloatArray(2)),
            "增益数超过数组" to WhaleHotPath.nativeFrameGains(out, FloatArray(2), 3, frame),
            "没有增益" to WhaleHotPath.nativeFrameGains(out, FloatArray(2), 0, frame),
            "斜坡帧数不对" to WhaleHotPath.nativeDecibelRamp(out, FloatArray(4), 3, frame, 0f),
        )
        for ((what, result) in calls) assertEquals(what, WhaleHotPath.REJECTED, result)
        assertTrue("被拒绝的调用不写输出", out.all { it == 7f })
        assertSameBits("被拒绝的调用不改输入", noise(block + xf, 1L), y)
        position[0] = 5.0
        WhaleHotPath.nativeResample(y, 0, FloatArray(3), 0.8, position, 0L, true, out)
        assertEquals("被拒绝的调用不动时间轴", 5.0, position[0], 0.0)
    }
}
