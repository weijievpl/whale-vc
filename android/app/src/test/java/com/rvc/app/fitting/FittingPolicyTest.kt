/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.fitting

import com.rvc.app.ModelPreset
import com.rvc.app.VoiceCalibrationCapture
import com.rvc.app.audio.ModelVoiceCard
import com.rvc.app.nativeengine.HotPathSignals
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-135 试衣间的规矩：截哪一段、从哪个调起步、什么时候开始播。 */
class FittingPolicyTest {
    private val rate = FittingPolicy.RATE

    private fun silence(ms: Int) = FloatArray(rate / 1_000 * ms)
    private fun speech(ms: Int, amp: Float = 1f) = HotPathSignals.voice(rate / 1_000 * ms, 160.0, 7).also { for (i in it.indices) it[i] *= amp }
    private fun complaint(pcm: FloatArray) = runCatching { FittingPolicy.trim(pcm, pcm) }.exceptionOrNull()?.message

    @Test fun aLookIsTheSameAgainWhenTheSlidersComeBack() {
        fun look(formant: Float, index: Float) = Look.of("a", 3, formant, index, 0.33f, 1f)
        assertEquals(look(0.3f, 0.7f), look(0.1f + 0.1f + 0.1f, 0.1f * 7))
        assertEquals("拖回正中就是没调", look(0f, 0.3f), look(-0.004f, 0.3f))
        assertTrue("一百分之一半音也算动过", look(0.3f, 0.7f) != look(0.31f, 0.7f))
        assertEquals(3f, look(0f, 0f).params().pitchShift, 0f)
        assertEquals(-1.5f, look(-1.5f, 0f).params().formantShift, 0f)
    }

    @Test fun onlyTheSpeechIsKeptAndBothCopiesStayAligned() {
        val clean = silence(1_000) + speech(3_000) + silence(1_500)
        val raw = FloatArray(clean.size) { clean[it] / 2 }
        val take = FittingPolicy.trim(raw, clean)
        assertEquals(take.raw.size, take.clean.size)
        assertTrue("前后各带一点余量：${take.seconds}", take.seconds in 3.3f..3.6f)
        for (i in take.raw.indices) assertEquals("第 $i 个样本", take.clean[i] / 2, take.raw[i], 1e-7f)
        val lead = take.clean.indexOfFirst { it != 0f }
        assertTrue("开头只留一口气：$lead", lead in rate / 10..rate / 5)
        val loud = FittingPolicy.trim(speech(4_000), speech(4_000)).clean
        assertTrue("切口没有台阶", loud.first() == 0f && loud.last() == 0f && abs(loud[1]) < 0.01f)
    }

    @Test fun oneLoudKnockDoesNotHideQuietSpeech() {
        val quiet = speech(3_000, amp = 0.03f)
        val knock = FloatArray(rate / 25) { if (it % 2 == 0) 0.9f else -0.9f }
        val take = FittingPolicy.trim(quiet + silence(500) + knock, quiet + silence(500) + knock)
        assertTrue("轻声说的话还在：${take.seconds}", take.seconds > 3f)
    }

    @Test fun nothingSaidIsExplainedInPlainWords() {
        assertEquals(FittingPolicy.TOO_QUIET, complaint(HotPathSignals.noise(rate * 4, 3, amp = 0.001f)))
        assertEquals(FittingPolicy.TOO_QUIET, complaint(silence(3_000)))
        assertEquals(FittingPolicy.TOO_QUIET, complaint(FloatArray(0)))
        assertEquals(FittingPolicy.TOO_SHORT, complaint(silence(1_000) + speech(600) + silence(2_000)))
        assertNull(complaint(silence(500) + speech(2_000) + silence(500)))
    }

    @Test fun theBarsFollowTheRealLoudness() {
        val bars = FittingPolicy.bars(silence(1_000) + speech(1_000) + speech(1_000, amp = 0.05f), 30)
        assertEquals(30, bars.size)
        assertTrue("停顿最矮", (0..8).all { bars[it] < bars[25] })
        assertTrue("大声的最高", (11..18).all { bars[it] > bars[25] + 0.2f })
        assertEquals("样本比柱子还少也不出错", 56, FittingPolicy.bars(FloatArray(10), 56).size)
    }

    @Test fun thePitchIsHeardWithinASemitone() {
        for (hz in listOf(98.0, 140.0, 210.0, 260.0)) {
            val heard = FittingPolicy.pitchOf(VoiceCalibrationCapture.to16k(HotPathSignals.voice(rate * 3, hz, 11)))
            assertNotNull("$hz", heard)
            assertTrue("$hz 听成了 $heard", abs(12 * ln((heard ?: 1f) / hz) / ln(2.0)) < 1)
        }
        assertNull("没有人声就不猜", FittingPolicy.pitchOf(FloatArray(48_000)))
    }

