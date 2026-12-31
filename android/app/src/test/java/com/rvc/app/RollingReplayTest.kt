package com.rvc.app

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** T-117：最近 10 秒变声成品的滚动缓冲、回听互斥与 WAV 导出。 */
class RollingReplayTest {
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    /** 写入序列第 i 个样本的值：恒为可听见的声音，且能反推出位置。 */
    private fun voice(i: Long): Float = 0.1f + (i % 500_000L) / 2_000_000f
    private fun block(from: Long, n: Int) = FloatArray(n) { voice(from + it) }

    private fun ReplayRing.Writer.voice(total: Int, from: Long = 0L, size: Int = 960) {
        var done = 0
        while (done < total) {
            val n = minOf(size, total - done)
            write(block(from + done, n))
            done += n
        }
    }

    private fun assertRun(w: ReplayRing.Window, from: Long = w.start) {
        for (i in w.samples.indices) if (w.samples[i] != voice(from + i)) fail("第 $i 个样本不连续：${w.samples[i]} ≠ ${voice(from + i)}")
    }

    // ---- 缓冲 ----

    @Test fun lessThanTenSecondsKeepsItsRealLength() {
        val ring = ReplayRing()
        assertEquals(480_000, ring.windowSamples)
        assertFalse(ring.audible())
        assertNull(ring.copyWindow())
        ring.openWriter().voice(48_000 * 3 + 123)
        val w = requireNotNull(ring.copyWindow())
        assertEquals("录了多少就是多少，不补零凑满 10 秒", 48_000 * 3 + 123, w.samples.size)
        assertRun(w, 0L)
        assertEquals(3_002L, requireNotNull(ring.snapshot()).durationMs)
    }

    @Test fun afterManyLapsOnlyTheLastWindowRemainsInOrder() {
        for (size in listOf(960, 777, 4_800, 11_111)) { // 含不整除与超过单次提交上限的块
            val ring = ReplayRing(windowSamples = 48_000)
            val total = 48_000 * 7 + 321
            ring.openWriter().voice(total, size = size)
            val w = requireNotNull(ring.copyWindow())
            assertEquals("块长 $size", 48_000, w.samples.size)
            assertEquals("最旧的样本正好是一个窗口之前", (total - 48_000).toLong(), w.start)
            assertRun(w)
        }
    }

    @Test fun theClipSurvivesStopAndTheNextSessionContinuesAfterAShortPause() {
        val ring = ReplayRing(windowSamples = 96_000)
        val first = ring.openWriter()
        first.voice(24_000)
        assertRun(requireNotNull(ring.copyWindow()), 0L)
        // 停机后再开（切换角色后重启也一样）：上一段还在。
        val second = ring.openWriter()
        assertEquals("新会话出声之前，刚才那段原样保留", 24_000, requireNotNull(ring.copyWindow()).samples.size)
        first.write(FloatArray(960) { 0.9f })
        assertEquals("旧会话迟到的写入不算", 24_000, requireNotNull(ring.copyWindow()).samples.size)
        second.voice(9_600)
        val s = requireNotNull(ring.copyWindow()).samples
        assertEquals(24_000 + ReplayRing.SEAM_SAMPLES + 9_600, s.size)
        val gap = s.copyOfRange(24_000, 24_000 + ReplayRing.SEAM_SAMPLES)
        assertTrue("先平滑收尾", (1 until ReplayRing.SEAM_FADE_SAMPLES).all { gap[it] <= gap[it - 1] } && gap[0] <= s[23_999])
        assertTrue("再接一小段静音", (ReplayRing.SEAM_FADE_SAMPLES until gap.size).all { gap[it] == 0f })
        assertEquals("新会话的声音完整接在后面", voice(0L), s[24_000 + ReplayRing.SEAM_SAMPLES], 0f)
    }

    @Test fun nothingIsRecordedWhileReplaying() {
        val ring = ReplayRing(windowSamples = 48_000)
        val writer = ring.openWriter()
        writer.voice(9_600)
        val mark = ring.mark()
        repeat(500) { writer.skip() } // 回听 10 秒
        assertEquals("片段没有被静音顶掉", 9_600, requireNotNull(ring.copyWindow()).samples.size)
        assertEquals(mark, ring.mark())
        writer.voice(960)
        assertEquals("恢复后接着录，中间只补一次过渡", 9_600 + ReplayRing.SEAM_SAMPLES + 960, requireNotNull(ring.copyWindow()).samples.size)
    }

