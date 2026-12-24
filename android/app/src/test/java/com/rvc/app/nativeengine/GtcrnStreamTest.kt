/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.RNNoiseDenoiser
import com.rvc.app.nativeengine.HotPathSignals.allocatedBytes
import com.rvc.app.nativeengine.HotPathSignals.assertSameBits
import com.rvc.app.nativeengine.HotPathSignals.noise
import com.rvc.app.nativeengine.HotPathSignals.voice
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-130：AI 降噪的 48 kHz 外壳。网络本身跑不到主机上，这里换成「按频点乘固定倍数」的假网络，量外壳自己的对错。 */
class GtcrnStreamTest {
    private val latency = GtcrnStream.LATENCY_SAMPLES

    private class FakeNetwork(gainOf: (Int) -> Float) : GtcrnFrameModel {
        private val gains = FloatArray(514) { gainOf(it / 2) }
        var frames = 0
        var resets = 0
        /** 从第几帧起全部放行；之前按 [gains]。 */
        var openFrom = Int.MAX_VALUE

        override fun enhance(noisy: FloatArray, enhanced: FloatArray) {
            val open = frames++ >= openFrom
            for (i in noisy.indices) enhanced[i] = if (open) noisy[i] else noisy[i] * gains[i]
        }

        override fun reset() { resets++ }
    }

    private fun run(stream: GtcrnStream, input: FloatArray, chunk: Int = 960): FloatArray {
        val output = FloatArray(input.size)
        val block = FloatArray(chunk)
        val result = FloatArray(chunk)
        var at = 0
        while (at < input.size) {
            val n = minOf(chunk, input.size - at)
            input.copyInto(block, 0, at, at + n)
            stream.process(block, result, n)
            result.copyInto(output, at, 0, n)
            at += n
        }
        return output
    }

    private fun tone(hz: Double, n: Int = 48_000, amp: Double = 0.5) = FloatArray(n) { (amp * sin(2 * PI * hz * it / 48_000)).toFloat() }

    private fun db(x: FloatArray, from: Int = x.size / 2): Double {
        var power = 0.0
        for (i in from until x.size) power += x[i].toDouble() * x[i]
        return 10 * log10(power / (x.size - from) + 1e-20)
    }

    private fun late(x: FloatArray) = FloatArray(x.size) { if (it < latency) 0f else x[it - latency] }

    private operator fun FloatArray.minus(other: FloatArray) = FloatArray(size) { this[it] - other[it] }

    @Test fun aVoiceTheNetworkLeavesAloneComesBackUnchangedAndOnTime() {
        val input = voice(48_000, 140.0, 7L)
        val output = run(GtcrnStream(FakeNetwork { 1f }), input)
        val expected = late(input)
        for (i in input.indices) assertTrue("第 $i 个样本差 ${output[i] - expected[i]}", abs(output[i] - expected[i]) < 1e-5f)
    }

    /** 旧写法在这里 1.5–5 kHz 会漏出 +2～+5.6 dB。 */
    @Test fun noiseTheNetworkRemovesDoesNotLeakBackAtAnyFrequency() {
        for (hz in listOf(100, 200, 500, 1000, 1500, 2000, 3000, 3430, 4000, 5000, 6000, 7000, 8000, 10_000)) {
            val input = tone(hz.toDouble())
            val leak = db(run(GtcrnStream(FakeNetwork { 0f }), input)) - db(input)
            assertTrue("$hz Hz 漏回 $leak dB", leak < -60)
        }
        val hiss = noise(48_000, 11L, 0.01f)
        val leak = db(run(GtcrnStream(FakeNetwork { 0f }), hiss)) - db(hiss)
        assertTrue("白噪声漏回 $leak dB", leak < -60)
    }

    /** 高频增益停在 1（正在发齿音）时最吃滤波器：低频噪声照样要减干净，齿音要原样留着。 */
    @Test fun lowNoiseIsStillRemovedWhileASibilantKeepsTheUpperBandOpen() {
        val sibilant = tone(6_000.0, amp = 0.2)
        for (hz in listOf(300, 1000, 2000, 3000)) {
            val rumble = tone(hz.toDouble())
            val both = FloatArray(sibilant.size) { sibilant[it] + rumble[it] }
            val output = run(GtcrnStream(FakeNetwork { bin -> if (bin < 128) 0f else 1f }), both)
            val error = db(output - late(sibilant)) - db(rumble)
            assertTrue("$hz Hz 残留 $error dB", error < -45)
        }
    }

    @Test fun aPartlyReducedBandHasNoImagesAboveIt() {
        val input = tone(3_000.0)
        val output = run(GtcrnStream(FakeNetwork { 0.5f }), input)
        val wanted = late(input).also { for (i in it.indices) it[i] *= 0.5f }
        val error = db(output - wanted) - db(wanted)
        assertTrue("升采样只留下减半的 3 kHz，误差 $error dB", error < -60)
    }

