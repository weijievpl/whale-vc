package com.rvc.app

import com.rvc.app.nativeengine.NativeEngineConfig
import com.rvc.app.nativeengine.NativeRvcEngine
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.9.6 PR 2：原生离线文件变声的时间轴、分块、对齐、WAV 写出（纯 JVM）与结构守卫。
 */
class OfflineConvertNativeTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private val latency = OfflineRenderPlan.latencySamples(
        NativeRvcEngine.WIN48, NativeRvcEngine.T, NativeRvcEngine.XF_FR, NativeEngineConfig.Tier.STANDARD.block, NativeRvcEngine.UPP,
    )

    @Test fun latencyIsCrossfadePlusWindowLookaheadForEveryTier() {
        for (tier in NativeEngineConfig.Tier.values()) {
            val l = OfflineRenderPlan.latencySamples(NativeRvcEngine.WIN48, NativeRvcEngine.T, NativeRvcEngine.XF_FR + tier.ahead, tier.block, NativeRvcEngine.UPP)
            assertEquals("$tier", NativeRvcEngine.XF + tier.ahead * NativeRvcEngine.UPP + (NativeRvcEngine.WIN48 - NativeRvcEngine.T * NativeRvcEngine.UPP), l)
        }
        assertEquals(3360, latency)
    }

    @Test fun hopCountCoversLatencyPlusInput() {
        assertEquals(0L, OfflineRenderPlan.hopsFor(0, 14_400, latency))
        assertEquals(1L, OfflineRenderPlan.hopsFor(1, 14_400, latency))
        assertEquals(1L, OfflineRenderPlan.hopsFor(14_400L - latency, 14_400, latency))
        assertEquals(2L, OfflineRenderPlan.hopsFor(14_400L - latency + 1, 14_400, latency))
        assertEquals(2L, OfflineRenderPlan.hopsFor(14_400, 14_400, latency))
    }

    @Test fun assemblerKeepsOrderAcrossOddChunksAndPadsTheTail() {
        val hop = 1_000
        val got = ArrayList<Float>()
        val asm = OfflineRenderPlan.HopAssembler(hop) { h -> assertEquals(hop, h.size); h.forEach { got += it } }
        var next = 0
        for (size in intArrayOf(7, 1, 993, 2_500, 0, 333)) {
            val chunk = FloatArray(size + 3) { (next + it).toFloat() }
            asm.push(chunk, size)
            next += size
        }
        assertEquals(3L, asm.submitted)
        asm.finish(totalHops = 6)
        assertEquals(6L, asm.submitted)
        assertEquals(6_000, got.size)
        for (i in 0 until next) assertEquals(i.toFloat(), got[i], 0f)
        for (i in next until got.size) assertEquals("尾部补零", 0f, got[i], 0f)
    }

    /** 以纯延迟线模拟引擎：整条「攒块 → 引擎 → 对齐」流水线必须逐点还原原文件且等长。 */
    @Test fun pipelineRestoresSampleExactAlignmentForEveryTier() {
        for (tier in NativeEngineConfig.Tier.values()) {
            val hop = tier.blockSamples
            val lat = OfflineRenderPlan.latencySamples(NativeRvcEngine.WIN48, NativeRvcEngine.T, NativeRvcEngine.XF_FR + tier.ahead, tier.block, NativeRvcEngine.UPP)
            val input = FloatArray(53_219) { ((it * 7919) % 2001 - 1000) / 1000f }
            val delay = ArrayDeque<Float>().apply { repeat(lat) { addLast(0f) } }
            val aligner = OfflineRenderPlan.OutputAligner(lat, input.size.toLong())
            val out = ArrayList<Float>()
            val asm = OfflineRenderPlan.HopAssembler(hop) { h ->
                val block = FloatArray(h.size) { i -> delay.addLast(h[i]); delay.removeFirst() }
                val (from, len) = aligner.accept(block.size)
                for (i in from until from + len) out += block[i]
            }
            var off = 0
            while (off < input.size) {
                val n = minOf(4_096, input.size - off)
                asm.push(input.copyOfRange(off, off + n), n)
                off += n
            }
            asm.finish(OfflineRenderPlan.hopsFor(input.size.toLong(), hop, lat))
            assertTrue("$tier 写满", aligner.complete)
            assertEquals("$tier 等长", input.size, out.size)
            for (i in input.indices) assertEquals("$tier @$i", input[i], out[i], 0f)
        }
    }

    @Test fun alignerSkipsAcrossBlocksAndNeverOverwrites() {
        val a = OfflineRenderPlan.OutputAligner(skip = 250, keep = 300)
        assertEquals(0 to 0, a.accept(100))
        assertEquals(0 to 0, a.accept(150))
        assertEquals(0 to 100, a.accept(100))
        assertEquals(0 to 200, a.accept(400))
        assertEquals(0 to 0, a.accept(100))
        assertEquals(300L, a.written)
        assertTrue(a.complete)
    }

    @Test fun progressIsBoundedAndMonotonic() {
        var last = -1f
        for (done in 0L..2_000_000L step 100_000L) {
            val p = OfflineRenderPlan.progress(done, 1_000_000L)
            assertTrue(p >= last && p < 1f)
            last = p
        }
        assertEquals(0.06f, OfflineRenderPlan.progress(123, -1), 0f)
    }

    @Test fun downmixAveragesChannelsAndScrubsNonFinite() {
        val mono = FloatArray(4)
        val n = OfflineRenderPlan.downmixPcm16(shortArrayOf(16_384, -16_384, 32_767, 32_767, -32_768, -32_768, 7), 7, 2, mono)
        assertEquals(3, n)
        assertEquals(0f, mono[0], 0f)
        assertEquals(32_767 / 32_768f, mono[1], 1e-6f)
        assertEquals(-1f, mono[2], 0f)
        val f = FloatArray(2)
        assertEquals(2, OfflineRenderPlan.downmixFloat(floatArrayOf(0.5f, 0.25f, Float.NaN, 1f), 4, 2, f))
        assertEquals(0.375f, f[0], 0f)
        assertEquals(0f, f[1], 0f)
    }

    @Test fun wavWriterStreamsA48kMono16BitFileWithPatchedSizes() {
        val file = File.createTempFile("offline", ".wav")
        try {
            WavPcm16Writer(file).use { w ->
                w.write(floatArrayOf(9f, 0f, 1f, -1f, 2f, Float.NaN, 0.5f), 1, 5)
                w.write(floatArrayOf(-3f), 0, 1)
                assertEquals(6L, w.samplesWritten)
            }
            val bytes = file.readBytes()
            assertEquals(44 + 12, bytes.size)
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
            assertEquals(36 + 12, b.getInt(4))
            assertEquals("WAVEfmt ", String(bytes, 8, 8, Charsets.US_ASCII))
            assertEquals(1, b.getShort(20).toInt())
            assertEquals(1, b.getShort(22).toInt())
            assertEquals(48_000, b.getInt(24))
            assertEquals(96_000, b.getInt(28))
            assertEquals(16, b.getShort(34).toInt())
            assertEquals("data", String(bytes, 36, 4, Charsets.US_ASCII))
            assertEquals(12, b.getInt(40))
            val pcm = ShortArray(6) { b.getShort(44 + it * 2) }
            assertArrayEquals("限幅、非有限值写 0", shortArrayOf(0, 32_767, -32_767, 32_767, 0, -32_767), pcm)
        } finally {
            file.delete()
        }
    }

    @Test fun detachedRackDegradesToPassThroughWithoutTheNativeLibrary() {
        // JVM 单测没有 libwhale_dsp：独立机架建不出来时返回 null，转换器按直通继续，不碰实时单例。
        assertNull(EchidnaRack.createDetached(48_000, EchidnaRack.Params().toPostJson(), EchidnaRack.POST_MAX_FRAMES))
    }

    @Test fun converterOwnsItsEngineAndRackAndNeverTouchesTheRealtimeSingletons() {
        val conv = src("OfflineAudioConverter.kt")
        assertTrue(conv.contains("detachedPostRack = post,"))
        assertTrue("合成后端固定 ORT，不占 NPU 上下文", conv.contains("backend = NativeEngineConfig.BackendPreference.ORT,"))
        for (banned in listOf("EchidnaRack.process(", "EchidnaRack.processPost(", "EchidnaRack.ensureEngine(", "EchidnaRack.ensurePostEngine(",
            "EchidnaRack.release(", "EchidnaRack.splitStages", "AppAudioPreview.activeNativeEngine", "AudioMixBus.")) {
            assertFalse("离线转换不得触碰实时共享资源：$banned", conv.contains(banned))
        }
        assertTrue("实时变声运行时拒绝开始 / 中途中止", conv.contains("if (AppAudioPreview.isRunning()) throw IllegalStateException("))
        assertTrue("合成线程只复制、不写盘", conv.contains("outputs.offer(pcm.copyOf())"))
        val fin = conv.substringAfter("        } finally {\n            runCatching { writer?.close() }").substringBefore("private class LeaseRelease(")
        val stop = fin.indexOf("e.stop(silent = true)")
        // 复审 #6：引擎接手后，后级机架由工作线程退出回调释放；转换线程只在引擎没建起来时自己关。
        // T-107 F3：租约改为最后一轮工作线程退出后统一归还（每轮引擎没建起来时立即计数）。
        assertTrue("停引擎", stop >= 0)
        assertTrue("引擎没建起来：这一轮立即算作已退出", fin.substringAfter("} else {").contains("exited.countDown()"))
        assertTrue(conv.contains("leaseRelease.releaseWhenExited(exit)"))
        assertTrue(fin.contains("if (!postRackHandedOff) runCatching { postRack?.close() }"))
        assertTrue("失败 / 取消删除半成品（临时文件）", fin.contains("partFile?.delete()"))
    }

    @Test fun engineUsesTheDetachedRackExclusivelyWhenGivenOne() {
        val engine = src("nativeengine/NativeRvcEngine.kt")
        val call = "if (detachedPostRack != null) detachedPostRack.processInPlace(output, output.size) else com.rvc.app.EchidnaRack.processPost(output, output.size)"
        assertEquals("正常块与静音块都走同一分支，离线引擎绝不回落到全局后级", 2, Regex(Regex.escape(call)).findAll(engine).count())
        val realtime = src("AppAudioPreview.kt").substringAfter("val gone = java.util.concurrent.CountDownLatch(1)\n").substringBefore("nativeEngine!!.start()")
        assertFalse("实时会话照旧用全局后级", realtime.contains("detachedPostRack"))
    }

    @Test fun workshopCancelIsNotAnErrorAndExportIsReal() {
        val vm = src("RvcViewModel.kt")
        val start = vm.substringAfter("fun startOfflineConvert(uri: Uri) {").substringBefore("fun cancelOfflineConvert() {")
        assertTrue(start.contains("error = if (err is OfflineAudioConverter.Cancelled) null"))
        assertTrue("页面销毁时通知转换线程收尾", vm.substringAfter("override fun onCleared() {").substringBefore("\n    }").contains("offlineCancelFlag.set(true)"))
        assertTrue(start.contains("RoleManager.isStreamQdqRole(roleDir)"))
        val ui = src("GlassOfflineConvert.kt")
        assertTrue(ui.contains("ActivityResultContracts.CreateDocument(\"audio/wav\")"))
        assertTrue(ui.contains("if (target != null) vm.exportOfflineResult(target)"))
        assertTrue("旧外部模型目录的授权提示已移除（原生角色在私有目录）", !ui.contains("needsAllFilesAccess"))
        val pill = ui.substringAfter("private fun OfflineActionPill(").substringBefore("\n}\n")
        assertTrue("按钮排版占 40dp，热区由 Compose 补到 48dp", pill.contains(".heightIn(min = WhaleDialogPolicy.SLOT_DP.dp)"))
        assertTrue("带读屏语义", pill.contains("onClickLabel = label"))
    }
}
