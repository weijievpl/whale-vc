package com.rvc.app.pthimport

import com.rvc.app.RoleManager
import com.rvc.app.nativeengine.NativeEngineConfig
import com.rvc.app.nativeengine.StreamQdqRole
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * T-107 F1（Astra 规格 2.0 公共契约）：导入去重按内容身份，附图独立存储且随时可退基础图。
 */
class VariantContractTest {
    private fun sha(c: Char) = c.toString().repeat(64)
    private fun tmp(tag: String): File = Files.createTempDirectory("t107-f1-$tag-").toFile()
    private fun bytesSha(b: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test fun buildKeyChangesWithWeightsIndexTierAndRecipe() {
        val std = RecipeKey.qdq(35)
        val b50 = RecipeKey.qdq(55)
        val base = BuildKey.of(sha('a'), null, "voice", listOf(std))
        assertEquals("同内容同请求：同一个键", base, BuildKey.of(sha('a'), null, "voice", listOf(std)))
        assertNotEquals("同 URI 换了权重", base, BuildKey.of(sha('b'), null, "voice", listOf(std)))
        assertNotEquals("加了索引", base, BuildKey.of(sha('a'), sha('c'), "voice", listOf(std)))
        assertNotEquals("换了索引", BuildKey.of(sha('a'), sha('c'), "voice", listOf(std)), BuildKey.of(sha('a'), sha('d'), "voice", listOf(std)))
        assertNotEquals("换了档位", base, BuildKey.of(sha('a'), null, "voice", listOf(b50)))
        assertNotEquals("换了角色 ID", base, BuildKey.of(sha('a'), null, "voice2", listOf(std)))
        val mix = RecipeKey("v2_40k", 35, Precision.OFFLINE_MIX16, 1, sha('e'), sha('f'))
        assertNotEquals("换了配方", base, BuildKey.of(sha('a'), null, "voice", listOf(mix)))
        assertNotEquals("配方修订", BuildKey.of(sha('a'), null, "voice", listOf(mix)), BuildKey.of(sha('a'), null, "voice", listOf(mix.copy(revision = 2))))
        assertEquals("档位按值排序，顺序无关", BuildKey.of(sha('a'), null, "v", listOf(std, b50)), BuildKey.of(sha('a'), null, "v", listOf(b50, std)))
        assertNotEquals("导出器修订", base, BuildKey.of(sha('a'), null, "voice", listOf(std), exporterRev = BuildKey.EXPORTER_REV + 1))
        assertNotEquals("长度前缀：分隔符无法串位", Canonical.join("a;b", "c"), Canonical.join("a", "b;c"))
    }

    @Test fun variantRecipesMustCarryFullDigests() {
        for (bad in listOf("", "abc", sha('a').take(12), sha('A'))) {
            try {
                RecipeKey("v2_40k", 35, Precision.LIVE_TAIL19, 1, bad, sha('b'))
                fail("附图配方不接受不完整摘要：$bad")
            } catch (_: IllegalArgumentException) {
            }
        }
        try {
            RecipeKey("", 35, Precision.OFFLINE_MIX16, 1, sha('a'), sha('b'))
            fail("附图配方必须指明 base")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals("v2_40k_L35_live_tail19_r1", RecipeKey("v2_40k", 35, Precision.LIVE_TAIL19, 1, sha('a'), sha('b')).recipeId)
    }

    @Test fun stagingReadsTheSourceOnceAndDigestsInTheSamePass() {
        val dir = tmp("stage")
        try {
            val data = ByteArray(200_000) { (it * 31).toByte() }
            var reads = 0
            var opened = 0
            val target = File(dir, "in.pth")
            val digest = PthConvert.stageWithDigest(target) { out ->
                opened++
                val counting = object : InputStream() {
                    val inner = ByteArrayInputStream(data)
                    override fun read(): Int = inner.read().also { reads++ }
                    override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len).also { if (it > 0) reads += it }
                }
                PthConvert.copyCancellable(counting, out) { false }
                true
            }
            assertEquals("源只打开一次", 1, opened)
            assertEquals("每个字节只读一遍", data.size, reads)
            assertEquals(bytesSha(data), digest)
            assertTrue(target.readBytes().contentEquals(data))
            assertNull("源打不开：没有摘要", PthConvert.stageWithDigest(File(dir, "x")) { false })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun keyedConvertOnceReusesOnlyTheSameContent() {
        val roles = tmp("cache")
        try {
            val staging = File(roles, ".pth-stage-solo-1").apply { mkdirs() }
            val gen = File(staging, "solo_stream_qdq.onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val result = PthImportResult("solo", 40_000, "v2", gen, null, null)
            val keyA = BuildKey.of(sha('a'), null, "solo", listOf(RecipeKey.qdq(35)))
            var runs = 0
            assertEquals(result, PthInstall.convertOnce(keyA, "content://x|solo.pth") { runs++; result })
            assertEquals("同内容：命中，不重跑", result, PthInstall.convertOnce(keyA, "content://x|solo.pth") { runs++; result })
            assertEquals(1, runs)
            val keyB = BuildKey.of(sha('b'), null, "solo", listOf(RecipeKey.qdq(35)))
            PthInstall.convertOnce(keyB, "content://x|solo.pth") { runs++; result }
            assertEquals("同 URI 换了权重：重跑", 2, runs)
            gen.writeBytes(byteArrayOf(9, 9, 9))
            PthInstall.convertOnce(keyA, "content://x|solo.pth") { runs++; result }
            assertEquals("产物被改过：命中重验失败，重跑", 3, runs)
            PthInstall.invalidate("content://x", "solo.pth")
            PthInstall.convertOnce(keyA, "content://x|solo.pth") { runs++; result }
            assertEquals("旧入口 invalidate(uri, name) 仍能清掉这次请求", 4, runs)
            PthInstall.invalidate(keyA)
            PthInstall.invalidate(keyB)
        } finally {
            roles.deleteRecursively()
        }
    }

    @Test fun cacheFollowsTheFinalRoleIdAfterARenamedRegistration() {
        val roles = tmp("rename")
        try {
            val staging = File(roles, ".pth-stage-solo-1").apply { mkdirs() }
            val bytes = byteArrayOf(7, 7, 7, 7)
            val gen = File(staging, "solo_stream_qdq.onnx").apply { writeBytes(bytes) }
            val key = BuildKey.of(sha('c'), null, "solo", listOf(RecipeKey.qdq(35)))
            val result = PthImportResult("solo", 40_000, "v2", gen, null, null, buildKey = key)
            PthInstall.convertOnce(key, "req|solo") { result }
            // 注册时发现同名不同权重，另存为 solo_2：暂存里的文件改成新前缀后整包发布。
            val other = File(roles, "solo").apply { mkdirs() }
            File(other, "solo_stream_qdq.onnx").writeBytes(byteArrayOf(1, 1, 1, 1))
            val final = File(roles, "solo_2").apply { mkdirs() }
            File(final, "solo_2_stream_qdq.onnx").writeBytes(bytes)
            staging.deleteRecursively()
            var runs = 0
            val unbound = PthInstall.convertOnce(key, "req|solo") { runs++; null }
            assertEquals("未绑定时同名的另一个角色（内容不同）绝不被当成命中", 1, runs)
            assertNull(unbound)
            staging.mkdirs(); gen.writeBytes(bytes)
            PthInstall.convertOnce(key, "req|solo") { result }
            PthInstall.bindFinal(key, "solo_2")
            gen.delete()
            val hit = PthInstall.convertOnce(key, "req|solo") { runs++; null }
            assertNotNull("绑定最终 ID 后命中", hit)
            assertEquals("solo_2", hit!!.vid)
            assertEquals(File(final, "solo_2_stream_qdq.onnx"), hit.generatorStd)
            assertEquals(1, runs)
            // 给装好的音色补快速声码器：要新做的那一份，给回装好的文件夹就没东西可补了。
            val fresh = result.copy(generatorStd = File(roles, ".pth-stage-solo-2/solo_stream_qdq.onnx"))
            assertEquals(fresh, PthInstall.convertOnce(key, "req|solo", reuse = false) { runs++; fresh })
            assertEquals(2, runs)
            assertEquals("补的那一趟不顶掉原来记着的", "solo_2", PthInstall.convertOnce(key, "req|solo") { runs++; null }?.vid)
            assertEquals(2, runs)
            PthInstall.invalidate(key)
        } finally {
            roles.deleteRecursively()
        }
    }

    private fun asset(root: File, payload: ByteArray, precision: Precision = Precision.OFFLINE_MIX16, qdq: String = sha('9')): GeneratorAsset {
        val stage = VoiceVariants.newStaging(root)
        val graph = File(stage, VoiceVariants.GRAPH_NAME).apply { writeBytes(payload) }
        return GeneratorAsset(graph, bytesSha(payload), qdq, RecipeKey("v2_40k", 35, precision, 1, sha('1'), sha('2')), 768, 40_000, true)
    }

    @Test fun variantPublishIsAtomicAndResolveChecksEveryField() {
        val root = tmp("variants")
        try {
            val published = VoiceVariants.publish(root, asset(root, byteArrayOf(1, 2, 3, 4)))
            assertTrue(published.graph.isFile)
            assertTrue("临时目录已整体改名", root.listFiles()!!.none { it.name.startsWith(".tmp-") })
            val key = published.key
            assertNotNull(VoiceVariants.resolve(root, sha('9'), key, 768, 40_000, true))
            assertNull("基础图摘要不符", VoiceVariants.resolve(root, sha('8'), key, 768, 40_000, true))
            assertNull("配方修订不符", VoiceVariants.resolve(root, sha('9'), key.copy(revision = 2), 768, 40_000, true))
            assertNull("特征维不符", VoiceVariants.resolve(root, sha('9'), key, 256, 40_000, true))
            assertNull("输出率不符", VoiceVariants.resolve(root, sha('9'), key, 768, 48_000, true))
            assertNull("相位接口不符", VoiceVariants.resolve(root, sha('9'), key, 768, 40_000, false))
            published.graph.writeBytes(byteArrayOf(9, 9, 9, 9))
            assertNull("图被改过：摘要重算不符", VoiceVariants.resolve(root, sha('9'), key, 768, 40_000, true))
            val again = VoiceVariants.publish(root, asset(root, byteArrayOf(5, 6, 7)))
            assertNotNull("不合格的旧附图被新发布替换", VoiceVariants.resolve(root, sha('9'), key, 768, 40_000, true))
            assertEquals(bytesSha(byteArrayOf(5, 6, 7)), again.graphSha256)
            val bad = asset(root, byteArrayOf(1))
            try {
                VoiceVariants.publish(root, bad.copy(graphSha256 = sha('0')))
                fail("摘要不符不得发布")
            } catch (_: IllegalArgumentException) {
            }
            assertFalse("失败只清自己的临时目录", bad.graph.parentFile!!.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun strictMetaRejectsUnknownSchemaAndPrecision() {
        val root = tmp("meta")
        try {
            val a = VoiceVariants.publish(root, asset(root, byteArrayOf(3, 3)))
            val meta = File(a.graph.parentFile, VoiceVariants.META_NAME)
            val ok = JSONObject(meta.readText())
            assertNotNull(VoiceVariants.decode(ok, a.graph))
            assertNull("新 schema：旧读者不误吃", VoiceVariants.decode(JSONObject(ok.toString()).put("schema", 2), a.graph))
            val unknown = JSONObject(ok.toString()).apply { getJSONObject("recipe").put("precision", "INT4") }
            assertNull("未识别的精度", VoiceVariants.decode(unknown, a.graph))
            val missing = JSONObject(ok.toString()).apply { remove("has_ph0") }
            assertNull("缺项", VoiceVariants.decode(missing, a.graph))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun interruptedOrBrokenVariantsNeverBlockTheBaseRole() {
        val filesDir = tmp("base")
        try {
            val stage = File(RoleManager.rolesDir(filesDir), ".pth-stage-keep").apply { mkdirs() }
            val std = File(stage, "keep_stream_qdq.onnx").apply { writeBytes(byteArrayOf(4, 4, 4)) }
            RoleManager.registerImportedRole(filesDir, "keep", std, null, null, 40_000, "v2", true)
            val root = VoiceVariants.root(filesDir)
            val live = RoleManager.liveGeneratorDigests(filesDir)
            assertEquals("按 manifest 摘要记录在用的基础图", setOf(bytesSha(byteArrayOf(4, 4, 4))), live)
            requireNotNull(live)
            // 中断的发布 + 残缺附图 + 他人引用的附图
            VoiceVariants.newStaging(root).also { File(it, "graph.onnx").writeBytes(byteArrayOf(1)) }
            val liveSha = live!!.first()
            File(root, "$liveSha/v2_40k_L35_offline_mix16_r1").mkdirs()
            VoiceVariants.publish(root, asset(root, byteArrayOf(8, 8), qdq = liveSha))
            VoiceVariants.publish(root, asset(root, byteArrayOf(6, 6), precision = Precision.LIVE_TAIL19, qdq = sha('7')))
            RoleManager.recoverPendingImports(filesDir)
            assertTrue("中断的临时目录被清掉", root.listFiles()!!.none { it.name.startsWith(".tmp-") })
            assertTrue("在用的附图保留", File(root, "$liveSha/v2_40k_L35_offline_mix16_r1/graph.onnx").isFile)
            assertEquals("没人引用的基础图附图按引用回收", 1, VoiceVariants.pruneUnreferenced(root, live))
            File(RoleManager.rolesDir(filesDir), "broken").apply { mkdirs(); File(this, "manifest.json").writeText("{") }
            assertNull("有角色读不出：不回收（宁可少回收）", RoleManager.liveGeneratorDigests(filesDir))
            File(RoleManager.rolesDir(filesDir), "broken").deleteRecursively()
            assertFalse(File(root, sha('7')).exists())
            assertTrue(File(root, liveSha).exists())
            // 附图目录整个坏掉，角色照常打开、照常选基础图。
            File(root, "$liveSha/v2_40k_L35_offline_mix16_r1/variant.json").writeText("{broken")
            val role = StreamQdqRole.open(File(RoleManager.rolesDir(filesDir), "keep"))
            assertEquals("keep_stream_qdq.onnx", role.generatorFor(NativeEngineConfig.Tier.STANDARD).name)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test fun importersBindTheFinalRoleIdAndKeyByContent() {
        fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")
        val convert = src("pthimport/PthConvert.kt")
        val run = convert.substringAfter("private fun runOnce(").substringBefore("private fun convert(")
        assertTrue("先落盘算摘要，再按内容去重", run.indexOf("stageWithDigest(inPth, stageInput)") in 0 until run.indexOf("PthInstall.convertOnce(key,"))
        assertFalse("不再按 URI + 显示名去重", convert.contains("PthInstall.convertOnce(convertOnceKey"))
        assertFalse("文件入口不再按路径 / 时间戳拼键", convert.contains("lastModified()}"))
        val vm = src("RvcViewModel.kt")
        assertTrue(vm.contains("converted.buildKey?.let { PthInstall.bindFinal(it, finalId) }"))
        assertTrue("提示用最终 ID", vm.contains("return VoiceDone(finalId, "))
        assertTrue(src("ModelHubNetwork.kt").contains("converted.buildKey?.let { com.rvc.app.pthimport.PthInstall.bindFinal(it, finalId) }"))
    }
}