    /** 网络听不到 8 kHz 以上，只能跟着它对齿音频段的判断走：判噪声就收，判人声立刻放。 */
    @Test fun hissAboveTheNetworksReachOpensAndClosesWithItsJudgement() {
        val hiss = noise(48_000, 5L, 0.02f)
        val top = tone(12_000.0, amp = 0.3)
        val input = FloatArray(hiss.size) { hiss[it] + top[it] }
        val network = FakeNetwork { 0f }.apply { openFrom = 30 }
        val output = run(GtcrnStream(network), input)
        // 每帧 768 个样本，第 30 帧的结果从第 24 000 个样本前后开始播；两边各让开一段看稳态。
        val switchAt = 24_000
        var closed = 0.0
        for (i in switchAt - 6_000 until switchAt - 1_000) closed = maxOf(closed, abs(output[i]).toDouble())
        assertTrue("判噪声期间 12 kHz 收住：峰值 $closed", closed < 1e-3)
        val expected = late(input)
        for (i in 40_000 until input.size) assertTrue(abs(output[i] - expected[i]) < 1e-5f)
    }

    @Test fun blockSizesDoNotChangeTheResult() {
        val input = voice(20_000, 210.0, 3L)
        val whole = run(GtcrnStream(FakeNetwork { bin -> bin / 300f }), input)
        for (chunk in listOf(1, 7, 333, 480, 1_000)) {
            assertSameBits("每块 $chunk 个", whole, run(GtcrnStream(FakeNetwork { bin -> bin / 300f }), input, chunk))
        }
    }

    @Test fun resetForgetsThePreviousSession() {
        val network = FakeNetwork { 0.4f }
        val stream = GtcrnStream(network)
        run(stream, voice(7_777, 160.0, 1L))
        stream.reset()
        assertEquals("网络自己的记忆也要清", 1, network.resets)
        val next = voice(9_600, 180.0, 2L)
        assertSameBits("和新建的一份一样", run(GtcrnStream(FakeNetwork { 0.4f }), next), run(stream, next))
    }

    @Test fun aBlockIsProcessedWithoutAllocating() {
        val stream = GtcrnStream(FakeNetwork { 0.5f })
        val input = voice(960, 150.0, 4L)
        val output = FloatArray(960)
        repeat(30) { allocatedBytes() }
        repeat(200) { stream.process(input, output, 960) }
        val before = allocatedBytes()
        val started = System.nanoTime()
        repeat(200) { stream.process(input, output, 960) }
        val microseconds = (System.nanoTime() - started) / 200 / 1_000
        val perBlock = (allocatedBytes() - before) / 200
        HostNativeBuild.note("[T-130] AI 降噪外壳（不含网络）每 20 ms 块 $microseconds µs（CI 主机 JVM）")
        assertTrue("每块分配 $perBlock 字节", perBlock < 16)
    }

    @Test fun aBrokenNetworkIsReportedInsteadOfPlayed() {
        val stream = GtcrnStream(FakeNetwork { Float.NaN })
        assertThrows(IllegalStateException::class.java) { run(stream, voice(4_800, 150.0, 4L)) }
    }

    @Test fun theDelayIsMeasuredNotAssumed() {
        val click = FloatArray(6_000).also { it[1_000] = 1f }
        val output = run(GtcrnStream(FakeNetwork { 1f }), click)
        assertEquals(1_000 + latency, output.indices.maxByOrNull { abs(output[it]) })
        assertEquals("32.9 ms", 32.9, latency / 48.0, 0.1)
        assertEquals("比内置的轻度降噪多 12.9 ms", 12.9, (latency - RNNoiseDenoiser.LATENCY_SAMPLES) / 48.0, 0.1)
        assertEquals(GtcrnStream.LATENCY_SAMPLES, GtcrnDenoiser.LATENCY_SAMPLES)
    }

    /** 每帧不再新建张量：固定内存、两组记忆轮流；加载它的线程先空跑两帧。 */
    @Test fun theNetworkWrapperReusesItsMemory() {
        val source = HostNativeBuild.appFile("src/main/java/com/rvc/app/nativeengine/GtcrnDenoiser.kt").readText().replace("\r\n", "\n")
        val frame = source.substringAfter("override fun enhance(").substringBefore("\n    }")
        for (banned in listOf("createTensor", "FloatBuffer.wrap", "FloatArray(", "mapOf(", "allocateDirect")) assertTrue("每帧里不许有 $banned", !frame.contains(banned))
        assertTrue(frame.contains("session.run(inputs[turn], outputs[next]).close()"))
        val warmUp = source.substringAfter("private var writesInPlace = true").substringBefore("override fun enhance(")
        assertEquals("固定内存写不进去时退回拷贝，两条路都先跑过", 2, Regex("repeat\\(2\\) \\{ enhance\\(").findAll(warmUp).count())
        assertTrue(warmUp.contains("reset()") && warmUp.contains("close()"))
    }
}
