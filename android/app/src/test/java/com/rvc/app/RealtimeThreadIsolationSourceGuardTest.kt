package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** PR-D3C 源码守卫：实时采集 / 播放线程上不得出现同步 Binder、文件 IO、逐块分配与长锁争抢。 */
class RealtimeThreadIsolationSourceGuardTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }

    private fun body(text: String, start: String, end: String) = text.substringAfter(start).substringBefore(end)

    @Test fun resamplerStateIsSingleWriterWithDeferredReset() {
        val resampler = src("RvcResampler.kt")
        val objectLevel = resampler.substringAfter("object RvcResampler {").substringBefore("class Stream {")
        assertFalse("object 级不得再有可变重采样状态", objectLevel.contains("private var"))
        assertTrue(resampler.contains("if (resetRequest.consume())"))
        assertTrue("扩展缓冲只在更大块时增长", resampler.contains("if (ext.size < n + HISTORY) ext = FloatArray(n + HISTORY)"))
        val vm = src("VirtualMicEngine.kt")
        assertFalse(vm.contains("RvcResampler.reset()"))
        assertTrue(vm.contains("injectResampler.requestReset()"))
    }

    @Test fun writeRvcOutputIsAllocationAndIoFree() {
        val vm = src("VirtualMicEngine.kt")
        val write = body(vm, "fun writeRvcOutput(", "/** 注入写点序号")
        assertTrue(write.contains("injectResampler.processInto(src, src.size, srcRate, gain, dst)"))
        assertTrue(write.contains("sink?.write(dst, 0, count)"))
        assertTrue(write.contains("injectTraceRecorder.record("))
        assertFalse(write.contains("appendText"))
        assertFalse(write.contains("java.io.File"))
        assertFalse("trace 字符串不得在实时线程拼接", write.contains("\\\"seq\\\""))
        // 唯一的数组分配是“遇到更大块时增长一次”的复用缓冲。
        assertTrue(write.contains("if (injectPcm.size < need) injectPcm = ShortArray(need)"))
        assertFalse(write.contains("RvcResampler.process("))
    }

    @Test fun shizukuPlaybackNeverTransactsBinderDirectly() {
        val vm = src("VirtualMicEngine.kt")
        assertTrue(vm.contains("currentSink = ShizukuPushWriter("))
        assertTrue(vm.contains("inner = BinderInjectSink(WhaleShizukuLauncher, gen)"))
        assertTrue(vm.contains("stillCurrent = { currentGen == gen }"))
        assertFalse(vm.contains("currentSink = BinderInjectSink("))
        val writer = src("inject/ShizukuPushWriter.kt")
        val produce = body(writer, "override fun write(pcm: ShortArray, offset: Int, len: Int): Int {", "internal fun pumpOnce()")
        assertFalse("生产者不得调用内层 sink", produce.contains("inner."))
        assertTrue(writer.contains("override fun isRunning(): Boolean = !released && !dead"))
        val launcher = src("inject/WhaleShizukuLauncher.kt")
        val push = body(launcher, "override fun livePush(pcm: ShortArray, offset: Int, len: Int): Boolean {", "private val pushScratchLock")
        assertTrue(push.contains("it.writeByteArray(bytes, 0, need)"))
        assertFalse(push.contains("ByteArray(pcm.size * 2)"))
    }

    @Test fun captureLoopUsesNoIpcBinderLiveness() {
        val preview = src("AppAudioPreview.kt")
        assertFalse(preview.contains("WhaleShizukuLauncher.isBound()"))
        assertTrue(preview.contains("shizukuBound = WhaleShizukuLauncher.isBoundNoIpc()"))
        val launcher = src("inject/WhaleShizukuLauncher.kt")
        assertTrue(launcher.contains("fun isBoundNoIpc(): Boolean = binder?.isBinderAlive == true"))
    }

    @Test fun denoiserAndVadHandlesAreLockFreeOnTheCaptureThread() {
        val bus = src("AudioMixBus.kt")
        assertFalse("采集线程不得再与模型加载争 AudioMixBus 的 @Synchronized", Regex("@Synchronized\\s+fun\\s+(processGtcrn|enable|load|disable|resetDpdf|flushDpdf)").containsMatchIn(bus))
        val process = body(bus, "fun processGtcrn(", "fun flushDpdf(")
        assertTrue(process.contains("dpdfSlot.use"))
        assertTrue(process.contains("gtcrnSlot.use"))
        assertTrue(process.contains("if (dpdfReset.consume()) d.reset()"))
        assertTrue(process.contains("if (gtcrnReset.consume()) g.reset()"))
        // T-130：处理失败时采集线程只改标志，不进 configLock（配置线程可能正拿着它加载模型）。
        val giveUp = body(bus, "fun abandonAiDenoiser()", "fun aiDenoiserLatency()")
        assertTrue(giveUp.contains("gtcrnEnabled = false") && !giveUp.contains("synchronized") && !giveUp.contains(".clear()"))
        val capture = body(src("AppAudioPreview.kt"), "val capture = Thread({", "val playback = Thread({")
        assertTrue(capture.contains("AudioMixBus.abandonAiDenoiser()"))
        assertFalse(capture.contains("AudioMixBus.disableGtcrn()"))
        assertTrue("出过错的句柄重新启用时换新", bus.contains("if (gtcrnSlot.use { !it.failed } != true) gtcrnSlot.install("))
        val vad = body(bus, "fun loadVadModel(", "fun requestSessionReset()")
        assertTrue(vad.contains("vadSlot.install(adapter)"))
        assertFalse("IO 线程不得直接 close 旧 VAD 或同步重置门控", vad.contains(".close()") || vad.contains("installPredictor"))
        assertTrue(bus.contains("vadSlot.use { it.probability(input, state, rate) } ?: Float.NaN"))
    }

    @Test fun rackProcessDoesNotTakeTheLifecycleLock() {
        val rack = src("EchidnaRack.kt")
        assertTrue(rack.contains("private val engine = QuiescentSlot<Long> { h -> nativeDestroy(h) }"))
        // 只匹配真正的注解（行首），不误伤注释里提到的 `@Synchronized` 字样。
        assertFalse(Regex("^\\s*@Synchronized", RegexOption.MULTILINE).containsMatchIn(rack))
        val process = body(rack, "fun process(", "fun release()")
        assertTrue(process.contains("engine.use"))
        assertFalse(process.contains("synchronized"))
    }

    /** 审查 B06 / B07：采集与播放线程体内不得同步拉取 shell 麦、不得逐块新建数组；推理线程不再复制 hop。 */
    @Test fun captureAndPlaybackLoopsNeitherPullBinderNorAllocatePerBlock() {
        val preview = src("AppAudioPreview.kt").replace("\r\n", "\n")
        val capture = body(preview, "val capture = Thread({", "val playback = Thread({")
        val playback = body(preview, "val playback = Thread({", "}, \"rvc-playback\")")
        assertFalse("采集线程不得同步拉取 shell 麦", capture.contains("WhaleShizukuLauncher.pullShellMic("))
        for ((name, text) in listOf("capture" to capture, "playback" to playback)) {
            for (banned in listOf("FloatArray(", "ShortArray(", "ByteArray(", ".copyOf(", "copyOfRange(", "arrayOf(", "listOf(", "mapOf(")) {
                assertFalse("$name 线程不得逐块分配：$banned", text.contains(banned))
            }
        }
        assertFalse("推理线程不再逐块复制 hop（每标准块 57,600 B）", preview.contains("hop.copyOf()"))
        assertTrue(preview.contains("hops.whole()?.let { engine.submitHop(it, "))
    }

    @Test fun sessionResetIsRequestedOnlyByTheOwningSession() {
        val preview = src("AppAudioPreview.kt")
        val claim = body(preview, "PreviewSession.publishIfOwner(sid) { globalCaptureResources.claim(sid) }", "if (androidx.core.content.ContextCompat")
        assertTrue(claim.contains("AudioMixBus.requestSessionReset()"))
        val helper = body(preview, "private fun releaseGlobalCaptureResources(sid: Int)", "\n    }")
        assertTrue(helper.contains("AudioMixBus.requestSessionReset()"))
        assertTrue(helper.contains("globalCaptureResources.releaseIfOwner(sid)"))
        val bus = src("AudioMixBus.kt")
        val reset = body(bus, "fun requestSessionReset() {", "}")
        assertTrue(reset.contains("vad.requestReset()") && reset.contains("ambient.requestReset()") && reset.contains("dpdfReset.request()"))
        assertTrue("上一次会话停在 AI 降噪里的声音不能带进下一次", reset.contains("gtcrnReset.request()"))
        assertTrue("上一次说话的音量不影响下一次收尾音", reset.contains("tailGate.requestReset()"))
    }

    /** T-130：三种降噪的输出都比原声晚，环境音必须按各自的延迟配对，否则会混进没变声的原声。 */
    @Test fun ambienceIsPairedWithEachDenoisersOwnDelay() {
        val capture = body(src("AppAudioPreview.kt"), "val capture = Thread({", "val playback = Thread({")
        assertTrue(capture.contains("AudioMixBus.captureRawResidual(rawCopy, n, gtcrnOut, n, AudioMixBus.aiDenoiserLatency())"))
        assertTrue(capture.contains("AudioMixBus.captureRawResidual(rawCopy, n, rnnOut, m, RNNoiseDenoiser.LATENCY_SAMPLES)"))
        // 没开降噪时原声减自己，环境音是全静音，但照样往前走：停在原地的话，播放端会把同一小段来回重放。
        assertTrue(capture.contains("AudioMixBus.captureRawResidual(captureBuf, n, captureBuf, n, 0)"))
        assertEquals("没有第四处调用", 3, Regex("captureRawResidual\\(").findAll(capture).count())
        val latency = body(src("AudioMixBus.kt"), "fun aiDenoiserLatency()", "fun flushDpdf(")
        assertTrue(latency.contains("if (dpdfActive)") && latency.contains("DpdfDenoiser.LATENCY_SAMPLES") && latency.contains("GtcrnDenoiser.LATENCY_SAMPLES"))
        assertTrue("换回轻度降噪前先清掉停在里面的旧声音", capture.contains("if (rnnStale) { rnn.reset(); rnnHeld.reset(); rnnStale = false }"))
    }
}
