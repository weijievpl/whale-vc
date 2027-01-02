/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.DenoiseLevel.AI
import com.rvc.app.DenoiseLevel.LIGHT
import com.rvc.app.DenoiseLevel.OFF
import com.rvc.app.nativeengine.GtcrnFrameModel
import com.rvc.app.nativeengine.GtcrnStream
import com.rvc.app.nativeengine.HotPathSignals
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 只会推迟、乘个倍数的假降噪器；攒够 [frame] 个样本才出声，叫到第 [breaksAt] 次时照 [how] 出毛病。 */
internal class FakeDenoiser(
    latency: Int,
    private val frame: Int = 1,
    private val gain: Float = 1f,
    private val breaksAt: Int = Int.MAX_VALUE,
    private val how: (FloatArray) -> Int = { -1 },
) : LateDenoiser(latency) {
    private val waiting = ArrayDeque<Float>(List(latency) { 0f })
    private var held = 0
    private var calls = 0
    var closed = 0
        private set

    override fun step(input: FloatArray, output: FloatArray): Int {
        check(closed == 0) { "关掉了还在用" }
        if (++calls >= breaksAt) return how(output)
        for (v in input) waiting.addLast(v * gain)
        held += input.size
        val out = held / frame * frame
        held -= out
        for (i in 0 until out) output[i] = waiting.removeFirst()
        return out
    }

    override fun close() {
        closed++
    }
}

/** T-238：离线变声一段一段过降噪。一个样本不多、一个不少、都在原来的时刻；坏了换低一档，接得上。 */
class StreamDenoiserTest {
    private val opened = ArrayList<FakeDenoiser>()
    private var longest = 0

    /** 把 [take] 按 [chunk] 一段段送进去，收回来的和最后用的那一档。 */
    private fun run(take: FloatArray, level: DenoiseLevel, chunk: Int = 4_096, open: (DenoiseLevel) -> LateDenoiser?): Pair<FloatArray, DenoiseLevel> {
        val made = ArrayList<Float>(take.size)
        val stage = StreamDenoiser(level, { at -> open(at)?.also { if (it is FakeDenoiser) opened += it } }) { pcm, n ->
            longest = maxOf(longest, n)
            for (i in 0 until n) made += pcm[i]
            // 机架会就地改这块缓冲，改了不能影响后面。
            pcm.fill(9f)
        }
        stage.use {
            for (from in take.indices step chunk) {
                val part = take.copyOfRange(from, minOf(from + chunk, take.size))
                it.push(part, part.size)
            }
            it.finish()
        }
        return made.toFloatArray() to stage.used
    }

    private fun scaled(take: FloatArray, gain: Float) = FloatArray(take.size) { take[it] * gain }

    @Test fun everySampleComesOutOnceAndOnTime() {
        for (size in listOf(0, 1, 959, 960, 961, 9_999)) for ((late, frame) in listOf(960 to 480, 1_581 to 1, 960 to 700, 0 to 1)) for (chunk in listOf(1, 441, 4_096)) {
            val take = HotPathSignals.noise(size, 3)
            val (made, used) = run(take, AI, chunk) { FakeDenoiser(late, frame, 0.5f) }
            assertArrayEquals("长 $size 晚 $late 每帧 $frame 每次送 $chunk", scaled(take, 0.5f), made, 0f)
            assertEquals(AI, used)
        }
        assertTrue("前级机架一次最多收 4096 个：$longest", longest <= 4_096)
        assertTrue("用完都关，只关一次", opened.all { it.closed == 1 })
    }

    /** 真的 AI 降噪外壳（网络换成原样放行的）：真实的延迟去得正好，最后一个字也在。 */
    @Test fun theRealAiShellLinesUpToTheLastSample() {
        fun open() = object : LateDenoiser(GtcrnStream.LATENCY_SAMPLES) {
            private val stream = GtcrnStream(object : GtcrnFrameModel {
                override fun enhance(noisy: FloatArray, enhanced: FloatArray) {
                    noisy.copyInto(enhanced)
                }

                override fun reset() = Unit
            })
            override fun step(input: FloatArray, output: FloatArray): Int = input.size.also { stream.process(input, output, it) }
            override fun close() = Unit
        }
        val take = HotPathSignals.voice(30_011, 140.0, 7L)
        val (made, used) = run(take, AI) { open() }
        assertEquals(AI, used)
        assertEquals(take.size, made.size)
        for (i in take.indices) assertTrue("第 $i 个样本差 ${made[i] - take[i]}", abs(made[i] - take[i]) < 1e-5f)
        assertArrayEquals("每次都是新开的，再来一遍一模一样", made, run(take, AI) { open() }.first, 0f)
    }

