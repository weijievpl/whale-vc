/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import com.rvc.app.ownvoice.GateKit.FRAME
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-220：有没有人在说话、是不是又开了一句，只看音量。 */
class SpeechMeterTest {
    private val meter = SpeechMeter()
    private fun feed(pcm: FloatArray, each: (Int) -> Unit = {}) {
        for (f in 0 until pcm.size / FRAME) { meter.frame(pcm, f * FRAME); each(f) }
    }

    @Test fun aSteadyFanStopsCountingAsSpeechAndAVoiceOverItStillCounts() {
        val fan = GateKit.room(255, level = 0.01f)
        feed(fan.copyOf(180 * FRAME))
        assertFalse("一直不变的是风扇，不是人", meter.speaking)
        assertEquals(0, meter.activeFrames())
        val voice = GateKit.talk(75, level = 0.1f)
        feed(FloatArray(voice.size) { voice[it] + fan[180 * FRAME + it] })
        assertTrue("比风扇高出一截的才是人", meter.activeFrames() >= SideListener.LEAST_ACTIVE)
        assertTrue(meter.marginDb() in 17f..23f)
    }

    /** 回听和暂停时录音填的是零：不能把底噪学成零，不然回来以后一点动静都算说话。 */
    @Test fun zerosAreNotAQuietRoom() {
        feed(GateKit.room(120, level = 0.004f))
        feed(FloatArray(100 * FRAME))
        feed(GateKit.room(40, level = 0.004f))
        assertEquals("还是同一个房间", 0, meter.activeFrames())
    }

    @Test fun aNewSentenceNeedsAPauseAndTwoFrames() {
        feed(GateKit.room(40))
        val starts = ArrayList<Int>()
        // 说 20 拍、停 14 拍（还是同一句）、说 20 拍、停 15 拍、敲一下桌子、再停 5 拍、说 20 拍
        val plan = listOf(20 to true, 14 to false, 20 to true, 15 to false, 1 to true, 5 to false, 20 to true)
        val loud = plan.flatMap { (n, on) -> List(n) { on } }
        feed(GateKit.noise(loud.size, 5L) { if (loud[it]) 0.05f else 0.0003f }) { if (meter.newSentence) starts += it }
        assertEquals("第一句，和停够 300 毫秒以后的那句；敲桌子不算", listOf(1, 76), starts)
        assertEquals("从真正开口算起", 20, meter.sinceOnset)
    }

    @Test fun brokenLoudnessIsMeasuredOverTheWindow() {
        val pcm = GateKit.talk(SpeechMeter.WINDOW, level = 0.05f)
        for (i in 0 until 720) pcm[i * 100] = if (i % 2 == 0) 1f else -1f
        feed(pcm)
        assertEquals(0.01f, meter.clippedShare(), 1e-6f)
        feed(GateKit.talk(SpeechMeter.WINDOW))
        assertEquals("滑出窗口的不再算", 0f, meter.clippedShare(), 0f)
    }

    @Test fun aKnownRoomIsUsedAsIsAndResetForgetsIt() {
        meter.knowFloor(-60f)
        feed(FloatArray(80 * FRAME) { if (it % 2 == 0) 0.05f else -0.05f })
        assertEquals("整整 1.5 秒没停过也照样算说话", SpeechMeter.WINDOW, meter.activeFrames())
        assertEquals(34f, meter.marginDb(), 0.1f)
        meter.reset()
        assertEquals(0, meter.activeFrames())
        assertEquals(0f, meter.marginDb(), 0f)
    }
}
