package com.rvc.app

import com.rvc.app.nativeengine.HostNativeBuild
import com.rvc.app.nativeengine.LoopbackKernel
import java.io.File
import java.util.Random
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-142：用声音量延迟。提示音与定位用出货的 C++，手机是造出来的：声卡按固定节拍取声音，线程随机晚醒，
 * 延迟多少事先知道，看量出来差多少。真机上的数要等真机验证。
 */
class LatencyMeterTest {
    private fun note(text: String) = HostNativeBuild.note("[T-142 声学回环] $text")
    private fun src(path: String) = File("src/main/java/com/rvc/app/$path").readText().replace("\r\n", "\n")

    private fun tone(): FloatArray {
        HostNativeBuild.load()
        return LoopbackKernel.tone(0.6f)
    }

    /**
     * 一台假手机，全用算的时间，不真的等。[outMs] = 取走之后到出声，[inMs] = 进麦克风到能读；
     * [pull] = 系统一次取多少个采样。应当量出 outMs + inMs + 一次取的那么多。
     */
    private class Phone(val outMs: Double, val inMs: Double, val pull: Int, val capacity: Int = 9_600, seed: Long = 1) {
        private val r = Random(seed)
        private val firstPull = 40.0 + r.nextDouble() * 20
        private val micStart = 5.0 + r.nextDouble() * 20
        val phoneMs = outMs + inMs + pull / 48.0
        var loopMs = 0.0

        /** 多数时候几毫秒内醒，偶尔被晾几十毫秒。 */
        private fun late(): Double = if (r.nextInt(25) == 0) 25 + 30 * r.nextDouble() else 0.05 + 3 * r.nextDouble()
        private fun taken(at: Double): Long = if (at < firstPull) 0 else (floor((at - firstPull) / (pull / 48.0)).toLong() + 1) * pull
        private fun nanos(ms: Double) = 7_000_000_000_000L + (ms * 1e6).toLong()

        fun play(tally: LoopTally, tone: FloatArray, gain: Float, noise: Double, underruns: (Int) -> Int = { 0 }) {
            val block = LoopTally.BLOCK
            var now = 0.0
            var handed = 0.0
            for (b in 0 until 110) {
                if (b == LoopTally.TONE_BLOCK) {
                    handed = now
                    tally.onHanding(nanos(now))
                }
                // 缓冲满着就等到系统取走一次。
                val need = (b + 1L) * block - capacity
                var free = now
                if (need > 0) free = max(now, firstPull + ((need + pull - 1) / pull - 1) * (pull / 48.0))
                now = free + late()
                tally.onWritten(b, taken(now), nanos(now), underruns(b))
            }
            var read = 0.0
            for (b in 0 until LoopTally.RECORD_BLOCKS) {
                read = max(read, micStart + (b + 1) * 20.0) + late()
                tally.onRead(b, nanos(read))
            }
            // 提示音第一个采样出声的时刻 → 它落在录音的第几个采样。
            val heardAt = firstPull + LoopTally.TONE_BLOCK * 20.0 + outMs
            val at = (heardAt + inMs - micStart) * 48
            loopMs = micStart + at / 48 - handed
            val whole = floor(at).toInt()
            val part = (at - whole).toFloat()
            for (i in tally.recording.indices) tally.recording[i] = (noise * r.nextGaussian()).toFloat()
            // 两点插值：高频略小一点，位置不偏。
            for (i in 0..tone.size) {
                val here = if (i < tone.size) tone[i] else 0f
                val before = if (i > 0) tone[i - 1] else 0f
                val to = whole + i
                if (to in tally.recording.indices) tally.recording[to] += gain * (here * (1 - part) + before * part)
            }
        }
    }

    private fun measured(result: LoopResult): LoopReading {
        if (result is LoopResult.Refused) throw AssertionError("没量成：${result.why}")
        return (result as LoopResult.Measured).reading
    }