    @Test fun silenceIsNotPlayableAndPushesOldSoundOut() {
        val ring = ReplayRing(windowSamples = 48_000)
        val writer = ring.openWriter()
        repeat(20) { writer.write(FloatArray(960) { ReplayRing.AUDIBLE_PEAK / 2 }) }
        assertFalse("只有底噪：按钮不可点", ring.audible())
        assertNull(ring.snapshot())
        writer.voice(960)
        assertTrue(ring.audible())
        repeat(49) { writer.write(FloatArray(960)) }
        assertTrue("声音还在窗口里", ring.audible())
        repeat(2) { writer.write(FloatArray(960)) }
        assertFalse("滚出窗口后不再可听", ring.audible())
        assertNull(ring.snapshot())
    }

    @Test fun clearingHidesEverythingBeforeItWithoutStoppingTheRecording() {
        val ring = ReplayRing(windowSamples = 48_000)
        val writer = ring.openWriter()
        writer.voice(30_000)
        ring.clear()
        assertFalse(ring.audible())
        assertNull(ring.copyWindow())
        writer.voice(1_920, from = 30_000L)
        val w = requireNotNull(ring.copyWindow())
        assertEquals("只剩清空之后的声音", 1_920, w.samples.size)
        assertRun(w, 30_000L)
    }

    @Test fun aReaderNeverSeesAMixOfOldAndNewSoundWhileTheWriterRuns() {
        val ring = ReplayRing(windowSamples = 48_000)
        val stop = AtomicBoolean(false)
        val bad = AtomicInteger()
        val reads = AtomicInteger()
        val lastStart = AtomicLong(-1L)
        val writer = Thread {
            val w = ring.openWriter()
            val buf = FloatArray(960)
            var at = 0L
            while (!stop.get()) {
                for (i in buf.indices) buf[i] = voice(at + i)
                w.write(buf)
                at += buf.size
            }
        }
        writer.start()
        val end = System.nanoTime() + 1_500_000_000L
        while (System.nanoTime() < end) {
            val w = ring.copyWindow() ?: continue
            for (i in w.samples.indices) if (w.samples[i] != voice(w.start + i)) { bad.incrementAndGet(); break }
            if (w.samples.size > ring.windowSamples || w.start < lastStart.getAndSet(w.start)) bad.incrementAndGet()
            reads.incrementAndGet()
        }
        stop.set(true)
        writer.join(5_000)
        assertTrue("确实读到了", reads.get() > 10)
        assertEquals("写端全速覆盖时，读到的每一段都连续", 0, bad.get())
    }

    // ---- 片段 ----

    @Test fun longSilenceIsTrimmedAndEdgesAreFaded() {
        val raw = FloatArray(48_000 * 6)
        for (i in 96_000 until 144_000) raw[i] = 0.5f
        raw[100_000] = Float.NaN
        raw[100_001] = Float.POSITIVE_INFINITY
        val clip = requireNotNull(ReplayClip.trimmed(raw, 7L))
        assertEquals("首尾各留 0.2 秒，不让人先听几秒空白", 48_000 + 2 * ReplayClip.PAD_SAMPLES, clip.samples.size)
        assertEquals(1_400L, clip.durationMs)
        assertEquals(7L, clip.mark)
        assertTrue("坏样本按 0 处理", clip.samples.all { it.isFinite() })
        val solid = requireNotNull(ReplayClip.trimmed(FloatArray(4_800) { 0.5f }, 1L)).samples
        assertEquals("从波形中间截断也不会爆音", 0f, solid.first(), 0f)
        assertEquals(0f, solid.last(), 0f)
        assertEquals(0.5f, solid[solid.size / 2], 0f)
        assertNull(ReplayClip.trimmed(FloatArray(4_800), 1L))
    }

    @Test fun theSameClipIsKeptUntilThereIsNewSound() {
        val shelf = ReplayShelf(ReplayRing(windowSamples = 48_000))
        val writer = shelf.ring.openWriter()
        assertFalse(shelf.ready())
        assertNull(shelf.current())
        writer.voice(9_600)
        val heard = requireNotNull(shelf.current())
        repeat(100) { writer.write(FloatArray(960)) } // 听完后安静了 2 秒，超过整个窗口
        assertTrue("刚听过的那段仍可再听、可保存", shelf.ready())
        assertSame(heard, shelf.current())
        writer.voice(960)
        val next = requireNotNull(shelf.current())
        assertNotSame("说了新的话就换成新的一段", heard, next)
        shelf.clear()
        assertFalse(shelf.ready())
        assertNull("清空后连留存的那段也没有了", shelf.current())
    }

    // ---- 与实时变声互相让 ----

