package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 审查 B05（Astra 蓝图 §4）：本机 AudioTrack 按返回值补写，最多 3 次，零进展 / 负值放弃并计数。 */
class LocalTrackWriterTest {
    private fun src(rel: String): String = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    /** 按预设返回序列应答的假写端；记录每次请求的 (offset, size) 与真正写进去的样本。 */
    private class FakeSink(private val replies: IntArray) : LocalTrackWriter.Sink {
        val calls = ArrayList<Pair<Int, Int>>()
        val written = ArrayList<Float>()
        override fun write(buffer: FloatArray, offset: Int, size: Int): Int {
            val r = replies.getOrElse(calls.size) { size }
            calls += offset to size
            if (r > 0) for (i in offset until offset + minOf(r, size)) written += buffer[i]
            return r
        }
    }

    private val open = LocalTrackWriter.Gate { true }
    private fun block() = FloatArray(960) { it.toFloat() }

    @Test fun shortWriteIsResumedFromTheReturnedOffset() {
        val sink = FakeSink(intArrayOf(320, 640))
        val stats = LocalTrackWriter.Stats()
        val buf = block()
        assertEquals(960, LocalTrackWriter.writeBlock(sink, open, buf, buf.size, stats))
        assertEquals("第二次从 320 起、请求 640", listOf(0 to 960, 320 to 640), sink.calls)
        assertEquals("样本次序不变、不重不漏", buf.toList(), sink.written)
        assertEquals(1L, stats.shortWrites)
        assertEquals(0L, stats.droppedSamples)
    }

    /** T-215：减去播放位置就是声卡里还有多少，所以只能数真写进去的。 */
    @Test fun onlySamplesTheDeviceTookAreCountedAsWritten() {
        val stats = LocalTrackWriter.Stats()
        LocalTrackWriter.writeBlock(FakeSink(intArrayOf(960)), open, block(), 960, stats)
        assertEquals(960L, stats.writtenSamples)
        LocalTrackWriter.writeBlock(FakeSink(intArrayOf(320, 0)), open, block(), 960, stats)
        assertEquals("丢掉的尾巴不算", 1_280L, stats.writtenSamples)
        LocalTrackWriter.writeBlock(FakeSink(intArrayOf(-6)), open, block(), 960, stats)
        LocalTrackWriter.writeBlock(FakeSink(intArrayOf(960)), LocalTrackWriter.Gate { false }, block(), 960, stats)
        assertEquals("出错和静音都没写进去", 1_280L, stats.writtenSamples)
    }

    @Test fun zeroProgressDropsTheTailAndCountsIt() {
        val sink = FakeSink(intArrayOf(320, 0))
        val stats = LocalTrackWriter.Stats()
        assertEquals(320, LocalTrackWriter.writeBlock(sink, open, block(), 960, stats))
        assertEquals(2, sink.calls.size)
        assertEquals(640L, stats.droppedSamples)
        assertEquals(1L, stats.droppedBlocks)
        assertEquals("有进展的块不算停滞", 0, stats.stalledBlocks)
    }

    @Test fun repeatedTinyWritesStopAfterThreeAttempts() {
        val sink = FakeSink(intArrayOf(10, 10, 10, 10))
        val stats = LocalTrackWriter.Stats()
        assertEquals(30, LocalTrackWriter.writeBlock(sink, open, block(), 960, stats))
        assertEquals(LocalTrackWriter.MAX_ATTEMPTS, sink.calls.size)
        assertEquals(listOf(0 to 960, 10 to 950, 20 to 940), sink.calls)
        assertEquals(930L, stats.droppedSamples)
        assertEquals(3L, stats.shortWrites)
    }

    @Test fun deadTrackRecordsTheErrorAndSuspendsAfterThreeStalledBlocks() {
        val stats = LocalTrackWriter.Stats()
        repeat(2) {
            assertEquals(0, LocalTrackWriter.writeBlock(FakeSink(intArrayOf(-6)), open, block(), 960, stats))
            assertFalse(stats.suspended)
        }
        assertEquals(1, FakeSink(intArrayOf(-6)).let { s -> LocalTrackWriter.writeBlock(s, open, block(), 960, stats); s.calls.size })
        assertTrue("连续 3 块零进展：暂停本机输出，改走静音时钟", stats.suspended)
        assertEquals(-6, stats.lastError)
        assertEquals(3L, stats.errors)
        assertEquals(2_880L, stats.droppedSamples)
        LocalTrackWriter.writeBlock(FakeSink(intArrayOf(960)), open, block(), 960, stats)
        assertEquals(0, stats.stalledBlocks)
        assertTrue("暂停对本会话保持，由控制端重建恢复", stats.suspended)
    }