    @Test fun offTouchesNothingAndOpensNothing() {
        val take = HotPathSignals.noise(10_000, 5)
        val (made, used) = run(take, OFF) { error("不降噪就不该去开") }
        assertArrayEquals(take, made, 0f)
        assertEquals(OFF, used)
    }

    /** 没有模型、库加载不了、建不起来：AI → 轻度 → 不降噪，一档一档往下。 */
    @Test fun whatCannotBeOpenedFallsToTheNextLevel() {
        val take = HotPathSignals.noise(5_000, 7)
        val fails = listOf<() -> LateDenoiser?>({ null }, { throw UnsatisfiedLinkError("没有这个库") }, { throw IllegalStateException("模型坏了") })
        for (fail in fails) {
            val asked = ArrayList<DenoiseLevel>()
            val (light, used) = run(take, AI) { asked += it; if (it == LIGHT) FakeDenoiser(960, 480, 0.5f) else fail() }
            assertEquals(listOf(AI, LIGHT) to LIGHT, asked to used)
            assertArrayEquals(scaled(take, 0.5f), light, 0f)
            asked.clear()
            val (raw, none) = run(take, AI) { asked += it; fail() }
            assertEquals(listOf(AI, LIGHT) to OFF, asked to none)
            assertArrayEquals("都不行就原样", take, raw, 0f)
            asked.clear()
            assertEquals("要轻度的不会去开 AI", OFF, run(take, LIGHT) { asked += it; fail() }.second)
            assertEquals(listOf(LIGHT), asked)
        }
    }

    /** 半路出毛病，不管是哪一种、坏在中间还是收尾的时候：前面算好的留着，从没交出去的第一个样本接着算。 */
    @Test fun aDenoiserThatBreaksHalfwayIsReplacedWithoutAGap() {
        val take = HotPathSignals.noise(9_999, 9)
        val troubles = mapOf<String, (FloatArray) -> Int>(
            "报负数" to { -1 }, "抛异常" to { error("推理出错") }, "算出坏数" to { it.fill(Float.NaN); 960 }, "不出声" to { 0 }, "说写了装不下的那么多" to { it.size + 1 },
        )
        for ((name, how) in troubles) for (breaksAt in listOf(1, 2, 5, 11, 12)) {
            opened.clear()
            val what = "$name，第 $breaksAt 次"
            val (made, used) = run(take, AI) { if (it == AI) FakeDenoiser(1_581, 1, 0.25f, breaksAt, how) else FakeDenoiser(960, 480, 0.5f) }
            assertEquals(what, take.size to LIGHT, made.size to used)
            val cut = ((breaksAt - 1) * 960 - 1_581).coerceIn(0, take.size)
            for (i in take.indices) assertEquals("$what，第 $i 个", take[i] * if (i < cut) 0.25f else 0.5f, made[i], 0f)
            assertEquals("$what：坏的那份也关了", listOf(1, 1), opened.map { it.closed })
        }
    }

    @Test fun whenBothBreakTheRestIsLeftAsItWas() {
        val take = HotPathSignals.noise(9_999, 11)
        for (chunk in listOf(441, 4_096)) {
            val (made, used) = run(take, AI, chunk) { if (it == AI) FakeDenoiser(0, 1, 0.25f, breaksAt = 3) else FakeDenoiser(0, 1, 0.5f, breaksAt = 4) }
            assertEquals(OFF, used)
            val (ai, light) = 2 * 960 to (2 + 3) * 960
            assertArrayEquals(FloatArray(take.size) { take[it] * if (it < ai) 0.25f else if (it < light) 0.5f else 1f }, made, 0f)
        }
    }

    /** 后面那一段叫停了，不是降噪坏了：原样往外抛，不换档；关掉的时候把降噪也关了。 */
    @Test fun aStopFurtherDownIsNotMistakenForABrokenDenoiser() {
        val stage = StreamDenoiser(AI, { FakeDenoiser(960, 480).also { opened += it } }) { _, _ -> throw OfflineAudioConverter.Cancelled() }
        val take = HotPathSignals.noise(4_000, 13)
        assertThrows(OfflineAudioConverter.Cancelled::class.java) { stage.push(take, take.size) }
        assertEquals(1 to AI, opened.size to stage.used)
        assertEquals(0, opened[0].closed)
        stage.close()
        stage.close()
        assertEquals("关两次也只放一次", 1, opened[0].closed)
    }
}