    @Test fun theMicHoldEndsByItself() {
        val now = AtomicLong(-5_000_000_000L) // nanoTime 可以是负数
        val hold = ReplayHold { now.get() }
        assertFalse("没有回听时从不静音收音", hold.active())
        hold.extend(ReplayPolicy.HOLD_LEASE_MS)
        assertTrue(hold.active())
        now.addAndGet(ReplayPolicy.TICK_MS * 1_000_000L)
        hold.extend(ReplayPolicy.HOLD_LEASE_MS)
        now.addAndGet((ReplayPolicy.HOLD_LEASE_MS - 1) * 1_000_000L)
        assertTrue("续约后重新计时", hold.active())
        now.addAndGet(1_000_000L)
        assertFalse("播放器没再续约：收音自动恢复", hold.active())
        assertTrue("主循环卡顿几拍不会提前放开", ReplayPolicy.HOLD_LEASE_MS >= 5 * ReplayPolicy.TICK_MS)
    }

    @Test fun replayYieldsToANewSessionAndToDiagnostics() {
        assertNull(ReplayPolicy.refuse(hasClip = true, exclusiveHolder = null))
        assertNull("离线转换不用麦克风，不冲突", ReplayPolicy.refuse(hasClip = true, exclusiveHolder = PreviewSession.OFFLINE_HOLDER))
        assertEquals(ReplayPolicy.EMPTY, ReplayPolicy.refuse(hasClip = false, exclusiveHolder = null))
        assertEquals(ReplayPolicy.DIAG_BUSY, ReplayPolicy.refuse(hasClip = true, exclusiveHolder = PreviewSession.DIAG_HOLDER))
        assertFalse("停机状态下回听", ReplayPolicy.mustYield(0, 0, null))
        assertFalse("变声中回听", ReplayPolicy.mustYield(4, 4, null))
        assertFalse("回听途中停止变声：接着播完", ReplayPolicy.mustYield(4, 0, null))
        assertTrue("回听途中开始变声：让位", ReplayPolicy.mustYield(0, 5, null))
        assertTrue(ReplayPolicy.mustYield(4, 5, null))
        assertTrue(ReplayPolicy.mustYield(0, 0, PreviewSession.DIAG_HOLDER))
    }

    @Test fun playbackEndsAfterTheLastSampleOrGivesUpOnAStuckDevice() {
        assertFalse(ReplayPolicy.finished(5_000, 5_000, playedToEnd = true))
        assertTrue(ReplayPolicy.finished(5_000 + ReplayPolicy.DRAIN_MS, 5_000, playedToEnd = true))
        assertFalse("蓝牙刚唤醒：再等等", ReplayPolicy.finished(5_000 + ReplayPolicy.DRAIN_MS, 5_000, playedToEnd = false))
        assertTrue("设备卡住也会结束，麦克风随之恢复", ReplayPolicy.finished(5_000 + ReplayPolicy.MAX_LATE_MS, 5_000, playedToEnd = false))
    }

    @Test fun theRowSaysWhatHappensToTheMicrophone() {
        assertEquals("3 / 9 秒", ReplayPolicy.note(true, 3_999, 8_400, ready = true, live = false))
        assertEquals("0 / 9 秒 · 麦克风暂停收音", ReplayPolicy.note(true, 0, 8_400, ready = true, live = true))
        assertFalse("还不知道总长时不显示 0 / 0", ReplayPolicy.note(true, 0, 0, ready = true, live = false).contains("0"))
        assertTrue(ReplayPolicy.note(false, 0, 0, ready = true, live = true).contains("暂停收音"))
        assertTrue(ReplayPolicy.note(false, 0, 0, ready = true, live = false).contains("重启应用后清空"))
        assertTrue(ReplayPolicy.note(false, 0, 0, ready = false, live = true).contains("说一句"))
        assertTrue(ReplayPolicy.clipLine(8_400).startsWith("8.4 秒"))
    }

    // ---- 导出 ----

    private fun clipOf(n: Int): ReplayClip = requireNotNull(ReplayClip.trimmed(FloatArray(n) { if (it % 2 == 0) 0.5f else -0.25f }, 1L))

