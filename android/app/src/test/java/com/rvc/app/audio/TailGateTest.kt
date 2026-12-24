/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.nativeengine.HotPathSignals.allocatedBytes
import com.rvc.app.nativeengine.HotPathSignals.assertSameBits
import com.rvc.app.nativeengine.HotPathSignals.noise
import com.rvc.app.nativeengine.HotPathSignals.voice
import java.io.File
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-130：尾音收口。说完就收到真正的零，说话时一个样本都不动。 */
class TailGateTest {
    private val second = 48_000
    private val hop = 240

    private fun gated(x: FloatArray, block: Int = 960, gate: TailGate = TailGate()): FloatArray {
        val out = x.copyOf()
        val part = FloatArray(block)
        var at = 0
        while (at < out.size) {
            val n = minOf(block, out.size - at)
            System.arraycopy(out, at, part, 0, n)
            gate.process(part, n)
            System.arraycopy(part, 0, out, at, n)
            at += n
        }
        return out
    }

    private fun quieter(x: FloatArray, by: Float) = FloatArray(x.size) { x[it] * by }

    /** 半秒人声，接 0.35 秒衰减 60 dB 的房间混响，全程垫着 −68 dBFS 的残余底噪。 */
    private fun phrase(level: Float): FloatArray {
        val spoken = voice(second / 2, 150.0, 1L)
        val room = noise(2 * second, 7L, 1f)
        val floor = noise(2 * second, 3L, .0007f)
        return FloatArray(2 * second) { i ->
            val tail = i - spoken.size
            val dry = if (tail < 0) spoken[i] * level else room[i] * .05f * level * 10f.pow(-3f * tail / (.35f * second))
            dry + floor[i]
        }
    }

    @Test fun aSpokenPhraseIsUntouchedOnceTheGateIsOpen() {
        val x = voice(second, 150.0, 1L)
        assertSameBits("开门 5 ms 之后", x.copyOfRange(hop, x.size), gated(x).copyOfRange(hop, x.size))
    }

    @Test fun thePhraseEndsInTrueSilenceWithinAThirdOfASecond() {
        for (level in listOf(1f, .2f)) for (block in listOf(960, 480, 1_440, 700)) {
            val y = gated(phrase(level), block)
            val last = y.indexOfLast { it != 0f }
            val after = (last - second / 2) / 48
            assertTrue("音量 $level、每块 $block：说完 $after ms 后还有声音", after in 0..320)
        }
    }

    @Test fun aPauseInsideASentenceKeepsEverySample() {
        val x = voice(second, 150.0, 1L)
        noise(90 * 48, 5L, .0007f).copyInto(x, 20_000)
        assertSameBits("塞音憋气、换字的停顿不收", x.copyOfRange(hop, x.size), gated(x).copyOfRange(hop, x.size))
    }

    @Test fun theFirstSyllableIsNotCutWhereverItStartsInTheBlock() {
        for (offset in 0 until 960 step 120) {
            val quiet = noise(9_600 + offset, 5L, .0005f)
            val x = quiet + voice(9_600, 150.0, 2L)
            val y = gated(x)
            val from = quiet.size
            assertTrue("开口之前是静音", (0 until from - 2 * hop).all { y[it] == 0f })
            assertSameBits("块内第 $offset 个样本开口", x.copyOfRange(from + hop, x.size), y.copyOfRange(from + hop, x.size))
            var lost = 0.0
            var all = 0.0
            for (i in from until from + hop) {
                lost += (y[i] - x[i]).toDouble().pow(2)
                all += x[i].toDouble().pow(2)
            }
            assertTrue("头 5 ms 丢了 ${lost / all}", lost / all < .3)
        }
    }

    @Test fun aMutterRightAfterLoudSpeechStillComesThrough() {
        val loud = voice(second, 150.0, 1L)
        val gap = noise(second / 2, 5L, .0005f)
        val soft = quieter(voice(second, 200.0, 2L), .02f)
        val y = gated(loud + gap + soft)
        val from = loud.size + gap.size
        assertSameBits("比刚才小 34 dB 的嘀咕", soft.copyOfRange(2 * hop, soft.size), y.copyOfRange(from + 2 * hop, y.size))
    }

