package com.rvc.app

import com.rvc.app.pthimport.PthImportErrors
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Astra 复审 #5–#9 + Issue #195：离线流式 / 互斥 / 原子提交、目录源代际、同名注册、导入报错人话化。 */
class AuditOfflineLibraryFixesTest {
    private fun src(rel: String): String = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    // ---------------------------------------------------------------- #5 边收边写

    private val latency = 3_360
    private val hopStandard = 30 * 480

    private fun f(p: Long): Float = (((p * 2_654_435_761L) ushr 7) and 0xFFFF).toFloat() / 65_536f - 0.5f

    /** 理想引擎 = 固定延迟线；按真实流水线（解码片段 → 攒 hop → 引擎 → 对齐写出）回放，逐点核对。 */
    private class Replay(val total: Long, val writtenBeforeEof: Long)

    private fun replay(n: Long, hop: Int, chunk: Int = 1_777): Replay {
        val aligner = OfflineRenderPlan.StreamingAligner(latency)
        val delay = FloatArray(latency)
        var delayPos = 0
        var outPos = 0L
        var mismatches = 0
        var written = 0L
        val out = FloatArray(hop)
        val assembler = OfflineRenderPlan.HopAssembler(hop) { block ->
            for (j in 0 until hop) {
                out[j] = delay[delayPos]
                delay[delayPos] = block[j]
                delayPos = (delayPos + 1) % latency
            }
            val (from, len) = aligner.accept(hop)
            for (j in from until from + len) {
                val p = outPos + j - latency
                if (out[j] != f(p)) mismatches++
            }
            written += len
            outPos += hop
        }
        val buf = FloatArray(chunk)
        var pos = 0L
        while (pos < n) {
            val m = minOf(chunk.toLong(), n - pos).toInt()
            for (i in 0 until m) buf[i] = f(pos + i)
            assembler.push(buf, m)
            pos += m
        }
        assertFalse("EOF 之前不需要知道原长", aligner.inputKnown)
        val before = written
        aligner.finishInput(n)
        assembler.finish(OfflineRenderPlan.hopsFor(n, hop, latency))
        assertEquals("逐点与原输入对齐", 0, mismatches)
        assertEquals(0L, aligner.shortfall())
        assertTrue(aligner.complete)
        return Replay(written, before)
    }

    @Test fun oneSecondAndExactBlockBoundariesAreWrittenPointExactly() {
        for (n in listOf(48_000L, hopStandard.toLong() * 7, hopStandard.toLong() * 7 - latency, hopStandard.toLong() * 7 + 1, 1L)) {
            val r = replay(n, hopStandard)
            assertEquals("n=$n 输出与原长逐点等长", n, r.total)
        }
    }

    @Test fun fiveMinutesStreamAlmostEverythingBeforeEofForEveryTier() {
        val n = OfflineRenderPlan.MAX_INPUT_SAMPLES.toLong()
        for (hop in listOf(30 * 480, 50 * 480, 25 * 480)) {
            val r = replay(n, hop, chunk = 4_096)
            assertEquals(n, r.total)
            // 旧实现整段解码完才建对齐器：EOF 前写出 0、其余全部堆在内存里（约 54.93 MiB）。
            assertTrue("hop=$hop EOF 前已写出绝大部分（不随时长堆积）", r.writtenBeforeEof >= n - latency - hop)
        }
    }

    @Test fun unknownDurationStillAlignsAndTheOriginalLengthCanOnlyBeSetOnce() {
        val a = OfflineRenderPlan.StreamingAligner(latency)
        assertEquals("开头丢固定延迟", 0 to 0, a.accept(latency))
        assertEquals(0 to 100, a.accept(100))
        a.finishInput(150)
        assertEquals("EOF 后按原长裁掉补零尾块", 0 to 50, a.accept(1_000))
        assertEquals(0 to 0, a.accept(1_000))
        try { a.finishInput(10); fail("原长只能设置一次") } catch (_: IllegalStateException) {}
    }

