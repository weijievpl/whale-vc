/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.RoleManager
import com.rvc.app.RoleRegistrationPolicy
import com.rvc.app.nativeengine.DecoderFixtures
import com.rvc.app.nativeengine.FrontGraph
import com.rvc.app.nativeengine.OnnxPieces
import com.rvc.app.nativeengine.OnnxReference
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-189：导入时顺手做的快速声码器权重、它在音色文件夹里的存取，以及切下来交给 ORT 的前半张图。 */
class FastDecoderTest {
    @get:Rule val folder = TemporaryFolder()
    private val base = "v2_40k"
    private val shape = DecoderFixtures.small(base)
    private val weights = DecoderFixtures.weights(base, shape)
    private val template by lazy { folder.newFile("f32.onnx").apply { writeBytes(DecoderFixtures.kitBytes("${base}_L35_f32.onnx")) } }

    private fun floats(t: OnnxReference.Tensor) = FloatArray(t.v.size) { t.v[it].toFloat() }

    /** 走一遍导入时的顺序，返回没做成的原因。原来的模型该收到的权重必须一张不少、一个数不变。 */
    private fun import(
        dir: File, vocoder: String = PthTraits.STANDARD_VOCODER, pitch: Boolean = true, shape: DecoderShape? = this.shape,
        weights: Map<String, OnnxReference.Tensor> = this.weights, peak: Float = 40f,
    ): String? {
        val maker = DecoderImport.start(dir, vocoder, pitch, shape)
        val received = ArrayList<String>()
        val sink = maker.beside { name, data, dims ->
            assertArrayEquals(floats(weights.getValue(name)), data, 0f)
            assertEquals(weights.getValue(name).dims.toList(), dims)
            received += name
        }
        for ((name, t) in weights) sink.onWeight(name, floats(t), t.dims.toList())
        assertEquals(weights.keys.toList(), received)
        maker.measured(mapOf("/dec/a" to -peak, "/enc_p/b" to -9e9f), mapOf("/dec/a" to 1f, "/enc_p/b" to 9e9f))
        return maker.finish(template)
    }

    private fun voiceGraph(weight: OnnxReference.Tensor): ByteArray = ByteArrayOutputStream().also {
        InitializerWriter.writeFloat(it, "n.${DecoderPack.VOICE_WEIGHT}", weight.dims.toList(), floats(weight))
    }.toByteArray()

    @Test fun importMakesOneFileThatBelongsToThisVoiceOnly() {
        val dir = folder.newFolder()
        assertNull(import(dir))
        val pack = FastDecoder.find(dir).pack!!
        assertEquals(shape.stages, pack.shape.stages)
        assertEquals(listOf(FastDecoder.FILE), dir.list()!!.toList())

        val mine = weights.getValue("n.dec.ups.0.weight")
        val graph = folder.newFile().apply { writeBytes(voiceGraph(mine)) }
        assertEquals("和模型里那张权重的摘要一致", InitializerDigests.read(graph, setOf("n.dec.ups.0.weight")).values.single(), pack.voice)
        val other = folder.newFolder()
        assertNull(import(other, weights = weights + ("n.dec.ups.0.weight" to OnnxReference.Tensor(mine.dims, mine.v.copyOf().also { it[0] += 0.5 }))))
        assertNotEquals("换一个音色就不同", pack.voice, FastDecoder.find(other).pack!!.voice)
    }

    @Test fun whatItCannotHandleIsNotedAndTheVoiceStillInstalls() {
        fun refused(expected: String, run: (File) -> String?) {
            val dir = folder.newFolder()
            val why = run(dir)!!
            assertTrue(why, why.contains(expected))
            assertEquals("只留一句原因", listOf(FastDecoder.NOTE), dir.list()!!.toList())
            FastDecoder.find(dir).let { assertNull(it.pack); assertEquals(why, it.reason) }
        }
        refused(PthTraits.MRF_VOCODER) { import(it, vocoder = PthTraits.MRF_VOCODER) }
        refused("没有音高") { import(it, pitch = false) }
        refused("不认识") { import(it, shape = null) }
        refused("半精度装不下") { import(it, peak = 600f) }
        refused("半精度装不下") { import(it, peak = Float.NaN) }
        val name = "n.dec.resblocks.4.convs1.1.weight"
        val huge = weights.getValue(name).let { t -> OnnxReference.Tensor(t.dims, t.v.copyOf().also { it[7] = 70000.0 }) }
        refused("超出半精度范围") { import(it, weights = weights + (name to huge)) }
        refused("缺少 dec.conv_post.weight") { import(it, weights = weights - "n.dec.conv_post.weight") }
        refused("应当是") { import(it, shape = DecoderFixtures.small("v2_48k")) }
        assertEquals(FastDecoder.OLD_VOICE, FastDecoder.find(folder.newFolder()).reason)
    }