    @Test fun theShippedKernelPassesItsOwnCheckAndTheSanitizers() {
        HostNativeBuild.load()
        assertTrue("上岗自检", LoopbackKernel.selfCheck())
        assertNull("录音太短", LoopbackKernel.find(FloatArray(20_000), 20_000))
        assertNull("声称的长度比数组长", LoopbackKernel.find(FloatArray(60_000), 60_001))
        assertNull("坏样本", LoopbackKernel.find(FloatArray(60_000) { if (it == 9) Float.NaN else 0f }, 60_000))
        assertNotNull(LoopbackKernel.find(FloatArray(LoopbackKernel.MAX_RECORDING), LoopbackKernel.MAX_RECORDING))
        assertTrue("一次测量的录音放得进去", LoopTally.RECORD_BLOCKS * LoopTally.BLOCK <= LoopbackKernel.MAX_RECORDING)
        assertEquals("提示音是整块", LoopbackKernel.TONE_SAMPLES, LoopTally.TONE_BLOCKS * LoopTally.BLOCK)
        val (exit, log) = HostNativeBuild.runSanitizedLoopbackSelfTest()
        assertEquals(log, 0, exit)
        log.lines().filter { it.isNotBlank() }.forEach(::note)
        assertTrue(log, log.contains("loopback meter selftest OK"))
    }

    /** 线程随便怎么晚醒，量出来的和真值差不到 1 毫秒。 */
    @Test fun theLatencyIsRightToTheMillisecondHoweverLateTheThreadsWake() {
        val tone = tone()
        var worstPhone = 0.0
        var worstLoop = 0.0
        var runs = 0
        for ((outMs, inMs) in listOf(8.0 to 6.0, 23.4 to 17.7, 61.0 to 48.0, 180.0 to 95.5)) {
            for (pull in listOf(96, 192, 960, 1_920)) for (seed in 1L..4L) {
                val phone = Phone(outMs, inMs, pull, seed = seed)
                val tally = LoopTally()
                phone.play(tally, tone, gain = 0.1f, noise = 0.003)
                val r = measured(tally.result())
                worstPhone = max(worstPhone, abs(r.phoneMs - phone.phoneMs))
                worstLoop = max(worstLoop, abs(r.loopMs - phone.loopMs))
                runs++
            }
        }
        note("造出来的手机 $runs 台：手机本身最多差 ${"%.2f".format(worstPhone)} ms，含播放缓冲最多差 ${"%.2f".format(worstLoop)} ms")
        assertTrue("手机本身差 $worstPhone", worstPhone <= 1.0)
        assertTrue("合计差 $worstLoop", worstLoop <= 1.0)
    }

    @Test fun ourOwnQueueIsNotBlamedOnThePhone() {
        val tone = tone()
        val readings = listOf(4_800, 9_600, 19_200).map { capacity ->
            val phone = Phone(30.0, 20.0, 960, capacity, seed = 3)
            LoopTally().also { phone.play(it, tone, 0.1f, 0.002) }.result().let(::measured)
        }
        assertTrue("手机本身不随缓冲变：${readings.map { it.phoneMs }}", readings.all { abs(it.phoneMs - 70f) <= 1f })
        val queued = readings.map { it.queuedMs }
        assertTrue("缓冲大一倍，排队久一倍：$queued", queued[1] - queued[0] in 60f..140f && queued[2] - queued[1] in 140f..260f)
    }

    @Test fun ifInDoubtItSaysSo() {
        val tone = tone()
        fun why(gain: Float, noise: Double, underruns: (Int) -> Int = { 0 }): LoopRefusal? {
            val tally = LoopTally()
            Phone(30.0, 20.0, 960).play(tally, tone, gain, noise, underruns)
            return (tally.result() as? LoopResult.Refused)?.why
        }
        assertNull("正常", why(0.1f, 0.003))
        assertEquals("没有提示音，只有噪声", LoopRefusal.NOT_HEARD, why(0f, 0.05))
        assertEquals("全是零：麦克风被别的应用占着", LoopRefusal.NOT_HEARD, why(0f, 0.0))
        assertEquals("比噪声小太多", LoopRefusal.NOT_HEARD, why(0.002f, 0.05))
        assertEquals("放的时候断过", LoopRefusal.UNSTEADY, why(0.1f, 0.003) { if (it > 40) 1 else 0 })
        val nothing = LoopTally()
        tone.copyInto(nothing.recording, 40_000)
        assertEquals("听到了，但没有时间可对", LoopRefusal.UNSTEADY, (nothing.result() as LoopResult.Refused).why)
        val backwards = LoopTally()
        for (b in 0 until 100) {
            backwards.onRead(b, b * 20_000_000L)
            backwards.onWritten(b, (b + 1L) * 960, 5_000_000_000L + b * 20_000_000L, 0)
        }
        tone.copyInto(backwards.recording, 40_000)
        assertEquals("还没放就录到", LoopRefusal.UNSTEADY, (backwards.result() as LoopResult.Refused).why)
    }