    @Test fun converterStreamsThroughABoundedQueueAndPublishesAtomicallyAfterARecheck() {
        val conv = src("OfflineAudioConverter.kt")
        assertFalse("不再整段攒在 pendingOut", conv.contains("pendingOut"))
        assertTrue(conv.contains("val outputs = ArrayBlockingQueue<FloatArray>(NativeRvcEngine.MAX_IN_FLIGHT)"))
        assertTrue("合成线程只 offer，绝不阻塞", conv.contains("outputs.offer(pcm.copyOf())"))
        val take = conv.substringAfter("fun take(block: FloatArray) {").substringBefore("fun drain()")
        assertTrue("取走输出块才归还名额：在途 + 待写有界", take.contains("permits.release()"))
        assertTrue(conv.contains("val aligner = OfflineRenderPlan.StreamingAligner(latency)"))
        assertTrue(conv.contains("aligner.finishInput(decoded.samples)"))
        // #6 单一提交点：临时文件 → 关闭 → 重查取消 → 原子改名。
        val commit = conv.substringAfter("w.close()").substringBefore("val outSec")
        assertTrue(commit.indexOf("checkAbort(cancelFlag)") in 0 until commit.indexOf("publishAtomically(tmp, outFile)"))
        assertTrue(conv.contains("val tmp = File(dir, \"whale_\$stamp.wav.part\")"))
        assertTrue(conv.contains("StandardCopyOption.ATOMIC_MOVE"))
    }

    // ---------------------------------------------------------------- #6 互斥 / 关闭 / 机架释放

    @Test fun offlineAndRealtimeShareOneAtomicLease() {
        PreviewSession.resetForTest()
        try {
            val lease = PreviewSession.acquireExclusiveLease(PreviewSession.OFFLINE_HOLDER)
            assertNotNull(lease)
            assertNull("离线持有期间实时取号被拒", PreviewSession.beginIfNoDiag())
            assertEquals("文件转换还没结束，请等它完成再开启变声", PreviewSession.busyMessage())
            assertNull("诊断也拿不到", PreviewSession.acquireDiagLease())
            lease!!.close()
            val sid = PreviewSession.beginIfNoDiag()
            assertNotNull(sid)
            assertNull("实时在册时离线拿不到", PreviewSession.acquireExclusiveLease(PreviewSession.OFFLINE_HOLDER))
            PreviewSession.endIfOwner(sid!!) {}
            val diag = PreviewSession.acquireDiagLease()
            assertEquals("诊断占着时也是同一句", "诊断自检还没结束，请等它完成再开启变声", PreviewSession.busyMessage())
            diag!!.close()
            lease.close()
            assertNull("旧租约重复关闭不影响别人", PreviewSession.exclusiveHolder())
        } finally {
            PreviewSession.resetForTest()
        }
        val conv = src("OfflineAudioConverter.kt")
        assertTrue(conv.contains("PreviewSession.acquireExclusiveLease(holder)") && conv.contains("holder: String = PreviewSession.OFFLINE_HOLDER,"))
        assertTrue(src("RvcViewModel.kt").contains("PreviewSession.exclusiveHolder() == PreviewSession.OFFLINE_HOLDER"))
        assertEquals(2, Regex(Regex.escape("val msg = PreviewSession.busyMessage()")).findAll(src("AppAudioPreview.kt")).count())
    }

    @Test fun postRackAndLeaseAreReleasedOnceByTheWorkerExitCallback() {
        val conv = src("OfflineAudioConverter.kt")
        val cb = conv.substringAfter("onWorkersExited = {").substringBefore("},")
        // T-107 F3：回调关后级机架并计数本轮退出；租约在最后一轮退出后统一归还。
        assertTrue(cb.contains("post?.close()") && cb.contains("exited.countDown()"))
        assertTrue(conv.contains("if (exit == null) leaseRelease.release() else leaseRelease.releaseWhenExited(exit)"))
        val fin = conv.substringAfter("        } finally {\n            runCatching { writer?.close() }").substringBefore("    /**")
        assertFalse("引擎接手后转换线程不再自己关后级机架", fin.contains("runCatching { postRack?.close() }\n                leaseRelease.armTimeout()"))
        assertTrue(fin.contains("if (!postRackHandedOff) runCatching { postRack?.close() }"))
        val engine = src("nativeengine/NativeRvcEngine.kt")
        assertEquals("两条退出路径都通知", 2, Regex(Regex.escape("notifyWorkersExited()\n")).findAll(engine).count())
        assertTrue(engine.contains("if (workersExitedNotified.compareAndSet(false, true))"))
        assertTrue("原生句柄原子取走，只销毁一次", src("EchidnaRack.kt").contains("val h = handleRef.getAndSet(0L)"))
    }

