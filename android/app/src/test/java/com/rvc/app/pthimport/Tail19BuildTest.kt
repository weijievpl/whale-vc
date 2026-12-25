package com.rvc.app.pthimport

import com.rvc.app.nativeengine.HostNativeBuild
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * T-116 PR 2：端上用原 .pth 生成「实时末级 19 层 FP32」附图——配方身份、原权重核对、原子发布与残留清理。
 */
class Tail19BuildTest {
    private val kit = listOf(File("src/main/assets/pthkit.zip"), File("android/app/src/main/assets/pthkit.zip")).first { it.isFile }
    private fun tmp(tag: String): File = Files.createTempDirectory("t116-$tag-").toFile()
    private fun sha(c: Char) = c.toString().repeat(64)

    @Test fun recipeIdentityComesFromTheShippedTemplatesAndFiveStageBasesAreRefused() {
        for (base in Tail19Kit.SUPPORTED_BASES) for (frames in listOf(35, 55)) {
            val t = requireNotNull(Tail19Kit.fromZip(kit.inputStream(), base, frames))
            assertEquals("${base}_L${frames}_live_tail19_r1", t.key.recipeId)
            assertEquals("$base：改 19 个权重", 19, t.sourcePlan.rows.count { it.kind == 'W' } - t.plan.rows.count { it.kind == 'W' })
            assertNull(Tail19Kit.unsupportedReason(base))
        }
        for (base in listOf(Tail19Kit.baseOf(1, 32_000), Tail19Kit.baseOf(1, 48_000))) {
            val why = requireNotNull(Tail19Kit.unsupportedReason(base))
            assertTrue(why, why.contains("五级") && why.contains("标准 QDQ"))
            try {
                Tail19Kit.fromZip(kit.inputStream(), base, 35)
                fail("$base 不得推导出配方")
            } catch (_: Tail19Recipe.Rejected) {
            }
        }
        assertNull("没有这个底模", Tail19Kit.fromZip(kit.inputStream(), "v2_24k", 35))
        var opens = 0
        val first = Tail19Kit.keyFor("v2_40k", 35) { opens++; kit.inputStream() }
        val after = opens
        assertEquals("引擎与生成入口得到同一身份", requireNotNull(Tail19Kit.fromZip(kit.inputStream(), "v2_40k", 35)).key, first)
        assertEquals(first, Tail19Kit.keyFor("v2_40k", 35) { opens++; kit.inputStream() })
        assertEquals("同一进程只推导一次", after, opens)
    }

    /** 配方是按标准声码器推导的；MRF 款的残差块换了结构，最后一层还多一个偏置。 */
    @Test fun mrfVoicesKeepTheStandardGraph() {
        assertNull(Tail19Kit.unsupportedVocoder(PthTraits.STANDARD_VOCODER))
        val why = requireNotNull(Tail19Kit.unsupportedVocoder(PthTraits.MRF_VOCODER))
        assertTrue(why, why.contains("MRF HiFi-GAN") && why.contains("继续用标准 QDQ"))
        val run = HostNativeBuild.appFile("src/main/java/com/rvc/app/pthimport/Tail19Build.kt").readText().substringAfter("object Tail19Convert")
        val refused = run.indexOf("Tail19Kit.unsupportedVocoder(info.vocoder)?.let { throw Tail19Build.Refused(it) }")
        assertTrue("动手之前就拒绝", refused in 0 until run.indexOf("PthTemplateKit.extractNeeded("))
    }

    // ---- 原权重核对 ----

    private class W(val name: String, val dims: List<Int>, val data: FloatArray)

    private val plan = PthImport.Plan(
        listOf(
            PthImport.PlanRow('W', "conv.weight", "0", "", emptyList()),
            PthImport.PlanRow('W', "up.weight", "1", "", emptyList()),
            PthImport.PlanRow('F', "emb.weight", "", "", emptyList()),
        ),
    )

    private fun weights(seed: Int = 0) = listOf(
        W("conv.weight", listOf(2, 3), floatArrayOf(1f, -2f, 0.5f, 0.25f, 4f, -3f + seed * 0.1f)),
        W("up.weight", listOf(2, 2), floatArrayOf(0.1f, 0.2f, -0.3f, 0.4f)),
        W("emb.weight", listOf(3), floatArrayOf(7f, 8f, 9f)),
        W("unused.weight", listOf(1), floatArrayOf(seed.toFloat())),
    )