    @Test fun theWavIs48kMonoPcm16WithExactlyTheClip() {
        val root = Files.createTempDirectory("t117-wav-").toFile()
        try {
            val dir = File(root, "converted/${ReplayExport.DIR}")
            val clip = clipOf(4_801)
            val out = ReplayExport.write(dir, clip, 1_000L)
            val bytes = out.readBytes()
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
            assertEquals("单声道", 1, b.getShort(22).toInt())
            assertEquals(48_000, b.getInt(24))
            assertEquals("16 位", 16, b.getShort(34).toInt())
            assertEquals("文件头长度与内容一致", 4_801 * 2, b.getInt(40))
            assertEquals(WavPcm16Writer.HEADER_BYTES + 4_801 * 2, bytes.size)
            for (i in clip.samples.indices) assertEquals(WavPcm16Writer.toPcm16(clip.samples[i]), b.getShort(44 + i * 2).toInt())
            assertEquals("没有临时文件", listOf(out.name), dir.list()!!.toList())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun aFailedExportLeavesNothingAndOldExportsStayBounded() {
        val dir = Files.createTempDirectory("t117-keep-").toFile()
        try {
            try {
                ReplayExport.write(dir, clipOf(4_800), 500L) { part ->
                    WavPcm16Writer(part, 48_000) { file ->
                        val real = file.outputStream()
                        object : OutputStream() {
                            override fun write(b: Int) = real.write(b)
                            override fun flush() = throw IOException("空间不足")
                            override fun close() = real.close()
                        }
                    }
                }
                fail("写不下必须报错")
            } catch (e: IOException) {
                assertEquals("空间不足", e.message)
            }
            assertEquals("失败不留半截文件", 0, dir.list()!!.size)
            File(dir, "whale_replay_400.wav.part").writeText("上次被杀留下的")
            File(dir, "别的文件.wav").writeText("不是这里生成的")
            val made = (1_000L..1_005L).map { ReplayExport.write(dir, clipOf(4_800), it) }
            assertEquals("最近几份留给还在读取的应用，更早的删掉",
                (made.takeLast(ReplayExport.KEEP).map { it.name } + "别的文件.wav").toSet(), dir.list()!!.toSet())
        } finally {
            dir.deleteRecursively()
        }
        assertEquals("鲸变回听_19700101_000001.wav", ReplayExport.suggestedName(1_000L, TimeZone.getTimeZone("UTC")))
    }

    // ---- 接线 ----

    @Test fun realtimeThreadsOnlyTouchTheBufferAndTheHold() {
        val preview = src("AppAudioPreview.kt")
        assertTrue("写端在播放线程启动之前取好", preview.indexOf("LiveReplay.shelf.ring.openWriter()") in 0 until preview.indexOf("val playback = Thread({"))
        val capture = preview.substringAfter("val capture = Thread({").substringBefore("val playback = Thread({")
        val fuse = capture.indexOf("inputDeadFuse.onBlock(")
        val mute = capture.indexOf("if (replayHold.active()) {")
        val echo = capture.indexOf("var cross = 0")
        val denoise = capture.indexOf("AudioMixBus.gtcrnEnabled && n > 0")
        assertTrue("熔断看真实输入，自激检测与降噪看静音后的输入", fuse in 0 until mute && mute < echo && echo < denoise)
        val playback = preview.substringAfter("val playback = Thread({").substringBefore("}, \"rvc-playback\")")
        val mixed = playback.indexOf("AudioMixBus.mixInPlace(playBuf")
        val record = playback.indexOf("if (replaying) replayWriter.skip() else replayWriter.write(playBuf, playBuf.size)")
        assertTrue("收录的是混音后的最终成品", mixed in 0 until record && record < playback.indexOf("VirtualMicEngine.writeRvcOutput("))
        assertTrue("回听时本机监听让位", playback.contains("oboeHandover.pending || replaying"))
        val ring = src("RollingReplay.kt").substringAfter("inner class Writer").substringBefore("/** 一次读取")
        for (banned in listOf("synchronized", "Array(", "copyOf", "File", "Log.")) assertFalse("写端不得出现 $banned", ring.contains(banned))
    }

    @Test fun theBusEntryIsRealAndStopsWithThePage() {
        val card = src("GlassReplayCard.kt")
        val row = card.substringAfter("internal fun BusReplayRow(").substringBefore("private fun ReplayExportDialog(")
        assertTrue("没有声音时不可点", row.contains("val enabled = playing || ready") && row.contains("enabled = enabled,"))
        assertTrue("「⋯」只在有声音时出现", row.contains("if (ready && !playing) {"))
        assertTrue("切页、切后台立即停止", row.contains("if (event == Lifecycle.Event.ON_STOP) ReplayPlayer.stop()"))
        assertTrue("整行 44dp 高、横向全宽；单独的「⋯」仍是 48dp", WhaleGroupPolicy.ROW_MIN_HEIGHT_DP >= 44f && BusHomeGeometry.TOUCH_TARGET_DP >= 48f)
        assertEquals(1, src("GlassBusScreen.kt").split("BusReplayRow(").size - 1)
        assertTrue("经已有的 FileProvider 目录分享", File("src/main/res/xml/diagnostic_paths.xml").readText().contains("path=\"converted/\""))
        val vm = src("RvcViewModel.kt").substringAfter("private fun exportReplay(").substringBefore("\n    }\n")
        assertTrue("写文件在后台线程", vm.contains("withContext(Dispatchers.IO)") && vm.contains("ReplayExport.write("))
        val player = src("ReplayPlayer.kt")
        assertTrue("播放期间持续续租，收尾一定释放播放器", player.contains("LiveReplay.hold.extend(") && player.substringAfterLast("finally {").contains("track.release()"))
        assertTrue("取片段与播放都不在主线程", player.contains("CoroutineScope(SupervisorJob() + Dispatchers.Default)"))
    }
}