    @Test fun hissLeftBehindByTheDenoiserStaysShut() {
        val spoken = voice(second, 150.0, 1L)
        val y = gated(spoken + noise(6 * second, 5L, .004f))
        val after = (y.indexOfLast { it != 0f } - second) / 48
        assertTrue("$after ms 之后还有底噪", after in 0..200)
    }

    @Test fun aHeldNoteThatSlowlyFadesIsNeverCut() {
        val x = voice(4 * second, 220.0, 3L)
        for (i in x.indices) x[i] *= 10f.pow(-12f * i / second / 20f)
        assertSameBits("每秒弱 12 dB 的长音", x.copyOfRange(hop, x.size), gated(x).copyOfRange(hop, x.size))
    }

    @Test fun theRoomIsSilentUntilSomeoneSpeaks() {
        assertTrue(gated(noise(second, 5L, .0005f)).all { it == 0f })
    }

    @Test fun theBlockSizeDoesNotChangeTheResult() {
        val x = phrase(1f)
        val expected = gated(x, 480)
        for (block in listOf(960, 1_440)) assertSameBits("每块 $block", expected.copyOfRange(hop, x.size), gated(x, block).copyOfRange(hop, x.size))
    }

    @Test fun offMeansEverySampleIsTheInput() {
        val gate = TailGate().apply { enabled = false }
        val x = phrase(1f)
        assertSameBits("关掉", x, gated(x, gate = gate))
    }

    @Test fun aNewSessionStartsLikeAFreshGate() {
        val used = TailGate()
        gated(voice(second, 150.0, 1L), gate = used)
        used.requestReset()
        val next = quieter(phrase(1f), .1f)
        assertSameBits("上一次说得多响，不影响下一次", gated(next), gated(next, gate = used))
    }

    @Test fun aBrokenBlockDoesNotPoisonWhatFollows() {
        val gate = TailGate()
        gated(phrase(1f), gate = gate)
        gate.process(FloatArray(960) { Float.NaN }, 960)
        gate.process(FloatArray(960) { Float.POSITIVE_INFINITY }, 960)
        val x = phrase(.2f)
        val y = gated(x, gate = gate)
        assertSameBits("照样开门", x.copyOfRange(hop, second / 2), y.copyOfRange(hop, second / 2))
        assertTrue("照样收干净", (second until y.size).all { y[it] == 0f })
    }

    @Test fun aBlockIsProcessedWithoutAllocating() {
        val gate = TailGate()
        val speech = voice(960, 150.0, 4L)
        val quiet = noise(960, 5L, .0005f)
        val block = FloatArray(960)
        val turn = {
            for (i in 0 until 12) {
                System.arraycopy(if (i < 4) speech else quiet, 0, block, 0, 960)
                gate.process(block, 960)
            }
        }
        repeat(30) { allocatedBytes() }
        repeat(300) { turn() }
        val before = allocatedBytes()
        repeat(100) { turn() }
        val perBlock = (allocatedBytes() - before) / 1_200
        assertTrue("每块分配 $perBlock 字节", perBlock < 16)
    }

    @Test fun itSitsAfterTheDenoiserAndBeforeTheRackOnTheCaptureThread() {
        val preview = File("src/main/java/com/rvc/app/AppAudioPreview.kt").readText().replace("\r\n", "\n")
        val capture = preview.substringAfter("val capture = Thread({").substringBefore("val playback = Thread({")
        val order = listOf("rnn.process(captureBuf, n, rnnOut)", "AudioMixBus.captureVadInPlace(block, nproc)", "AudioMixBus.tailGate.process(block, nproc)", "rack.process(block, rackOut, nproc, rackPeaks)")
            .map { capture.indexOf(it) }
        assertTrue("降噪 → 说话时开麦 → 尾音收口 → 机架：$order", order.all { it >= 0 } && order == order.sorted())
        assertEquals("只有采集线程用它", 1, Regex("tailGate\\.process\\(").findAll(preview).count())
        val gate = File("src/main/java/com/rvc/app/audio/TailGate.kt").readText()
        assertFalse(gate.contains("synchronized") || gate.contains("android."))
    }
}