    @Test fun wavWriterClosesTheUnderlyingStreamEvenWhenFlushFails() {
        val dir = Files.createTempDirectory("wav-close").toFile()
        try {
            var closed = 0
            val failing = object : OutputStream() {
                val sink = ByteArrayOutputStream()
                override fun write(b: Int) = sink.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) { if (len > 44) throw IOException("磁盘已满") else sink.write(b, off, len) }
                override fun close() { closed++ }
            }
            val w = WavPcm16Writer(File(dir, "x.wav"), 48_000) { failing }
            w.write(FloatArray(4_000) { 0.1f }, 0, 4_000)
            try { w.close(); fail("刷新失败要报给调用方") } catch (_: IOException) {}
            assertTrue("底层流已关闭（不泄漏句柄）", closed >= 1)
            w.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- #8 目录源

    private fun entry(id: String) = UniversalVoiceCatalog.UniversalVoiceEntry(
        id = id, name = id,
        pth = UniversalVoiceCatalog.UniversalVoiceFile("https://example.com/$id.pth", "a".repeat(64), 1L),
        index = null, refF0Hz = null, recommendedPitch = 0, recommendedIndexRate = 0.3f,
        license = "MIT", licenseUrl = null, mirrors = emptyMap(), artifact = "pth", version = "v2",
        sampleRate = 40_000, f0 = 1, schema = 2,
    )

    private val custom = CatalogSources.Source("https://example.com/a/voices.json")

    @Test fun disablingTheOnlyCustomSourceEmptiesTheListAndNeverLeaksIntoOfficial() {
        var v = CatalogSources.beginRefresh(CatalogSources.View())
        v = CatalogSources.applyRefresh(v, v.requestGen, emptyList(), listOf(custom to listOf(entry("c1"))), listOf(custom))!!
        assertEquals(1, v.entries.size)
        assertEquals(1, v.origins.size)
        val off = listOf(custom.copy(enabled = false))
        v = CatalogSources.withSources(v, off)
        assertTrue("停用立即剔除", v.entries.isEmpty() && v.origins.isEmpty())
        v = CatalogSources.beginRefresh(v)
        v = CatalogSources.applyRefresh(v, v.requestGen, emptyList(), emptyList(), off)!!
        assertTrue("全空就是全空，旧自定义条目不进官方回退集", v.entries.isEmpty() && v.lastOfficial.isEmpty())
    }

    @Test fun officialFailureKeepsOnlyTheLastSuccessfulOfficialList() {
        var v = CatalogSources.beginRefresh(CatalogSources.View())
        v = CatalogSources.applyRefresh(v, v.requestGen, listOf(entry("o1"), entry("o2")), listOf(custom to listOf(entry("c1"))), listOf(custom))!!
        assertEquals(3, v.entries.size)
        v = CatalogSources.beginRefresh(v)
        // 断网：官方空、自定义也失败。
        v = CatalogSources.applyRefresh(v, v.requestGen, emptyList(), listOf(custom to emptyList()), listOf(custom))!!
        assertEquals(listOf("o1", "o2"), v.entries.map { it.id })
        assertEquals("官方回退集没混进自定义条目", listOf("o1", "o2"), v.lastOfficial.map { it.id })
        assertTrue(v.origins.isEmpty())
    }

    @Test fun aStaleRefreshNeverOverwritesNewerSettings() {
        var v = CatalogSources.beginRefresh(CatalogSources.View())
        val oldGen = v.requestGen
        // 加载中用户停用了源并触发新一轮刷新。
        v = CatalogSources.withSources(v, listOf(custom.copy(enabled = false)))
        v = CatalogSources.beginRefresh(v)
        val newGen = v.requestGen
        assertNull("旧请求的结果作废", CatalogSources.applyRefresh(v, oldGen, listOf(entry("o1")), listOf(custom to listOf(entry("c1"))), listOf(custom)))
        // 新请求发出时源还启用着、应用时已停用：按应用时的设置过滤。
        val applied = CatalogSources.applyRefresh(v, newGen, listOf(entry("o1")), listOf(custom to listOf(entry("c1"))), listOf(custom.copy(enabled = false)))!!
        assertEquals(listOf("o1"), applied.entries.map { it.id })
        val screen = src("GlassRealModelScreen.kt")
        assertTrue("改源后强制重刷，不被加载中丢弃", screen.contains("refreshBuiltInModels(force = true)"))
        assertTrue(screen.contains("catalogView = CatalogSources.withSources(catalogView, next)"))
    }

    // ---------------------------------------------------------------- #9 同名注册

    private fun stage(roles: File, tag: String, bytes: ByteArray): File {
        val stage = File(roles, ".pth-stage-$tag-${System.nanoTime()}").apply { mkdirs() }
        return File(stage, "mira_stream_qdq.onnx").apply { writeBytes(bytes) }
    }

    @Test fun sameNameWithDifferentWeightsRegistersANewRoleAndLeavesTheOriginalUntouched() {
        val filesDir = Files.createTempDirectory("role-conflict").toFile()
        try {
            val roles = RoleManager.rolesDir(filesDir)
            val first = RoleManager.registerImportedRoleDetailed(filesDir, "mira", stage(roles, "a", byteArrayOf(1, 2, 3)), null, null, 40_000, "v2", true)
            assertEquals(RoleRegistrationPolicy.Outcome.CREATED, first.outcome)
            val originalManifest = File(roles, "mira/manifest.json").readText()
            val second = RoleManager.registerImportedRoleDetailed(filesDir, "mira", stage(roles, "b", byteArrayOf(9, 9, 9)), null, null, 40_000, "v2", true)
            assertEquals(RoleRegistrationPolicy.Outcome.RENAMED_CONFLICT, second.outcome)
            assertEquals("mira_2", second.id)
            assertEquals("原角色一字不改", originalManifest, File(roles, "mira/manifest.json").readText())
            assertEquals("mira_2", JSONObject(File(roles, "mira_2/manifest.json").readText()).getString("model_id"))
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test fun reinstallingTheSameWeightsReusesTheRoleAndCleansTheStage() {
        val filesDir = Files.createTempDirectory("role-reuse").toFile()
        try {
            val roles = RoleManager.rolesDir(filesDir)
            RoleManager.registerImportedRoleDetailed(filesDir, "mira", stage(roles, "a", byteArrayOf(1, 2, 3)), null, null, 40_000, "v2", true)
            val again = stage(roles, "b", byteArrayOf(1, 2, 3))
            val r = RoleManager.registerImportedRoleDetailed(filesDir, "mira", again, null, null, 40_000, "v2", true)
            assertEquals(RoleRegistrationPolicy.Registration("mira", RoleRegistrationPolicy.Outcome.REUSED_SAME), r)
            assertFalse("复用时清掉本次暂存", again.parentFile!!.exists())
            assertFalse(File(roles, "mira_2").exists())
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test fun catalogMetadataIsOnlyWrittenForNewRolesOrTheSameCatalogEntry() {
        val p = RoleRegistrationPolicy
        val o = RoleRegistrationPolicy.Outcome.entries.associateBy { it.name }
        assertTrue(p.mayWriteCatalogMetadata(o.getValue("CREATED"), existingLinkMatchesEntry = false))
        assertTrue(p.mayWriteCatalogMetadata(o.getValue("RENAMED_CONFLICT"), existingLinkMatchesEntry = false))
        assertTrue("同一条目重复安装", p.mayWriteCatalogMetadata(o.getValue("REUSED_SAME"), existingLinkMatchesEntry = true))
        assertFalse("同权重的个人模型：不打上内置归属", p.mayWriteCatalogMetadata(o.getValue("REUSED_SAME"), existingLinkMatchesEntry = false))
        assertTrue(p.sameWeights(mapOf("g" to "AB"), mapOf("g" to "ab")))
        assertFalse(p.sameWeights(mapOf("g" to "ab"), mapOf("g" to "ab", "h" to "cd")))
        assertFalse(p.sameWeights(mapOf("g" to "ab"), emptyMap()))
        assertEquals("x_3", p.uniqueId("x") { it == "x_2" })
        val plaza = src("VoicePlazaController.kt")
        val meta = plaza.substringAfter("if (writeMeta) {").substringBefore("publish(\"安装完成\", 100)")
        for (call in listOf("applyCatalogReference(plan, installedDir)", "BuiltinVoiceLink.write(", "seedTagsIfEmpty(", "PresetStore.saveBuiltin(")) {
            assertTrue("$call 受结果门控", meta.contains(call))
        }
    }

    // ---------------------------------------------------------------- Issue #195

    @Test fun shapeMismatchAndTrainingCheckpointsGetPlainChineseGuidance() {
        val shape = PthImportErrors.userMessage(IllegalArgumentException("enc_p.emb_phone.weight 形状不符：期望 [192, 768]（147456 个元素），实际 98304 个元素，结构和模板不一致"))
        assertEquals(PthImportErrors.ERR_STRUCTURE_MISMATCH, shape)
        for (key in listOf("GPT-SoVITS", "So-VITS-SVC", "G_xxx.pth", "D_xxx.pth", "RVC v1 / v2", StarterVoices.TITLE)) {
            assertTrue("文案提到 $key", shape.contains(key))
        }
        assertEquals(PthImportErrors.ERR_STRUCTURE_MISMATCH, PthImportErrors.userMessage(IllegalArgumentException("模型缺少 dec.ups.0.weight，结构和模板不一致")))
        assertEquals(PthImportErrors.ERR_TRAINING_CHECKPOINT,
            PthImportErrors.userMessage(IllegalArgumentException("没有 weight（不是 RVC 推理模型，可能是训练存档 G_xxx.pth）")))
        assertFalse("不再把张量名和元素数直接甩给用户", shape.contains("enc_p"))
        assertTrue(shape, PlainWords.isPlain(shape) && PlainWords.isPlain(PthImportErrors.ERR_TRAINING_CHECKPOINT))
        for (refusal in listOf(shape, PthImportErrors.ERR_TRAINING_CHECKPOINT, PthImportErrors.ERR_TOO_LARGE, PthImportErrors.ERR_CONVERT, PthImportErrors.ERR_BAD_RESULT)) {
            assertEquals("按失败提示显示：$refusal", NoticeTone.ERROR, NoticePolicy.classify(refusal))
        }
        assertEquals(PthImportErrors.ERR_NOT_PTH, PthImportErrors.userMessage(IllegalArgumentException("不是新版 PyTorch 格式")))
    }

    @Test fun missingBaseModelsPointToTheRealSettingsEntryAndNeverCrashTheStart() {
        val msg = com.rvc.app.nativeengine.NativeModelStore.missingBaseModelMessage("HuBERT 特征模型")
        assertTrue(msg.contains("「设置 → 引擎与资源」") && msg.contains("一键下载必备资源"))
        val settings = src("GlassSettingsScreen.kt")
        assertTrue("指引指向的入口真实存在", settings.contains("SectionLabel2(\"引擎与资源\")") && settings.contains("EngineSettingsCopy.download(lacking, aiDenoiseMissing)"))
        for (file in listOf("nativeengine/NativeRvcEngine.kt", "RvcViewModel.kt", "GlassSettingsScreen.kt")) {
            assertFalse("$file 不再指向不存在的「原生引擎基础模型」入口", src(file).contains("原生引擎基础模型」"))
        }
        val vm = src("RvcViewModel.kt")
        val start = vm.substringAfter("val roleCheck = withContext(Dispatchers.IO) {").substringBefore("RvcAudioService.start(getApplication())")
        assertTrue("启动前拦截缺失的基础模型", start.contains("MissingModels.missing(readBaseModelStatus())") && start.contains("_halActive.value = false"))
        val pth = vm.substringAfter("fun importPth(uri: Uri, indexUri: Uri?, displayName: String) {").substringBefore("fun cancelPthImport()")
        assertTrue("导入结果发全局提示，不再静默", pth.contains("_importResult.value?.let { _notice.value = it }"))
        assertFalse(pth.contains("待原生引擎 M3 启用"))
    }
}
