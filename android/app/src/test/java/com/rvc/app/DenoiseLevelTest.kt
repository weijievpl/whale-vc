/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-130：降噪三档。装好就是 AI 档，没有模型时按轻度跑，界面说的和真正在跑的一致。 */
class DenoiseLevelTest {
    @get:Rule val folder = TemporaryFolder()

    @After fun restoreTheBus() {
        AudioMixBus.applyDenoise(DenoiseLevel.LIGHT, null, retry = true)
    }

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test fun aNewInstallStartsOnAiAndAnOldOffStaysOff() {
        assertEquals(DenoiseLevel.AI, DenoiseLevel.saved(null, lightWasOn = true))
        assertEquals("旧版里关掉过降噪的人，升级后仍是关", DenoiseLevel.OFF, DenoiseLevel.saved(null, lightWasOn = false))
        for (level in DenoiseLevel.entries) for (old in listOf(true, false)) assertEquals(level, DenoiseLevel.saved(level.pref, old))
        assertEquals("认不出的值当作没选过", DenoiseLevel.AI, DenoiseLevel.saved("ultra", lightWasOn = true))
        assertEquals(listOf("关闭", "轻度", "AI"), DenoiseLevel.entries.map { it.label })
    }

    @Test fun theNoteSaysWhatIsReallyRunning() {
        val ai = DenoiseState(DenoiseLevel.AI, model = DenoiseModel.READY)
        assertEquals("不处理，房间里的杂音会一起进变声", ai.copy(level = DenoiseLevel.OFF).note(gaveUp = false))
        assertEquals("内置，压住平稳的底噪", ai.copy(level = DenoiseLevel.LIGHT).note(gaveUp = true))
        assertEquals("键盘、风扇声也能压住，比轻度多 13 毫秒延迟", ai.note(gaveUp = false))
        assertEquals("没跑起来，已换回轻度；再点一下 AI 重试", ai.note(gaveUp = true))
        val missing = ai.copy(model = DenoiseModel.MISSING)
        assertEquals("模型还没下载（523 KB），先用轻度", missing.note(gaveUp = false))
        assertEquals("正在下载模型 40%，先用轻度", missing.copy(percent = 40).note(gaveUp = false))
        assertTrue("缺模型时才给下载按钮", missing.offersDownload)
        assertFalse(ai.offersDownload || missing.copy(level = DenoiseLevel.LIGHT).offersDownload || ai.copy(model = DenoiseModel.UNKNOWN).offersDownload)
        assertEquals("说明里的大小就是模型的真实大小", 523L, com.rvc.app.nativeengine.GtcrnAssets.SIZE / 1024)
    }

    /** T-238：转文件那个开关下面的一行，说的就是这一遍会怎么降噪；没用上想用的那一档就说一声。 */
    @Test fun theFilePageSaysHowTheFileIsCleaned() {
        val ai = DenoiseState(DenoiseLevel.AI, model = DenoiseModel.READY)
        assertEquals("先用 AI 降噪去掉杂音，再变声", ai.fileNote(follow = true))
        assertEquals("模型在不在还没看完，先不说没有", ai.fileNote(follow = true), ai.copy(model = DenoiseModel.UNKNOWN).fileNote(follow = true))
        assertEquals("AI 降噪的模型还没下载，先用轻度", ai.copy(model = DenoiseModel.MISSING).fileNote(follow = true))
        assertEquals("轻度不用模型", "先用轻度降噪去掉杂音，再变声", DenoiseState(DenoiseLevel.LIGHT, model = DenoiseModel.MISSING).fileNote(follow = true))
        assertEquals("实时变声的降噪关着，这里也不降噪", ai.copy(level = DenoiseLevel.OFF).fileNote(follow = true))
        for (level in DenoiseLevel.entries) assertEquals("不降噪，文件里的杂音会一起变声", ai.copy(level = level).fileNote(follow = false))

        for (level in DenoiseLevel.entries) assertEquals(null, DenoiseLevel.missed(level, level))
        assertEquals("AI 降噪没用上，这次用的是轻度", DenoiseLevel.missed(DenoiseLevel.AI, DenoiseLevel.LIGHT))
        assertEquals("AI 降噪没用上，这次没有降噪", DenoiseLevel.missed(DenoiseLevel.AI, DenoiseLevel.OFF))
        assertEquals("轻度降噪没用上，这次没有降噪", DenoiseLevel.missed(DenoiseLevel.LIGHT, DenoiseLevel.OFF))
    }

    /** T-224：「更多」收着的时候，那一行说的就是里面真的开着的。 */
    @Test fun theFoldedLineNamesWhatIsReallyOn() {
        val state = DenoiseState(DenoiseLevel.AI)
        assertEquals("装好就是这样", "开着：尾音收口", state.folded())
        val all = state.copy(speechOnly = true, ambient = .1f)
        assertEquals("开着：尾音收口、人声检测、环境音 10%", all.folded())
        assertEquals("降噪关了，环境音就没在起作用，不算开着", "开着：尾音收口、人声检测", all.copy(level = DenoiseLevel.OFF).folded())
        assertEquals("尾音收口、人声检测、环境音，都关着", state.copy(tailGate = false).folded())
        assertEquals("关", state.ambientText)
        assertEquals("和开关行上的叫法一致", listOf("人声检测", "环境音"), listOf("Silero VAD", "RNNoise 残差环境音").map(UserFacingLabels::audioModuleTitle))
    }

