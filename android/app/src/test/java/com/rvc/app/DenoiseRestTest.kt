package com.rvc.app

import com.rvc.app.nativeengine.HotPathSignals
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-142：手机发烫时 AI 降噪先歇着。换的时机、界面怎么说、会话交接都在这里。 */
class DenoiseRestTest {
    private val block = 960
    private val speech = FloatArray(block) { if (it % 2 == 0) .1f else -.1f }
    private val room = FloatArray(block) { if (it % 2 == 0) .004f else -.004f }

    @After fun clean() {
        AudioMixBus.gtcrnEnabled = false
        AudioMixBus.requestSessionReset()
        AudioMixBus.aiDenoiserRests(speech, block)
    }

    /** 一直在说话就等着；停下来 60 毫秒，这时换听不出断口。还回来也一样。 */
    @Test fun theSwitchWaitsForAGapInTheSpeech() {
        val rest = DenoiseRest()
        assertFalse(rest.follow(speech, block))
        for (want in listOf(true, false)) {
            rest.request(want)
            repeat(200) { assertEquals("第 $it 块还在说话", !want, rest.follow(speech, block)) }
            assertEquals(!want, rest.follow(room, block))
            assertEquals("一个字里的闭口不算停", !want, rest.follow(room, block))
            assertEquals(!want, rest.follow(speech, block))
            repeat(2) { assertEquals(!want, rest.follow(room, block)) }
            assertEquals("停够 60 毫秒就换", want, rest.follow(room, block))
            assertEquals(want, rest.resting)
            repeat(100) { assertEquals(want, rest.follow(speech, block)) }
        }
    }

    @Test fun withoutAnyGapItSwitchesAfterHalfAMinute() {
        val rest = DenoiseRest()
        rest.request(true)
        val at = (1..5_000).first { rest.follow(speech, block) }
        assertEquals(DenoiseRest.GIVE_UP_S * 48_000 / block, at)
    }

    /** 一声咳嗽比说话响得多，说话声也不能因此被当成停顿。安静的房间里没有声音可等，马上换。 */
    @Test fun aCoughOrASilentRoomDoesNotFoolIt() {
        val rest = DenoiseRest()
        rest.request(true)
        assertFalse(rest.follow(FloatArray(block) { if (it % 2 == 0) .9f else -.9f }, block))
        repeat(500) { assertFalse("说话声比咳嗽低 19 dB，第 $it 块", rest.follow(speech, block)) }
        val silent = DenoiseRest()
        silent.request(true)
        repeat(2) { assertFalse(silent.follow(FloatArray(block), block)) }
        assertTrue(silent.follow(FloatArray(block), block))
    }

    @Test fun brokenSamplesNeitherSwitchNorPoisonIt() {
        val rest = DenoiseRest()
        rest.request(true)
        repeat(10) { assertFalse(rest.follow(FloatArray(block) { Float.NaN }, block)) }
        repeat(10) { assertFalse(rest.follow(FloatArray(block) { Float.POSITIVE_INFINITY }, block)) }
        repeat(10) { assertFalse(rest.follow(speech, block)) }
        assertFalse(rest.follow(speech, 0))
        repeat(2) { assertFalse(rest.follow(room, block)) }
        assertTrue(rest.follow(room, block))
    }

    /** 上一场歇着，下一场一开始就是正常的，不用等停顿。 */
    @Test fun aNewSessionStartsFresh() {
        val rest = DenoiseRest()
        rest.request(true)
        rest.follow(speech, block)
        repeat(3) { rest.follow(room, block) }
        assertTrue(rest.resting)
        rest.requestReset()
        assertFalse("界面马上就不说歇着了", rest.resting)
        assertFalse(rest.follow(speech, block))
    }

    @Test fun theBusTellsTheTruthAboutIt() {
        AudioMixBus.requestSessionReset()
        val gaveUp = AudioMixBus.aiDenoiserGaveUp
        AudioMixBus.gtcrnEnabled = false
        assertFalse("没开 AI 降噪就没得省", AiDenoiseHeatLever.applies())
        AudioMixBus.gtcrnEnabled = true
        assertTrue(AiDenoiseHeatLever.applies())
        AiDenoiseHeatLever.ease(true)
        assertFalse(AudioMixBus.aiDenoiserRests(speech, block))
        assertTrue("还没换过去就照实说", AudioMixBus.describeDenoise().startsWith("AI（处理用时"))
        repeat(3) { AudioMixBus.aiDenoiserRests(room, block) }
        assertTrue(AudioMixBus.aiDenoiserRests(speech, block))
        assertTrue(AudioMixBus.describeDenoise().startsWith("AI 歇着（手机发热），轻度顶上"))
        assertEquals("歇着不等于没跑起来", gaveUp, AudioMixBus.aiDenoiserGaveUp)
        AudioMixBus.requestSessionReset()
        assertFalse(AudioMixBus.aiDenoiserRests(speech, block))
        assertTrue(AudioMixBus.describeDenoise().startsWith("AI（处理用时"))
    }

    @Test fun theCardSaysWhyItIsOnLight() {
        val ai = DenoiseState(DenoiseLevel.AI, model = DenoiseModel.READY, resting = true)
        assertEquals("手机有点热，先用轻度；凉下来自动换回 AI", ai.note(gaveUp = false))
        assertEquals("没跑起来，已换回轻度；再点一下 AI 重试", ai.note(gaveUp = true))
        assertEquals("内置，压住平稳的底噪", ai.copy(level = DenoiseLevel.LIGHT).note(gaveUp = false))
        val panel = File("src/main/java/com/rvc/app/AudioExperiencePanel.kt").readText().replace("\r\n", "\n")
        assertTrue(panel.contains("resting = AudioMixBus.aiDenoiserRest.resting\n") && panel.contains("val state = chosen.copy(resting = resting)\n"))
    }

    /** 采集线程：每块只问一次，这一块就按这个答案走完；歇着的时候轻度降噪要自己留一份原声。 */
    @Test fun theCaptureThreadAsksOncePerBlock() {
        val capture = File("src/main/java/com/rvc/app/AppAudioPreview.kt").readText().replace("\r\n", "\n")
            .substringAfter("val capture = Thread({").substringBefore("val playback = Thread({")
        assertTrue(capture.contains("val aiDenoise = AudioMixBus.gtcrnEnabled && n > 0 && !AudioMixBus.aiDenoiserRests(captureBuf, n)\n"))
        assertEquals(1, Regex("aiDenoiserRests\\(").findAll(capture).count())
        assertTrue(capture.contains("if (aiDenoise) {\n") && capture.contains("if (!aiDenoise) System.arraycopy(captureBuf, 0, rawCopy, 0, n)\n"))
        val rest = DenoiseRest()
        val pcm = HotPathSignals.voice(block, 180.0, 3L)
        repeat(20_000) { rest.request(it % 700 < 350); rest.follow(pcm, block) }
        repeat(30) { HotPathSignals.allocatedBytes() }
        val before = HotPathSignals.allocatedBytes()
        repeat(4_000) { rest.request(it % 700 < 350); rest.follow(pcm, block) }
        assertTrue("零分配", HotPathSignals.allocatedBytes() - before < 1_024)
    }
}