    /** 换走音色时参数会一起存下：那份和默认值一样的存档不是人选的，不能挡住按声音对音调。 */
    @Test fun aSavedDefaultIsNotAChoice() {
        val hinted = ModelPreset.DEFAULT.copy(key = 4, source = "filename")
        assertEquals("只是路过存下的", 6, FittingPolicy.startingPitch(4, false, hinted, null, 6))
        assertEquals("亲手选了正好等于默认的值", 4, FittingPolicy.startingPitch(4, true, hinted, null, 6))
        assertEquals("存着别的值，必是调过", 9, FittingPolicy.startingPitch(9, false, hinted, 7, 6))
        assertEquals("亲手选的比声纹大", 0, FittingPolicy.startingPitch(0, true, hinted, 7, 6))
    }

    /** 和真正选用这个音色时同一个次序；拿这段录音来算，只在没标定过声纹时。 */
    @Test fun theStartingPitchFollowsTheSameOrderAsChoosingTheVoice() {
        val hinted = ModelPreset.DEFAULT.copy(key = 4, source = "filename")
        val mine = hinted.copy(key = 9, source = "user")
        assertEquals("手动调过的最大", 2, FittingPolicy.startingPitch(2, false, mine, 7, 6))
        assertEquals(9, FittingPolicy.startingPitch(null, false, mine, 7, 6))
        assertEquals(7, FittingPolicy.startingPitch(null, false, hinted, 7, 6))
        assertEquals(6, FittingPolicy.startingPitch(null, false, hinted, null, 6))
        assertEquals("模型没有参考音高", 4, FittingPolicy.startingPitch(null, false, hinted, null, null))
        assertEquals(12, ModelVoiceCard.pitchTo(110f, 220f))
        assertNull(ModelVoiceCard.pitchTo(null, 220f))
        assertNull(ModelVoiceCard.pitchTo(110f, null))
    }

    /** 每块算 [blockMs] 毫秒上下、忽快忽慢两成；返回开播时刻，和播放途中最多欠了多少样本。 */
    private fun playAlong(total: Int, blockMs: Int, seed: Long): Pair<Int, Int> {
        val uneven = HotPathSignals.noise(64, seed, amp = 0.2f)
        val lead = HeadStart(total)
        var at = 0
        var ready = 0
        var start = -1
        var owed = 0
        for (k in 0 until 64) {
            at += (blockMs * (1 + uneven[k])).toInt()
            // 新的一块到手前的一瞬间：已经播掉多少，手里又有多少。
            if (start >= 0) owed = max(owed, (at - start) * (rate / 1_000) - ready)
            ready = minOf(total, (k + 1) * 14_400 - 3_360)
            if (start < 0 && lead.enough(ready, at.toLong())) start = at
            if (ready == total) break
        }
        return start to owed
    }

    @Test fun playingStartsAsSoonAsItCannotRunDry() {
        for (seconds in listOf(3, 5, 8)) for (blockMs in listOf(75, 150, 250, 330, 450)) for (seed in 1L..20L) {
            val (start, owed) = playAlong(rate * seconds, blockMs, seed)
            assertTrue("$seconds 秒、每块 $blockMs 毫秒、第 $seed 种：欠了 $owed 个样本", owed <= 0)
            assertTrue("比说话快一倍的手机，两块之后就开口：$start", blockMs > 150 || start <= blockMs * 5 / 2)
        }
    }

    @Test fun theOldestCostumeLeavesTheWardrobeFirst() {
        val wardrobe = Wardrobe(capacity = 2)
        val (a, b, c) = listOf(1, 2, 3).map { Look.of("v", it, 0f, 0f, 0f, 1f) }
        val sound = FloatArray(4)
        wardrobe[a] = sound
        wardrobe[b] = FloatArray(4)
        assertSame(sound, wardrobe[a])
        wardrobe[c] = FloatArray(4)
        assertNull("最久没听的先走", wardrobe[b])
        assertSame("刚听过的留着", sound, wardrobe[a])
        wardrobe.clear()
        assertNull(wardrobe[a])
    }

    @Test fun adjustingOneThingKeepsTheRest() {
        val look = Look.of("a", 3, 0.5f, 0.3f, 0.33f, 1f)
        assertEquals(look, look.adjusted())
        assertEquals(look.copy(pitch = 5), look.adjusted(pitch = 5))
        assertEquals("调过去又调回来还是那一套，不用重算", look, look.adjusted(formant = 0.7f, index = 0.9f).adjusted(formant = 0.1f + 0.4f, index = 0.1f * 3f))
    }
}
