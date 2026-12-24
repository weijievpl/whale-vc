package com.rvc.app

import com.rvc.app.nativeengine.GeneratorPurpose
import com.rvc.app.nativeengine.GeneratorSelection
import com.rvc.app.nativeengine.NativeEngineConfig
import com.rvc.app.pthimport.GeneratorAsset
import com.rvc.app.pthimport.Precision
import com.rvc.app.pthimport.RecipeKey
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** T-107 F3（规格 2A）：离线混合 FP16 的准入、选图与「失败退回 QDQ 最多重跑一次」。 */
class OfflinePrecisionFallbackTest {
    private val ORT = NativeEngineConfig.BackendPreference.ORT
    private val QNN = NativeEngineConfig.BackendPreference.QNN
    private fun sha(c: Char) = c.toString().repeat(64)
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test fun mixedPrecisionIsOfflineAndOrtOnly() {
        assertNull(GeneratorSelection.admissible(GeneratorPurpose.LIVE, Precision.QDQ, QNN))
        assertNull(GeneratorSelection.admissible(GeneratorPurpose.OFFLINE, Precision.OFFLINE_MIX16, ORT))
        assertNotNull("实时不用混合 FP16", GeneratorSelection.admissible(GeneratorPurpose.LIVE, Precision.OFFLINE_MIX16, ORT))
        assertNotNull("混合 FP16 不上 QNN", GeneratorSelection.admissible(GeneratorPurpose.OFFLINE, Precision.OFFLINE_MIX16, QNN))
        assertNotNull("末级实验档不进离线", GeneratorSelection.admissible(GeneratorPurpose.OFFLINE, Precision.LIVE_TAIL19, ORT))
        val dir = File("role")
        for (bad in listOf(
            { NativeEngineConfig(dir, precision = Precision.OFFLINE_MIX16) },
            { NativeEngineConfig(dir, purpose = GeneratorPurpose.OFFLINE, precision = Precision.LIVE_TAIL19) },
        )) {
            try { bad(); fail("配置层就拒绝串用") } catch (_: IllegalArgumentException) {}
        }
        val ok = NativeEngineConfig(dir, purpose = GeneratorPurpose.OFFLINE, precision = Precision.OFFLINE_MIX16)
        assertEquals("默认实时 + 基础 QDQ", GeneratorPurpose.LIVE to Precision.QDQ, NativeEngineConfig(dir).let { it.purpose to it.precision })
        assertEquals(Precision.OFFLINE_MIX16, ok.precision)
    }

    private fun candidate(graph: File, frames: Int = 35, emb: Int = 768, hz: Int = 40_000, ph0: Boolean = false, qdq: String = sha('a')) =
        GeneratorAsset(graph, sha('b'), qdq, RecipeKey("v2_40k", frames, Precision.OFFLINE_MIX16, 1, sha('c'), sha('d')), emb, hz, ph0)

