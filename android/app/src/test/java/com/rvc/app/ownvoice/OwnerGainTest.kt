/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import com.rvc.app.AudioMixBus
import com.rvc.app.ownvoice.GateKit.FRAME
import com.rvc.app.soundboard.SoundboardMode
import kotlin.math.PI
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-220 G4 / G5：音量怎么动——不咔哒、不跳、不碰伴奏，没开的时候一个样本都不改。 */
class OwnerGainTest {
    private val seat = GateSeat()
    private val line = GateLine(seat).also { seat.line = it }
    private val gain = OwnerGain(seat)
    private val base = HeardAt.of(0, 1L shl 20)
    private var at = base
    private val out = ArrayList<Float>()

    /** 播 [blocks] 拍全是 1 的声音，记下出来的样本。 */
    private fun play(blocks: Int, turn: Int = 1, heard: Boolean = true) = repeat(blocks) {
        val block = FloatArray(FRAME) { 1f }
        gain.process(block, FRAME, turn, if (heard) at else HeardAt.NONE)
        at += FRAME
        out += block.toList()
    }

    private fun steepest(from: Int = 1) = (from until out.size).maxOf { abs(out[it] - out[it - 1]) }

    @After fun quietTheBus() {
        AudioMixBus.soundboard.stopAll()
        AudioMixBus.mixInPlace(FloatArray(FRAME), FRAME, 0L)
        AudioMixBus.playbackLimiter.requestReset()
    }

    @Test fun pressingAndReleasingFollowTheVoiceNotTheClock() {
        line.board.open(base)
        line.board.hold(base + 10 * FRAME, base + 100 * FRAME)
        line.board.open(base + 30 * FRAME)
        play(40)
        assertTrue("轮到那句话之前原样", (0 until 10 * FRAME).all { out[it] == 1f })
        assertEquals("60 毫秒压到底", OwnerGain.PRESSED, out[13 * FRAME - 1], 0f)
        assertTrue((13 * FRAME until 30 * FRAME).all { out[it] == OwnerGain.PRESSED })
        assertEquals("20 毫秒放回来", 1f, out[31 * FRAME - 1], 0f)
        assertTrue((31 * FRAME until 40 * FRAME).all { out[it] == 1f })
        assertEquals(-24.0, 20 * kotlin.math.log10(OwnerGain.PRESSED.toDouble()), 0.01)
        assertTrue("压的时候每个样本最多动这么一点", steepest(1).toDouble() <= PI / 2 / 960 * 1.01)
        assertTrue((10 * FRAME until 13 * FRAME).all { out[it] <= out[it - 1] })
    }

    /** 压到一半改主意，从当时的音量接着走，没有台阶。 */
    @Test fun changingItsMindHalfwayLeavesNoStep() {
        line.board.open(base)
        for (i in 0 until 20) if (i % 2 == 0) line.board.hold(base + (5 + i) * FRAME, base + 900 * FRAME) else line.board.open(base + (5 + i) * FRAME)
        play(30)
        assertTrue("${steepest()}", steepest().toDouble() <= PI / 2 / 960 * 1.01)
        assertEquals(1f, out.last(), 0f)
    }

    @Test fun aVerdictNobodyRenewedLetsGoAndSaysSo() {
        line.board.hold(base, base + 20 * FRAME)
        play(20)
        assertFalse(line.late)
        assertEquals(OwnerGain.PRESSED, out.last(), 0f)
        play(3)
        assertTrue("界面上会写「暂未过滤」", line.late)
        assertEquals(1f, out.last(), 0f)
        assertTrue(steepest(FRAME) <= PI / 2 / 960 * 1.01)
    }

    @Test fun switchingItOffMidWordReleasesSmoothly() {
        line.board.hold(base, base + 900 * FRAME)
        play(5)
        seat.line = null
        play(2)
        assertEquals(1f, out.last(), 0f)
        assertTrue(steepest(FRAME) <= PI / 2 / 960 * 1.01)
    }

    /** 一时查不到是哪一刻录的：先别动，1.2 秒还查不到就放开。 */
    @Test fun notKnowingWhereASoundCameFromHoldsForAWhileOnly() {
        line.board.hold(base, base + 9_000 * FRAME)
        play(5)
        play(60, heard = false)
        assertEquals(OwnerGain.PRESSED, out.last(), 0f)
        play(2, heard = false)
        assertEquals(1f, out.last(), 0f)
    }

    /** 换引擎、暂停回来：从静音里重新开始，直接到位，不带着上一回的音量慢慢爬。 */
    @Test fun aNewVoiceStartsAtItsOwnLevel() {
        line.board.hold(base, base + 900 * FRAME)
        play(1)
        assertEquals("第一拍就是旁人：没有前文可接，直接压着", OwnerGain.PRESSED, out.first(), 0f)
        line.board.open(at)
        play(1, turn = 2)
        assertEquals("新的一回第一个样本就是原样", 1f, out[FRAME], 0f)
        line.board.hold(at, at + 900 * FRAME)
        play(4, turn = 2)
        gain.hush()
        assertEquals(1f, gain.gain, 0f)
    }

    @Test fun switchedOffItTouchesNothing() {
        seat.line = null
        val voice = GateKit.talk(20)
        val copy = voice.copyOf()
        for (f in 0 until 20) {
            val block = voice.copyOfRange(f * FRAME, (f + 1) * FRAME)
            gain.process(block, FRAME, 1, base + f * FRAME)
            assertArrayEquals(copy.copyOfRange(f * FRAME, (f + 1) * FRAME), block, 0f)
        }
    }

    /** 真的混音总线：人声压到 −24 dB 时，正在放的音效一个样本都没变；只要音效时逐位相同。 */
    @Test fun theAccompanimentIsTheSameSampleForSample() {
        val effect = GateKit.noise(12, 77L) { 0.05f }
        val voice = GateKit.noise(12, 78L) { 0.05f }
        line.board.hold(base, base + 900 * FRAME)
        fun mix(voice: FloatArray?, pressed: Boolean): FloatArray {
            val keeper = OwnerGain(seat)
            AudioMixBus.soundboard.install(0, effect)
            AudioMixBus.soundboard.play(0, SoundboardMode.OVERLAY)
            return FloatArray(12 * FRAME).also { whole ->
                for (f in 0 until 12) {
                    val block = voice?.copyOfRange(f * FRAME, (f + 1) * FRAME) ?: FloatArray(FRAME)
                    AudioMixBus.mixInPlace(block, FRAME, 0L, voiced = true) { b, n, _ -> if (pressed) keeper.process(b, n, 1, base + f * FRAME) }
                    block.copyInto(whole, f * FRAME)
                }
            }
        }
        val alone = mix(null, pressed = false)
        assertTrue("音效真的在响", alone.any { abs(it) > 0.05f })
        assertArrayEquals("没有人声时，压不压逐位相同", alone, mix(null, pressed = true), 0f)
        val open = mix(voice, pressed = false)
        val held = mix(voice, pressed = true)
        for (i in alone.indices) {
            assertEquals("第 $i 个：减掉音效，剩下的正好是压过的人声", voice[i] * OwnerGain.PRESSED, held[i] - alone[i], 1e-6f)
            assertEquals(voice[i], open[i] - alone[i], 1e-6f)
        }
    }
}