    /** 真的两个线程一录一放，时间快进 8 倍；读到的就是 [behind] 个采样之前写进去的。 */
    private class FastLine(val behind: Int = 14_400, val stuck: Boolean = false) : LoopLine {
        private val begin = System.nanoTime()
        private val written = FloatArray(200 * LoopTally.BLOCK)
        @Volatile private var wrote = 0
        private var reads = 0
        @Volatile var aborted = false
        private fun waitUntil(ms: Double): Boolean {
            while (!aborted && nanos() / 1e6 < ms) Thread.sleep(0, 200_000)
            return !aborted
        }

        override fun read(into: FloatArray): Boolean {
            if (stuck) waitUntil(1e9)
            if (!waitUntil((reads + 1) * 20.0)) return false
            val from = reads * LoopTally.BLOCK - behind
            val ready = wrote * LoopTally.BLOCK
            for (i in into.indices) into[i] = if (from + i in 0 until ready) written[from + i] * 0.2f else 0f
            reads++
            return true
        }

        override fun write(pcm: FloatArray): Boolean {
            if (!waitUntil((wrote + 1) * 20.0 - 200.0)) return false
            pcm.copyInto(written, wrote * LoopTally.BLOCK)
            wrote++
            return true
        }

        override fun played(): Long = floor(nanos() / 20e6).toLong() * LoopTally.BLOCK
        override fun underruns() = 0
        override fun nanos(): Long = (System.nanoTime() - begin) * 8
        override fun abort() { aborted = true }
    }