    @Test fun selectionFallsBackToTheBaseGraphOnAnyMismatch() {
        val dir = Files.createTempDirectory("t107-f3-sel").toFile()
        try {
            val base = File(dir, "v_stream_qdq.onnx").apply { writeBytes(byteArrayOf(1)) }
            val graph = File(dir, "graph.onnx").apply { writeBytes(byteArrayOf(2)) }
            fun pick(c: GeneratorAsset?, precision: Precision = Precision.OFFLINE_MIX16, purpose: GeneratorPurpose = GeneratorPurpose.OFFLINE,
                     baseSha: String? = sha('a'), phaseLock: Boolean = true) =
                GeneratorSelection.resolveForUse(base, baseSha, 35, 35, 768, phaseLock, purpose, precision, ORT, c)
            val good = pick(candidate(graph))
            assertSame(graph, good.graph)
            assertNotNull(good.candidate)
            assertSame("请求基础 QDQ", base, pick(candidate(graph), precision = Precision.QDQ).graph)
            assertSame("实时用途", base, pick(candidate(graph), purpose = GeneratorPurpose.LIVE).graph)
            assertSame("没有附图", base, pick(null).graph)
            assertSame("绑定的基础图摘要不符", base, pick(candidate(graph, qdq = sha('e'))).graph)
            assertSame("基础图摘要未知", base, pick(candidate(graph), baseSha = null).graph)
            assertSame("帧数取描述符：L55 附图不能顶 L35 基础图", base, pick(candidate(graph, frames = 55)).graph)
            assertSame("特征维不符", base, pick(candidate(graph, emb = 256)).graph)
            assertSame("要相位输入但没开相位锁定", base, pick(candidate(graph, ph0 = true), phaseLock = false).graph)
            graph.delete()
            val missing = pick(candidate(graph))
            assertSame("附图文件缺失", base, missing.graph)
            assertTrue(missing.reason.contains("基础 QDQ"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun recipeCatalogIsStrictAndTheCurrentApkShipsNone() {
        val key = RecipeKey("v2_40k", 35, Precision.OFFLINE_MIX16, 1, sha('1'), sha('2'))
        fun entry(id: String = key.recipeId, precision: String = "OFFLINE_MIX16") =
            """{"recipe_id":"$id","base":"v2_40k","frames":35,"precision":"$precision","revision":1,"template_sha256":"${sha('1')}","plan_sha256":"${sha('2')}"}"""
        assertEquals(listOf(key), GeneratorSelection.parseRecipes("""{"schema":1,"recipes":[${entry()}]}"""))
        assertTrue("新 schema", GeneratorSelection.parseRecipes("""{"schema":2,"recipes":[${entry()}]}""").isEmpty())
        assertTrue("recipe_id 对不上", GeneratorSelection.parseRecipes("""{"schema":1,"recipes":[${entry(id = "x")}]}""").isEmpty())
        assertTrue("未知精度", GeneratorSelection.parseRecipes("""{"schema":1,"recipes":[${entry(precision = "INT4")}]}""").isEmpty())
        assertTrue("坏 JSON", GeneratorSelection.parseRecipes("{").isEmpty())
        val zip = ByteArrayOutputStream().also { bo ->
            ZipOutputStream(bo).use { z -> z.putNextEntry(ZipEntry("pthkit/${GeneratorSelection.RECIPES_MANIFEST}")); z.write("""{"schema":1,"recipes":[${entry()}]}""".toByteArray()); z.closeEntry() }
        }.toByteArray()
        assertEquals(listOf(key), GeneratorSelection.availableRecipes(ByteArrayInputStream(zip)))
        val kit = listOf(File("src/main/assets/pthkit.zip"), File("android/app/src/main/assets/pthkit.zip")).first { it.isFile }
        assertTrue("当前 APK 未携带经构建机验证的附图配方：工坊不显示高精度开关（零假功能）",
            kit.inputStream().use { GeneratorSelection.availableRecipes(it) }.isEmpty())
    }

    private fun run(
        failures: List<Throwable?>,
        initial: Precision = Precision.OFFLINE_MIX16,
        replayable: Boolean = true,
        exited: Boolean = true,
    ): Pair<Result<OfflinePrecisionPolicy.Outcome<String>>, List<Precision>> {
        val attempts = ArrayList<Precision>()
        val r = runCatching {
            OfflinePrecisionPolicy.runWithFallback(initial, replayable, { it is OfflineAudioConverter.Cancelled }, { exited }, {}) { p ->
                attempts += p
                failures.getOrNull(attempts.size - 1)?.let { throw it }
                "wav@$p"
            }
        }
        return r to attempts
    }

    private fun failure(kind: OfflinePrecisionPolicy.FailureKind) = OfflinePrecisionPolicy.AttemptFailed(kind, "boom $kind")

    @Test fun mixedFailuresRerunOnceWithQdqFromTheStart() {
        val (ok, a0) = run(listOf(null))
        assertEquals("wav@OFFLINE_MIX16", ok.getOrThrow().value)
        assertNull(ok.getOrThrow().fallbackReason)
        assertEquals(listOf(Precision.OFFLINE_MIX16), a0)
        for ((first, reason) in listOf(
            failure(OfflinePrecisionPolicy.FailureKind.ENGINE_START) to "高精度图未能启动",
            failure(OfflinePrecisionPolicy.FailureKind.PADDED_SILENCE) to "高精度图有块失败",
            failure(OfflinePrecisionPolicy.FailureKind.TIMEOUT) to "高精度图推理超时",
            IllegalStateException("途中 run 异常") to "高精度图推理失败",
        )) {
            val (r, attempts) = run(listOf(first))
            val out = r.getOrThrow()
            assertEquals("退回后只发布一份完整的 QDQ 结果", "wav@QDQ", out.value)
            assertEquals(Precision.QDQ, out.precision)
            assertEquals(reason, out.fallbackReason)
            assertEquals("同参数重跑一次", listOf(Precision.OFFLINE_MIX16, Precision.QDQ), attempts)
        }
        val (twice, attempts) = run(listOf(failure(OfflinePrecisionPolicy.FailureKind.INFERENCE), IllegalStateException("QDQ 也失败")))
        assertTrue(twice.isFailure)
        assertEquals("最多重跑一次", 2, attempts.size)
        assertEquals("QDQ 的原始报错原样给用户", "QDQ 也失败", twice.exceptionOrNull()!!.message)
    }

    @Test fun noRetryWhenUnsafeOrPointless() {
        for ((name, case) in listOf(
            "一次性来源" to run(listOf(failure(OfflinePrecisionPolicy.FailureKind.INFERENCE)), replayable = false),
            "上一轮未确认退出" to run(listOf(failure(OfflinePrecisionPolicy.FailureKind.INFERENCE)), exited = false),
            "取消" to run(listOf(OfflineAudioConverter.Cancelled())),
            "空间不足" to run(listOf(failure(OfflinePrecisionPolicy.FailureKind.NO_SPACE))),
            "解码失败" to run(listOf(failure(OfflinePrecisionPolicy.FailureKind.DECODE))),
            "基础 QDQ 自身失败" to run(listOf(IllegalStateException("x")), initial = Precision.QDQ),
        )) {
            assertTrue("$name：明确失败", case.first.isFailure)
            assertEquals("$name：不重跑", 1, case.second.size)
        }
        assertTrue("取消原样抛出，界面按取消处理", run(listOf(OfflineAudioConverter.Cancelled())).first.exceptionOrNull() is OfflineAudioConverter.Cancelled)
        assertTrue(run(listOf(failure(OfflinePrecisionPolicy.FailureKind.INFERENCE)), exited = false).first.exceptionOrNull()!!.message!!.contains("还没完全停下"))
    }

    @Test fun converterEngineAndUiAreWiredWithoutTouchingRealtime() {
        val conv = src("OfflineAudioConverter.kt")
        assertTrue(conv.contains("OfflinePrecisionPolicy.runWithFallback("))
        val attempt = conv.substringAfter("private fun runAttempt(").substringBefore("private class LeaseRelease(")
        assertTrue("补静音在发布前判失败", attempt.indexOf("FailureKind.PADDED_SILENCE") in 0 until attempt.indexOf("publishAtomically(tmp, outFile)"))
        assertTrue("每轮都删半成品", attempt.contains("partFile?.delete()"))
        assertTrue("工作线程退出才计数", attempt.contains("exited.countDown()"))
        assertTrue("离线用途", attempt.contains("purpose = com.rvc.app.nativeengine.GeneratorPurpose.OFFLINE,"))
        assertTrue("等上一轮真实退出再重开", conv.contains("awaitPreviousExit = { lastExit?.await("))
        assertTrue("租约在最后一轮退出后归还", conv.contains("leaseRelease.releaseWhenExited(exit)"))
        val vm = src("RvcViewModel.kt")
        assertFalse("高精度选择不落盘", Regex("""put\w*\("offline_""").containsMatchIn(vm))
        assertTrue(vm.contains("variant = _offlineVariant.value.takeIf { _offlineHighPrecision.value },"))
        val ui = src("GlassOfflineConvert.kt")
        assertTrue("开关只在有已验收附图时出现", ui.contains("if (offlineVariant != null) {"))
        val switch = ui.substringAfter("if (offlineVariant != null) {").substringBefore("\n                }\n")
        assertTrue("整行是读屏唯一的开关，转换中不可改", switch.contains("WhaleSwitchRow(") && switch.contains("enabled = editable,"))
        assertTrue(ui.contains("LaunchedEffect(active, currentRoleId, tier) { if (active) vm.refreshOfflineQuality() }"))
        val engine = src("nativeengine/NativeRvcEngine.kt")
        assertTrue(engine.contains("GeneratorSelection.resolveForUse("))
        assertTrue("附图不经相位改写", engine.contains("if (config.phaseLock && candidate == null) PhaseLock.prepare(genFile, role.generatorSha256(genFile))"))
        assertTrue("帧数取描述符", engine.contains("frames = candidate?.key?.frames ?: role.generatorFrames(genFile),"))
        assertFalse("实时会话不传附图", src("AppAudioPreview.kt").contains("precision = com.rvc.app.pthimport.Precision.OFFLINE_MIX16"))
    }
}