    @Test fun theFuseTripsOnlyOnALastingOverload() {
        val block = 960
        val blockNs = 20_000_000L
        val fine = LoadFuse()
        assertTrue("三成的负载跑多久都没事", (0 until 5_000).none { fine.onBlock(blockNs * 3 / 10, block) })
        assertEquals(.3f, fine.share, .001f)
        assertFalse("偶尔卡 100 ms 不算", fine.onBlock(100_000_000L, block))
        val slow = LoadFuse()
        fun blocksUntilTrip() = generateSequence(1) { it + 1 }.first { slow.onBlock(blockNs * 7 / 10, block) }
        val first = blocksUntilTrip()
        assertTrue("七成负载，$first 块后让路", first in 50..100)
        slow.reset()
        assertEquals("重试时重新计时", first, blocksUntilTrip())
        assertFalse("空块不参与", slow.apply { reset() }.onBlock(blockNs, 0))
    }

    @Test fun withoutAWorkingModelTheLightDenoiserRuns() {
        assertEquals("还没下载", DenoiseLevel.LIGHT, AudioMixBus.applyDenoise(DenoiseLevel.AI, null))
        assertTrue(AudioMixBus.lightDenoise && !AudioMixBus.gtcrnEnabled && !AudioMixBus.aiDenoiserGaveUp)
        assertEquals("轻度 | 尾音收口=开", AudioMixBus.describeDenoise())
        val broken = folder.newFile("gtcrn_simple.onnx").apply { writeText("not a model") }
        assertEquals("模型是坏的", DenoiseLevel.LIGHT, AudioMixBus.applyDenoise(DenoiseLevel.AI, broken))
        assertTrue("记下来，界面据此说明", AudioMixBus.aiDenoiserGaveUp && AudioMixBus.lightDenoise && !AudioMixBus.gtcrnEnabled)
        assertEquals("AI 没跑起来，已换回轻度 | 尾音收口=开", AudioMixBus.describeDenoise())
        AudioMixBus.applyDenoise(DenoiseLevel.AI, null, retry = true)
        assertFalse("用户再点一次才重试", AudioMixBus.aiDenoiserGaveUp)
        AudioMixBus.abandonAiDenoiser()
        assertTrue(AudioMixBus.aiDenoiserGaveUp)
        assertEquals(DenoiseLevel.OFF, AudioMixBus.applyDenoise(DenoiseLevel.OFF, null))
        assertFalse(AudioMixBus.lightDenoise)
    }

    @Test fun theSessionPreparesItBeforeTheRealtimeThreadsStart() {
        val preview = src("AppAudioPreview.kt")
        val prepared = preview.indexOf("timeline.step(\"降噪\") { core.prepareDenoise() }")
        assertTrue(prepared in 0 until preview.indexOf("val capture = Thread({"))
        val live = preview.substringAfter("val capture = Thread({")
        assertFalse("实时线程上不读模型", live.contains("prepareDenoise(") || live.contains("applyDenoise("))
        assertTrue("跟不上就让路", live.contains("if (!AudioMixBus.isDpdfActive() && AudioMixBus.aiDenoiseLoad.onBlock(aiNs, n)) {"))
        assertTrue("空闲时先备好", src("nativeengine/EngineWarmUp.kt").contains("WarmStart.Step(\"降噪\") { core.prepareDenoise().label }"))
        val core = src("RvcCore.kt")
        assertTrue(core.contains("DenoiseLevel.saved(prefs.getString(DenoiseLevel.KEY, null), rnNoiseEnabled())"))
        assertTrue("尾音收口默认开", core.contains("prefs.getBoolean(com.rvc.app.audio.TailGate.KEY, true)"))
    }

    @Test fun oneTapDownloadBringsTheAiModelButNeverFailsBecauseOfIt() {
        val oneTap = src("RvcViewModel.kt").substringAfter("fun downloadAllRequiredBaseModels() {").substringBefore("\n    }\n")
        val required = oneTap.indexOf("val success = withContext(Dispatchers.IO) {")
        val extra = oneTap.indexOf("val denoiseReady = !success || denoise.fetch()")
        assertTrue("先下必备的两个，再取这个小的", required in 0 until extra)
        assertFalse("AI 降噪拿不到不算失败", oneTap.substring(extra).contains("success = "))
        assertTrue(oneTap.contains("必备资源已就绪；AI 降噪没下载成功，先用轻度降噪"))
        assertEquals("成功但要留意，不标成错误", NoticeTone.SUCCESS, NoticePolicy.classify("必备资源已就绪；AI 降噪没下载成功，先用轻度降噪"))
    }
}