    /** 以前装的音色重新导入同一份 .pth：只多出一个新文件，别的字节都不动；坏掉的能修好，好的不重写。 */
    @Test fun importingAnOldVoiceAgainOnlyAddsTheNewFile() {
        val files = folder.newFolder()
        val roles = RoleManager.rolesDir(files).apply { mkdirs() }
        var round = 0
        fun register(withDecoder: Boolean): RoleRegistrationPolicy.Outcome {
            val stage = File(roles, ".pth-stage-mira-${round++}").apply { mkdirs() }
            val std = File(stage, "mira_stream_qdq.onnx").apply { writeText("同一份权重") }
            if (withDecoder) assertNull(import(stage))
            return RoleManager.registerImportedRoleDetailed(files, "mira", std, null, null, 40000, "v2", true).outcome
        }
        fun snapshot(dir: File) = dir.listFiles()!!.associate { it.name to sha256Of(it) }

        assertEquals(RoleRegistrationPolicy.Outcome.CREATED, register(withDecoder = false))
        val home = File(roles, "mira")
        File(home, "custom_cover.webp").writeText("用户放的图片")
        val before = snapshot(home)
        assertEquals(FastDecoder.OLD_VOICE, FastDecoder.find(home).reason)

        assertEquals(RoleRegistrationPolicy.Outcome.REUSED_SAME, register(withDecoder = true))
        assertEquals(before, snapshot(home) - FastDecoder.FILE)
        assertNotNull(FastDecoder.find(home).pack)
        assertEquals("暂存收拾干净", listOf("mira"), roles.list()!!.toList())

        val made = File(home, FastDecoder.FILE)
        made.setLastModified(1_000_000_000_000L)
        register(withDecoder = true)
        assertEquals("好的不重写", 1_000_000_000_000L, made.lastModified())

        made.writeBytes(made.readBytes().also { it[it.size - 100] = (it[it.size - 100] + 1).toByte() })
        assertTrue(FastDecoder.find(home).reason!!.contains("坏了"))
        register(withDecoder = true)
        assertNotNull("坏掉的换成新的", FastDecoder.find(home).pack)
        assertEquals(before, snapshot(home) - FastDecoder.FILE)
    }

    /** 真实的 8 位模板加上各层权重的占位，和装好的音色是同一种拼法。 */
    private fun installed(template: String, tag: Float): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(DecoderFixtures.kitBytes("${template}_qdq.onnx"))
        fun put(name: String) = out.write(PthImport.initMsg(name, PthImport.FLOAT, listOf(1), PthImport.littleEndian(floatArrayOf(tag))))
        for (row in PthImport.parsePlan(DecoderFixtures.kitBytes("$template.plan").toString(Charsets.UTF_8)).rows) when (row.kind) {
            'F' -> put(row.name)
            'A' -> { put(row.name + "_scale"); put(row.name + "_zero_point") }
            'W' -> { put(row.name); put(row.name + "_quantized"); put(row.name + "_scale"); put(row.name + "_zero_point") }
            'B' -> { put(row.name + "_quantized"); put(row.name + "_quantized_scale"); put(row.name + "_quantized_zero_point") }
        }
        return out.toByteArray()
    }

    @Test fun theFrontOfEveryTemplateIsCutCleanly() {
        for (template in TemplateFit.templates.keys.flatMap { listOf("${it}_L35", "${it}_L55") }) {
            val whole = OnnxPieces(ByteBuffer.wrap(installed(template, 1f)))
            val bytes = ByteArrayOutputStream().also { FrontGraph.cut(whole, 192, if (template.endsWith("55")) 55 else 35, it) }.toByteArray()
            val front = OnnxPieces(ByteBuffer.wrap(bytes))
            assertEquals(setOf("phone", "pitch"), front.inputs.keys)
            val known = HashSet(front.inputs.keys + front.constants.keys + "")
            for (node in front.nodes) {
                assertTrue("$template 的 ${node.name} 缺输入", known.containsAll(node.inputs))
                known += node.outputs
            }
            assertTrue(FrontGraph.OUTPUT in known)
            val originals = whole.nodes.associateBy { it.outputs }
            for (node in front.nodes) assertArrayEquals(whole.read(originals.getValue(node.outputs).body), front.read(node.body))
            assertTrue("声码器的权重一张都没带", front.constants.keys.none { it.startsWith("n.dec.") })
            val used = front.nodes.flatMap { it.inputs }.toSet()
            assertTrue("没有多余的权重", front.constants.keys.all { it in used })
            assertTrue(front.constants.size > 100)
            assertTrue(bytes.size < whole.nodes.sumOf { it.body.to - it.body.from })
        }
    }

    @Test fun theFrontIsCutOnceAndAgainWhenTheVoiceChanges() {
        val dir = folder.newFolder()
        val generator = File(dir, "mira_stream_qdq.onnx").apply { writeBytes(installed("v2_40k_L35", 1f)) }
        val first = FrontGraph.prepare(generator, "a".repeat(64), 192, 35)
        assertEquals("mira_stream_qdq.front.onnx", first.file.name)
        assertNull(ModelCheck.onnxProblem(first.file))
        assertEquals(InitializerDigests.digest(PthImport.littleEndian(floatArrayOf(1f))), first.voice)
        first.file.setLastModified(1_000_000_000_000L)
        val again = FrontGraph.prepare(generator, "a".repeat(64), 192, 35)
        assertEquals(first.voice, again.voice)
        assertEquals("切过就不再切", 1_000_000_000_000L, again.file.lastModified())

        generator.writeBytes(installed("v2_40k_L35", 2f))
        val changed = FrontGraph.prepare(generator, "b".repeat(64), 192, 35)
        assertNotEquals(first.voice, changed.voice)
        assertNotEquals(first.identity, changed.identity)
        assertNotEquals(1_000_000_000_000L, changed.file.lastModified())

        // 写到一半断电留下的短文件不当成切好的。
        changed.file.writeBytes(ByteArray(10))
        assertTrue(FrontGraph.prepare(generator, "b".repeat(64), 192, 35).file.length() > 10)

        generator.writeBytes(DecoderFixtures.kitBytes("v2_40k_L35_qdq.onnx"))
        assertThrows(OnnxPieces.Unfit::class.java) { FrontGraph.prepare(generator, "c".repeat(64), 192, 35) }
        assertFalse("没切成就不留半成品", dir.list()!!.any { it.endsWith(".tmp") })
    }
}
