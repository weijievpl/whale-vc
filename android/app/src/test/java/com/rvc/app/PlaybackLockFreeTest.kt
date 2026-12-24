package com.rvc.app

import com.rvc.app.nativeengine.AudioTimelineTelemetry
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 复审 #4：默认开启的遥测在播放 / 采集块上不取锁；Oboe 故障收尾移出播放线程且先停旧输出再启用本机。 */
class PlaybackLockFreeTest {
    private fun src(rel: String): String = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private fun waitUntil(timeoutMs: Long = 3_000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return true
            Thread.sleep(2)
        }
        return cond()
    }

    @Test fun concurrentSummariesSeeConsistentSnapshotsWhileTheWriterRuns() {
        val t = AudioTimelineTelemetry(capacity = 8)
        val stop = AtomicBoolean(false)
        val bad = AtomicInteger()
        val reads = AtomicInteger()
        val readers = (0 until 2).map {
            Thread {
                var last = 0L
                while (!stop.get()) {
                    val s = t.summary(recentLimit = 0)
                    // 写者每个量子都记一次欠载、一次采集读：一致快照里两组计数必然相等且单调。
                    if (s.playback.ringUnderruns != s.playback.quanta || s.playback.quanta < last) bad.incrementAndGet()
                    if (s.capture.shortOrZeroReads != s.capture.reads) bad.incrementAndGet()
                    last = s.playback.quanta
                    reads.incrementAndGet()
                }
            }.apply { start() }
        }
        val writer = Thread {
            repeat(200_000) { i ->
                t.recordPlaybackQuantum(ringUnderran = true, workUs = i % 30_000, gapUs = 20_000, outRingMs = 50)
                t.recordCaptureBlock(samplesRead = 0, expectedSamples = 960, silent = true, echoTriggered = false, dspUs = 100)
                if ((i and 255) == 0) Thread.yield()
            }
        }
        writer.start()
        writer.join(20_000)
        stop.set(true)
        readers.forEach { it.join(5_000) }
        assertTrue(reads.get() > 0)
        assertEquals("快照不得拼出写到一半的计数", 0, bad.get())
        val final = t.summary()
        assertEquals(200_000L, final.playback.quanta)
        assertEquals(200_000L, final.capture.reads)
    }

    @Test fun aReaderThatNeverFindsAGapFallsBackToTheLastWholeSnapshot() {
        fun AudioTimelineTelemetry.setLong(name: String, value: (Long) -> Long) {
            val field = AudioTimelineTelemetry::class.java.getDeclaredField(name).apply { isAccessible = true }
            field.setLong(this, value(field.getLong(this)))
        }
        // 把写者定格在「写到一半」：序号停在奇数，成对的两个计数只推进了前一个。
        fun AudioTimelineTelemetry.freezeMidWrite() {
            setLong("pbSeq") { it + 1 }
            setLong("pbQuanta") { 99L }
            setLong("capSeq") { it + 1 }
            setLong("capReads") { 99L }
        }
        fun AudioTimelineTelemetry.counts() = summary(recentLimit = 0).let {
            listOf(it.playback.quanta, it.playback.ringUnderruns, it.capture.reads, it.capture.shortOrZeroReads)
        }

        val fresh = AudioTimelineTelemetry(capacity = 8)
        fresh.freezeMidWrite()
        assertEquals("还没有过完整快照时报零", listOf(0L, 0L, 0L, 0L), fresh.counts())

        val t = AudioTimelineTelemetry(capacity = 8)
        repeat(5) {
            t.recordPlaybackQuantum(ringUnderran = true, workUs = 1_000, gapUs = 20_000, outRingMs = 40)
            t.recordCaptureBlock(samplesRead = 0, expectedSamples = 960, silent = true, echoTriggered = false, dspUs = 100)
        }
        assertEquals(listOf(5L, 5L, 5L, 5L), t.counts())
        t.freezeMidWrite()
        assertEquals("宁可旧一点，也不拼出写到一半的计数", listOf(5L, 5L, 5L, 5L), t.counts())
        t.reset()
        assertEquals("重置之前的旧快照不再作数", listOf(0L, 0L, 0L, 0L), t.counts())
    }

    @Test fun aCrossThreadResetIsOnlyRequestedAndAppliedByTheWriter() {
        val t = AudioTimelineTelemetry(capacity = 8)
        repeat(5) { t.recordPlaybackQuantum(ringUnderran = false, workUs = 1_000, gapUs = 20_000, outRingMs = 40) }
        val resetter = Thread { t.reset() }
        resetter.start(); resetter.join()
        assertEquals("请求未应用前读端报零", 0L, t.summary().playback.quanta)
        t.recordPlaybackQuantum(ringUnderran = false, workUs = 2_000, gapUs = 20_000, outRingMs = 45)
        val s = t.summary().playback
        assertEquals("写者下一次写入时清零后再计数", 1L, s.quanta)
        assertEquals(2_000, s.maxWorkUs)
        assertEquals(45, s.minOutRingMs)
        val body = src("nativeengine/AudioTimelineTelemetry.kt")
        for (fn in listOf("fun recordPlaybackQuantum(", "fun recordCaptureBlock(")) {
            val section = body.substringAfter(fn).substringBefore("\n    }\n")
            assertFalse("$fn 不得取锁", section.contains("synchronized"))
        }
        assertFalse(body.contains("playbackLock") || body.contains("captureLock"))
    }

    @Test fun oboeHandoverStopsAndClosesTheOldOutputBeforeEnablingLocalAndRunsOnce() {
        val order = Collections.synchronizedList(ArrayList<String>())
        val threads = Collections.synchronizedList(ArrayList<String>())
        val h = OutputFaultHandover(object : OutputFaultHandover.Steps {
            override fun stopOld() { order += "stop"; threads += Thread.currentThread().name }
            override fun closeOld() { order += "close" }
            override fun enableLocal() { order += "enable" }
            override fun report() { order += "report" }
        })
        assertTrue(h.request())
        assertFalse("同一会话只交接一次", h.request())
        assertTrue(waitUntil { h.done && order.size == 4 })
        assertEquals(listOf("stop", "close", "enable", "report"), order.toList())
        assertEquals("收尾不在调用线程上做", listOf("rvc-output-handover"), threads.toList())
        assertFalse(h.pending)
    }

    @Test fun aHungOldOutputNeverBlocksThePlaybackThreadAndFailuresStillComplete() {
        val gate = CountDownLatch(1)
        val enabled = AtomicBoolean(false)
        val h = OutputFaultHandover(object : OutputFaultHandover.Steps {
            override fun stopOld() { gate.await(); throw IllegalStateException("stop 失败") }
            override fun closeOld() { throw IllegalStateException("close 失败") }
            override fun enableLocal() { enabled.set(true) }
            override fun report() = Unit
        })
        val t0 = System.nanoTime()
        assertTrue(h.request())
        assertTrue("发起交接不等旧输出", (System.nanoTime() - t0) / 1_000_000 < 50)
        assertTrue("交接中：本机输出未启用，播放线程按静音处理", h.pending)
        assertFalse(enabled.get())
        gate.countDown()
        assertTrue(waitUntil { h.done })
        assertTrue("旧输出停 / 关失败也照样启用本机", enabled.get())
        val done = CountDownLatch(1)
        val inline = OutputFaultHandover(object : OutputFaultHandover.Steps {
            override fun stopOld() = Unit
            override fun closeOld() = Unit
            override fun enableLocal() = Unit
            override fun report() { done.countDown() }
        }, launch = { throw IllegalStateException("线程起不来") })
        assertTrue(inline.request())
        assertTrue("起不了后台线程时就地兜底完成", done.await(1, TimeUnit.SECONDS) && inline.done)
    }

    @Test fun playbackLoopDelegatesOboeFaultCleanupAndMutesUntilHandoverCompletes() {
        val preview = src("AppAudioPreview.kt")
        val playback = preview.substringAfter("val playback = Thread({").substringBefore("}, \"rvc-playback\")")
        val loop = playback.substringAfter("var nextTick = SystemClock.elapsedRealtimeNanos()").substringBefore("} catch (t: Throwable) {")
        for (banned in listOf("oboeBridge?.stop()", "oboeBridge?.close()", "track.play()", "onStatus(", "core.logNative(")) {
            assertFalse("播放循环不得出现 $banned", loop.contains(banned))
        }
        assertTrue(loop.contains("oboeHandover.request()"))
        assertTrue(loop.contains("oboeHandover.pending"))
        val handover = playback.substringAfter("val oboeHandover = OutputFaultHandover(").substringBefore("var prevWorkStartNs")
        val stop = handover.indexOf("oboeBridge?.stop()")
        val close = handover.indexOf("oboeBridge?.close()")
        val play = handover.indexOf("track.play()")
        assertTrue("先停、再关、再启用本机", stop in 0 until close && close < play)
    }
}