    @Test fun stopBetweenRetriesAbandonsTheTailWithoutAnotherWrite() {
        var allow = 1
        val gate = LocalTrackWriter.Gate { allow-- > 0 }
        val sink = FakeSink(intArrayOf(320, 640))
        val stats = LocalTrackWriter.Stats()
        assertEquals(320, LocalTrackWriter.writeBlock(sink, gate, block(), 960, stats))
        assertEquals("停止后不再写", 1, sink.calls.size)
        assertEquals(640L, stats.droppedSamples)
    }

    @Test fun refusedBeforeTheFirstWriteIsNeitherADropNorAStall() {
        val sink = FakeSink(intArrayOf(960))
        val stats = LocalTrackWriter.Stats()
        repeat(5) { assertEquals(0, LocalTrackWriter.writeBlock(sink, LocalTrackWriter.Gate { false }, block(), 960, stats)) }
        assertTrue(sink.calls.isEmpty())
        assertEquals(0L, stats.droppedSamples)
        assertFalse(stats.suspended)
    }

    @Test fun writerStaysAllocationLockAndIoFree() {
        val body = src("LocalTrackWriter.kt").substringAfter("fun writeBlock(")
        for (banned in listOf("FloatArray(", "arrayOf", "listOf", "ArrayList", "synchronized", "Log.", "\${", "File", "Thread.sleep")) {
            assertFalse("播放线程写入循环不得出现 $banned", body.contains(banned))
        }
        assertFalse(Regex("(?m)^\\s*import android\\.").containsMatchIn(src("LocalTrackWriter.kt")))
    }

    @Test fun playbackLoopUsesTheWriterOnceAndStillInjectsTheWholeBlockOnce() {
        val preview = src("AppAudioPreview.kt")
        val loop = preview.substringAfter("val playback = Thread({").substringBefore("}, \"rvc-playback\")")
        val sinkAt = loop.indexOf("val localSink = LocalTrackWriter.Sink {")
        val gateAt = loop.indexOf("val localGate = LocalTrackWriter.Gate {")
        val whileAt = loop.indexOf("while (!sess.stopping && PreviewSession.isOwner(sid) && !PreviewSession.isStopped(sid)) {")
        assertTrue("写端与闸门在循环外只建一次", sinkAt in 0 until whileAt && gateAt in 0 until whileAt)
        assertFalse("不再忽略返回值直接写", loop.contains("track.write(playBuf, 0, playBuf.size, AudioTrack.WRITE_BLOCKING)"))
        val start = loop.indexOf("val writeStartNs = SystemClock.elapsedRealtimeNanos()\n                            LocalTrackWriter.writeBlock(")
        assertTrue(start > whileAt)
        assertTrue("全部写调用耗时合计一次", loop.substring(start).contains("LocalTrackWriter.writeBlock(localSink, localGate, playBuf, playBuf.size, sess.localWrite)\n                            writeElapsedNs = SystemClock.elapsedRealtimeNanos() - writeStartNs"))
        assertEquals("注入每块只送一次原整块", 1, Regex(Regex.escape("VirtualMicEngine.writeRvcOutput(playBuf, OUTPUT_RATE, injectGain)")).findAll(loop).count())
        assertTrue("连续零进展后按静音走软件时钟", loop.contains("val effectiveMuted = muteLocalPlayback || sess.localOutputMuted || sess.localWrite.suspended"))
        val gate = loop.substringAfter("val localGate = LocalTrackWriter.Gate {").substringBefore("\n            }")
        assertTrue(gate.contains("!sess.stopping") && gate.contains("PreviewSession.isOwner(sid)") && gate.contains("sess.localOutputMuted"))
    }

    @Test fun diagnosticsExposeTheWriteCounters() {
        val vm = src("RvcViewModel.kt")
        for (key in listOf("local_short_writes", "local_dropped_samples", "local_write_error", "local_output_suspended")) {
            assertTrue(key, vm.contains("\"$key\": \${threading."))
        }
        assertTrue(src("AppAudioPreview.kt").contains("localDroppedSamples = localWrite.droppedSamples,"))
    }
}