    @Test fun twoRealThreadsMeasureAndNeitherIsLeftBehind() {
        val tone = tone()
        val r = measured(LatencyMeter.measure(FastLine(), tone))
        // 录音里晚了 300 ms；第 n 个采样在第 n / 48 ms 被取走。快进 8 倍，晚醒 1 ms 就是 8 ms。
        assertTrue("量到 ${r.phoneMs}", abs(r.phoneMs - 300f) < 40f)
        val line = FastLine(stuck = true)
        val from = System.nanoTime()
        val refused = LatencyMeter.measure(line, tone, giveUpMs = 300)
        assertEquals(LoopRefusal.FAILED, (refused as LoopResult.Refused).why)
        assertTrue(line.aborted && TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - from) < 5_000)
        assertFalse("线程都收了", Thread.getAllStackTraces().keys.any { it.isAlive && it.name.startsWith("loopback-") })
    }

    @Test fun thePageKeepsWhatWasHeardApartFromWhatWasCounted() {
        val reading = LoopReading(57.6f, 203.2f, 0.71f, 14.2f, 0.02f)
        val fresh = LatencyMeterUi()
        assertEquals("用声音量一次", fresh.action)
        assertTrue(fresh.lines.isEmpty() && fresh.hint.contains("拔掉耳机"))
        assertEquals("正在量…", fresh.copy(measuring = true).action)
        val before = fresh.copy(reading = reading)
        assertEquals(listOf("手机本身" to "58 ms", "播放缓冲" to "203 ms", "开耳返时一共" to "—"), before.lines.map { it.label to it.value })
        val after = before.copy(voiceMs = 640)
        assertEquals("约 0.90 秒", after.lines.last().value)
        assertTrue("说清楚哪个是声音量的、哪个是算的", after.lines[0].note.contains("用声音量的") && after.lines[2].note.contains("算"))
        assertEquals("再量一次", after.action)
        assertEquals(LoopRefusal.MUTED.words, after.copy(refusal = LoopRefusal.MUTED.words).hint)
        assertEquals("手机本身 57.6 ms，自己的播放缓冲 203.2 ms，合计 260.8 ms（提示音信噪比 0 dB，比别处像 14 倍，三声相差 0.02 ms）", reading.describe())
        assertEquals(reading, LoopReading.restore(reading.save()))
        for (broken in listOf(null, "", "1|2", "a|b|c|d|e", "1|2|3|4|NaN")) assertNull(LoopReading.restore(broken))
        assertTrue("一模一样也不会除以零", reading.copy(likeness = 1f).snrDb in 30..60)
    }

    /** 量的时候和变声用同一套录放参数，否则量出来的不是变声时的延迟。 */
    @Test fun theMeterOpensTheSameLinesAsTheLiveSession() {
        val live = src("AppAudioPreview.kt")
        val meter = src("LoopbackDevice.kt")
        for (same in listOf(".setUsage(AudioAttributes.USAGE_MEDIA)", ".setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)", ".setTransferMode(AudioTrack.MODE_STREAM)", "core.captureEncoding()", "core.captureAudioSource()")) {
            assertTrue(same, live.contains(same) && meter.contains(same))
        }
        assertTrue(live.contains(".setBufferSizeInBytes(maxOf(outMin * 2, OUTPUT_RATE / 5 * 4))") && meter.contains(".setBufferSizeInBytes(maxOf(outMin * 2, RATE / 5 * 4))"))
        assertTrue(live.contains(".setBufferSizeInBytes(maxOf(inMin * 2, INPUT_BLOCK * 8 * 4))") && meter.contains(".setBufferSizeInBytes(maxOf(inMin * 2, LoopTally.BLOCK * 8 * 4))"))
        assertTrue(live.contains("INPUT_BLOCK = 960") && LoopTally.BLOCK == 960)
        assertTrue("和变声互斥，量完一定放开", meter.contains("PreviewSession.acquireExclusiveLease(PreviewSession.LATENCY_HOLDER)") && meter.substringAfter("} finally {").contains("device?.release()\n                lease.close()"))
        assertTrue("不从喇叭出声就不量", meter.contains("AudioDeviceInfo.TYPE_BUILTIN_SPEAKER"))
    }

    @Test fun theLeaseKeepsTheVoiceOffWhileMeasuring() {
        PreviewSession.resetForTest()
        val lease = checkNotNull(PreviewSession.acquireExclusiveLease(PreviewSession.LATENCY_HOLDER))
        assertNull(PreviewSession.beginIfNoDiag())
        assertEquals("延迟测量还没结束，请等它完成再开启变声", PreviewSession.busyMessage())
        lease.close()
        assertNotNull(PreviewSession.beginIfNoDiag())
        assertNull("正在变声时量不了", PreviewSession.acquireExclusiveLease(PreviewSession.LATENCY_HOLDER))
        PreviewSession.resetForTest()
    }

    @Test fun theKernelStaysInTheExistingLibraryAndOffTheRealtimeThreads() {
        fun code(rel: String) = HostNativeBuild.appFile(rel).readText().replace("\r\n", "\n")
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), "").replace(Regex("//[^\\n]*"), "")
        val kernel = code("src/main/cpp/whale_loopback_meter.hpp")
        for (banned in listOf("malloc", "calloc", "std::vector", "std::string", "std::unique_ptr", "std::function", "std::mutex", "throw ", "jni.h", "static ")) {
            assertFalse("内核不得使用 $banned", kernel.contains(banned))
        }
        assertTrue(kernel.contains("kToneSamples = 24'000;") && kernel.contains("kFftBits = 17;") && kernel.contains("kScratch = 5 * kFft;"))
        val names = listOf("nativeTone", "nativeFind")
        assertEquals(names, Regex("external fun (\\w+)\\(").findAll(code("src/main/java/com/rvc/app/nativeengine/LoopbackKernel.kt")).map { it.groupValues[1] }.toList())
        assertEquals(names, Regex("Java_com_rvc_app_nativeengine_LoopbackKernel_(\\w+)\\(").findAll(code("src/main/cpp/whale_audio_hotpath_jni.cpp")).map { it.groupValues[1] }.toList())
        for (live in listOf("AppAudioPreview.kt", "nativeengine/NativeRvcEngine.kt")) {
            for (name in listOf("LoopbackKernel", "LoopbackDevice", "LatencyMeter")) assertFalse("变声的线程不碰它：$live $name", src(live).contains(name))
        }
        val vm = src("RvcViewModel.kt")
        assertTrue(vm.contains("withContext(Dispatchers.IO) { LoopbackDevice.measure(getApplication(), core) }"))
        assertTrue("诊断报告里有", vm.substringAfter("fun buildTelemetryReportMarkdown()").substringBefore("\n    }\n").contains("append(\"- 声学回环: \")"))
        val page = src("GlassSettingsScreen.kt").substringAfter("SectionLabel2(\"诊断\")").substringBefore("title = \"记录运行数据\"")
        assertTrue("设置 → 诊断 → 延迟", page.contains("LatencyMeterBlock(vm)"))
        val engine = src("nativeengine/NativeRvcEngine.kt")
        assertTrue(engine.contains("val now = lagMs + queued + (XF_FR + config.tier.ahead) * UPP / 48f") && engine.contains("noteVoiceDelay(monoLag)"))
    }
}