    private fun feed(ws: List<W>): (PthImport.WeightSink) -> Unit = { sink -> ws.forEach { sink.onWeight(it.name, it.data, it.dims) } }

    /** 与 [PthImport.build] 同一套片段写法：模板头 + 每个 initializer 一段 graph。 */
    private fun fragments(ws: List<W>): List<ByteArray> = ws.flatMap { w ->
        val axis = plan.rows.firstOrNull { it.kind == 'W' && it.name == w.name }?.src?.toInt()
        when {
            axis != null -> PthImport.quantizeWeight(w.data, w.dims, axis).let { q ->
                listOf(
                    PthImport.initMsg("${w.name}_quantized", PthImport.INT8, w.dims, q.data),
                    PthImport.initMsg("${w.name}_scale", PthImport.FLOAT, listOf(w.dims[axis]), PthImport.littleEndian(q.scale)),
                )
            }
            w.name == "emb.weight" -> listOf(PthImport.initMsg(w.name, PthImport.FLOAT, w.dims, PthImport.littleEndian(w.data)))
            else -> emptyList()
        }
    }

    private fun varint(v0: Int): ByteArray {
        var v = v0
        val out = ArrayList<Byte>()
        while (v >= 0x80) { out += ((v and 0x7f) or 0x80).toByte(); v = v ushr 7 }
        out += v.toByte()
        return out.toByteArray()
    }

    /** 电脑导出的布局：整张图只有一个 graph 字段。 */
    private fun singleGraph(parts: List<ByteArray>): ByteArray {
        val body = parts.map { m -> OnnxGraph.scan(m).single().let { m.copyOfRange(it.payloadStart, it.end) } }.fold(ByteArray(0)) { a, b -> a + b }
        return byteArrayOf(0x08, 0x08) + byteArrayOf(0x3a) + varint(body.size) + body
    }

