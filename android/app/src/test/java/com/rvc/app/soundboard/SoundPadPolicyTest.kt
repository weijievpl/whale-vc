/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.soundboard

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-120：2×2 声垫点一下会怎样、每一格记住的播放方式、没开变声时的本机试听。 */
class SoundPadPolicyTest {

    @Test fun oneTapAlwaysDoesSomethingYouCanHearOrSee() {
        for (running in listOf(false, true)) assertEquals("空格子去导入", SoundPadPolicy.Tap.IMPORT, SoundPadPolicy.onTap(loaded = false, sessionRunning = running))
        assertEquals("变声中混进变声后的声音", SoundPadPolicy.Tap.MIX, SoundPadPolicy.onTap(loaded = true, sessionRunning = true))
        assertEquals("没开变声时在本机放，不再点了没声音", SoundPadPolicy.Tap.LOCAL, SoundPadPolicy.onTap(loaded = true, sessionRunning = false))
    }

    @Test fun everyPadRemembersItsOwnMode() {
        var mask = 0
        for (slot in 0 until SoundboardDecoder.MAX_SLOTS) assertEquals("默认叠加", SoundboardMode.OVERLAY, SoundPadPolicy.modeOf(mask, slot))
        mask = SoundPadPolicy.withMode(mask, 2, SoundboardMode.DUCK)
        mask = SoundPadPolicy.withMode(mask, 0, SoundboardMode.DUCK)
        assertEquals(listOf(true, false, true, false), (0..3).map { SoundPadPolicy.modeOf(mask, it) == SoundboardMode.DUCK })
        mask = SoundPadPolicy.withMode(mask, 0, SoundboardMode.OVERLAY)
        assertEquals("只改自己那一格", listOf(false, false, true, false), (0..3).map { SoundPadPolicy.modeOf(mask, it) == SoundboardMode.DUCK })
        assertEquals("重复设置不变", mask, SoundPadPolicy.withMode(mask, 2, SoundboardMode.DUCK))
    }

    @Test fun captionSaysPlayingThenLengthThenDuck() {
        assertEquals("播放中", SoundPadPolicy.caption(2.04f, SoundboardMode.DUCK, playing = true))
        assertEquals("2.0 秒", SoundPadPolicy.caption(2.04f, SoundboardMode.OVERLAY, playing = false))
        assertEquals("12.3 秒 · 压麦", SoundPadPolicy.caption(12.31f, SoundboardMode.DUCK, playing = false))
        assertEquals("坏数据不显示负数", "0.0 秒", SoundPadPolicy.caption(-1f, SoundboardMode.OVERLAY, playing = false))
    }

    /** 播放器缓冲多大就补多长的静音：最后一个样本写完不等于已经放完，不补会吃掉尾巴。 */
    @Test fun localPlaybackKeepsTheTailAndStopsQuickly() {
        assertEquals(48_000 + 3_840, SoundPadPolicy.totalSamples(48_000, 3_840))
        assertEquals(48_000, SoundPadPolicy.totalSamples(48_000, -1))
        assertTrue("停止、换格、让位给变声都在 40 ms 一小块内生效", SoundPadPolicy.CHUNK_SAMPLES * 1000 / SoundboardDecoder.TARGET_RATE <= 40)
    }

    @Test fun mixerReportsWhichPadsAreSoundingAndLendsItsSamples() {
        val mixer = SoundboardMixer()
        assertEquals(0, mixer.playingMask())
        assertNull("空槽没有样本", mixer.clip(1))
        assertNull(mixer.clip(9))
        val pcm = FloatArray(64) { .2f }
        mixer.install(1, pcm)
        mixer.install(3, FloatArray(4096) { .1f })
        assertArrayEquals(pcm, mixer.clip(1), 0f)
        mixer.play(1)
        mixer.play(3)
        assertEquals(0b1010, mixer.playingMask())
        assertTrue(SoundPadPolicy.isPlaying(mixer.playingMask(), 1) && SoundPadPolicy.isPlaying(mixer.playingMask(), 3))
        assertFalse(SoundPadPolicy.isPlaying(mixer.playingMask(), 0))
        mixer.mixInPlace(FloatArray(2048))
        assertEquals("短的那一格放完就灭", 0b1000, mixer.playingMask())
    }
}