    @Test fun onlyTheOriginalWeightsPassTheSourceCheck() {
        val dir = tmp("match")
        try {
            val base = File(dir, "v_stream_qdq.onnx")
            for (layout in listOf<(List<ByteArray>) -> ByteArray>({ p -> p.fold(ByteArray(0)) { a, b -> a + b } }, ::singleGraph)) {
                base.writeBytes(layout(fragments(weights())))
                assertNull("原文件：逐张量一致", SourceMatch.firstMismatch(base, plan, feed(weights())))
                assertEquals("换了一个权重就对不上", "conv.weight", SourceMatch.firstMismatch(base, plan, feed(weights(seed = 1))))
                val otherFloat = weights().map { if (it.name == "emb.weight") W(it.name, it.dims, floatArrayOf(7f, 8f, 9.5f)) else it }
                assertEquals("浮点权重也核对", "emb.weight", SourceMatch.firstMismatch(base, plan, feed(otherFloat)))
                assertEquals("缺张量不算通过", "up.weight", SourceMatch.firstMismatch(base, plan, feed(weights().filter { it.name != "up.weight" })))
            }
            base.writeBytes(fragments(weights()).drop(1).fold(ByteArray(0)) { a, b -> a + b })
            assertEquals("基础图里没有这个权重", "conv.weight", SourceMatch.firstMismatch(base, plan, feed(weights())))
            val whole = fragments(weights()).first()
            try {
                InitializerDigests.read(ByteArrayInputStream(whole.copyOf(whole.size - 1)), setOf("conv.weight_quantized"))
                fail("截断的文件不得当成读完")
            } catch (_: EOFException) {
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun sharedWeightQuantizationKeepsTheExporterRule() {
        val q = PthImport.quantizeWeight(floatArrayOf(1f, -2f, 0.5f, 0f, 0f, 0f), listOf(2, 3), 0)
        assertEquals("每通道 2·|max|/254", 2f * 2f / 254f, q.scale[0], 0f)
        assertEquals("全零通道缩放取 1", 1f, q.scale[1], 0f)
        assertEquals(-127, q.data[1].toInt())
        assertEquals(32, q.data[2].toInt())
        assertTrue(q.data.drop(3).all { it.toInt() == 0 })
        val columns = PthImport.quantizeWeight(floatArrayOf(1f, 10f, -1f, 4f), listOf(2, 2), 1)
        assertEquals("按轴 1 取通道", listOf(127, 127, -127, 51), columns.data.map { it.toInt() })
    }

    // ---- 发布事务 ----

    private val key = RecipeKey("v2_40k", 35, Precision.LIVE_TAIL19, 1, sha('a'), sha('b'))
    private val target = Tail19Target(sha('c'), 768, 48_000)
    private val pass: (File) -> ModelCheck.DryRun = { ModelCheck.DryRun(null, 16_800) }
    private fun leftovers(root: File) = root.walkTopDown().filter { it.isFile }.map { it.name }.toList()

    @Test fun publishBuildsOnceThenReusesTheAcceptedVariant() {
        val root = File(tmp("publish"), "voice_variants")
        try {
            var builds = 0
            val build: (File) -> Unit = { builds++; it.writeBytes(byteArrayOf(1, 2, 3)) }
            val first = Tail19Build.publish(root, target, key, {}, build, pass)
            assertEquals(File(root, "${target.baseSha256}/${key.recipeId}/graph.onnx").absoluteFile, first.graph.absoluteFile)
            assertFalse("附图本身不带相位输入，加载时再改写", first.hasPh0)
            assertEquals(first, Tail19Build.publish(root, target, key, {}, build, pass))
            assertEquals("已有合格附图：不重做", 1, builds)
            first.graph.writeBytes(byteArrayOf(9))
            Tail19Build.publish(root, target, key, {}, build, pass)
            assertEquals("附图损坏：重做", 2, builds)
            assertNotNull(VoiceVariants.resolve(root, target.baseSha256, key, 768, 48_000, hasPh0 = false))
            assertTrue(root.listFiles()!!.none { it.name.startsWith(".tmp-") })
        } finally {
            root.parentFile.deleteRecursively()
        }
    }

    @Test fun failureRejectionAndCancelLeaveNothingBehind() {
        val root = File(tmp("fail"), "voice_variants")
        try {
            val write: (File) -> Unit = { it.writeBytes(byteArrayOf(1, 2, 3)) }
            try {
                Tail19Build.publish(root, target, key, {}, { write(it); error("构图中断") }, pass)
                fail("构图失败必须抛出")
            } catch (e: IllegalStateException) {
                assertEquals("生成失败：构图中断", Tail19Build.userMessage(e))
            }
            assertEquals(emptyList<String>(), leftovers(root))
            try {
                Tail19Build.publish(root, target, key, {}, write) { ModelCheck.DryRun("干跑 audio 输出长度 1 ≠ 期望 16800", 1) }
                fail("干跑不过不得发布")
            } catch (e: Tail19Build.Refused) {
                assertTrue(Tail19Build.userMessage(e).startsWith("生成的文件没通过检查"))
            }
            assertEquals(emptyList<String>(), leftovers(root))
            // 三个取消点：开始前、构图后、干跑后。
            for (stopAt in 1..3) {
                var checks = 0
                try {
                    Tail19Build.publish(root, target, key, { if (++checks == stopAt) throw PthImportCancelled() }, write, pass)
                    fail("第 $stopAt 个取消点没有生效")
                } catch (_: PthImportCancelled) {
                }
                assertEquals("取消点 $stopAt", emptyList<String>(), leftovers(root))
            }
            assertNull(VoiceVariants.resolve(root, target.baseSha256, key, 768, 48_000, hasPh0 = false))
        } finally {
            root.parentFile.deleteRecursively()
        }
    }

    @Test fun aRoleScanDuringGenerationKeepsTheWorkInProgress() {
        val root = File(tmp("scan"), "voice_variants")
        try {
            val orphan = VoiceVariants.newStaging(root).also { File(it, "graph.onnx").writeBytes(byteArrayOf(1)) }
            val asset = Tail19Build.publish(root, target, key, {}, {
                it.writeBytes(byteArrayOf(4, 5, 6))
                VoiceVariants.recover(root) // 角色列表刷新会走到这里
                assertTrue("正在写的目录不能被当成中断残留删掉", it.isFile)
            }, pass)
            assertTrue(asset.graph.isFile)
            assertFalse("真正中断留下的照样清掉", orphan.exists())
        } finally {
            root.parentFile.deleteRecursively()
        }
    }
}
