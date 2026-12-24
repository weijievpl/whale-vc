/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.NoticePolicy
import com.rvc.app.NoticeTone
import com.rvc.app.PlainWords
import java.io.File
import java.util.zip.ZipFile
import kotlin.io.path.createTempDirectory
import kotlin.math.PI
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** T-133：v1 / v2、有没有音高、标准还是 MRF 声码器，都用安装包里同一套模板转换。 */
class AnyStructureTest {
    private val kit = listOf(File("src/main/assets/pthkit.zip"), File("android/app/src/main/assets/pthkit.zip")).first { it.isFile }
    private val bases = TemplateFit.templates.keys
    private val stems = bases.flatMap { listOf("${it}_L35", "${it}_L55") }

    private class Template(val plan: PthImport.Plan, val f32: ByteArray, val qdq: ByteArray)

    private fun kitFile(leaf: String): ByteArray = ZipFile(kit).use { z -> z.getInputStream(z.getEntry(leaf)).use { it.readBytes() } }
    private fun template(stem: String) = Template(
        PrecisionPlan.parseStrict(kitFile("$stem.plan").toString(Charsets.UTF_8)), kitFile("${stem}_f32.onnx"), kitFile("${stem}_qdq.onnx"),
    )

    /** 配方里的每张权重；归一化过的在文件里存成两半。 */
    private fun weightRows(plan: PthImport.Plan) = plan.rows.filter { it.kind == 'R' }
    private fun stored(row: PthImport.PlanRow): List<String> = if (row.algo == "wn") listOf("${row.src}_g", "${row.src}_v") else listOf(row.src)

    /** 成品里除了模板自带的，配方还要写进去哪些。 */
    private fun written(plan: PthImport.Plan): Set<String> = plan.rows.flatMap { row ->
        when (row.kind) {
            'W' -> listOf("_quantized", "_scale", "_zero_point").map { row.name + it }
            'B' -> listOf("_quantized", "_quantized_scale", "_quantized_zero_point").map { row.name + it }
            'A' -> listOf("_scale", "_zero_point").map { row.name + it }
            'F' -> listOf(row.name)
            else -> emptyList()
        }
    }.toSet()

    private fun text(b: ByteArray, s: OnnxGraph.Span) = String(b, s.payloadStart, s.end - s.payloadStart)

    // ---- MRF HiFi-GAN ----

    /** 照 Applio 的 HiFiGANMRFGenerator 数出全部权重，配方要正好读到这些，一张不多、一张不少。 */
    @Test fun everyMrfWeightIsReadExactlyOnce() {
        for (base in bases) {
            val applio = ArrayList<String>()
            fun layer(name: String, normalised: Boolean) {
                applio += if (normalised) listOf("$name.weight_g", "$name.weight_v", "$name.bias") else listOf("$name.weight", "$name.bias")
            }
            for (name in listOf("conv_pre", "conv_post")) layer("dec.$name", normalised = true)
            for (name in listOf("cond", "m_source.l_linear")) layer("dec.$name", normalised = false)
            for (stage in TemplateFit.templates.getValue(base).rates.indices) {
                layer("dec.upsamples.$stage", normalised = true)
                layer("dec.noise_convs.$stage", normalised = false)
                for (block in 0..2) for (depth in 0..2) for (conv in 1..2) layer("dec.mrfs.$stage.$block.layers.$depth.conv$conv", normalised = true)
            }
            val t = template("${base}_L35")
            val adapted = MrfTemplate.adapt(t.plan, t.f32, t.qdq, harmonics = 9).plan
            assertEquals(base, applio.sorted(), weightRows(adapted).filter { it.src.startsWith("dec.") }.flatMap(::stored).sorted())
            assertEquals("泛音条数跟着模型走", listOf(1, 9), weightRows(adapted).single { it.src == PthTraits.SOURCE_MIX }.dims)
        }
    }

    /** 该改的三处都改到，别的节点逐字节不动，改完没有接空的输入。 */
    @Test fun theMrfRewriteChangesThoseThreeThingsAndNothingElse() {
        for (stem in stems) {
            val t = template(stem)
            val adapted = MrfTemplate.adapt(t.plan, t.f32, t.qdq, harmonics = 9)
            PrecisionPlan.parseStrict(Tail19Recipe.planText(adapted.plan))
            val quantized = Triple(t.qdq, adapted.qdq, written(adapted.plan))
            for (graph in listOf(Triple(t.f32, adapted.f32, weightRows(adapted.plan).map { it.name }.toSet()), quantized)) {
                val before = OnnxGraph.read(graph.first)
                val after = OnnxGraph.read(graph.second)
                fun nodes(m: OnnxGraph.Model) = m.nodes.map { String(it.raw, Charsets.ISO_8859_1) }
                assertEquals("$stem：换掉音源常数和最后一层", 2, (nodes(before) - nodes(after).toSet()).size)
                assertEquals("$stem：量化图多一个偏置的反量化", if (graph === quantized) 3 else 2, (nodes(after) - nodes(before).toSet()).size)

                val outputs = after.nodes.flatMap { it.outputs }
                assertEquals("$stem：没有重名的输出", outputs.size, outputs.toSet().size)
                val known = after.declared + graph.third + outputs
                assertEquals("$stem：没有接空的输入", emptyList<String>(), after.nodes.flatMap { it.inputs }.filter { it.isNotEmpty() && it !in known })

                val sine = after.nodes.single { it.op == "Sin" && it.outputs[0].contains("l_sin_gen") }
                val angle = after.nodes.single { sine.inputs[0] in it.outputs }
                val turns = after.nodes.filter { node -> node.op == "Constant" && node.outputs[0] in angle.inputs }.mapNotNull(OnnxGraph::floatConstant).single()
                assertEquals(listOf(1, 1, 9), turns.first)
                assertArrayEquals("$stem：基频和 8 条泛音", FloatArray(9) { (2 * PI * (it + 1)).toFloat() }, turns.second, 0f)
                val last = after.nodes.single { it.op == "Conv" && it.inputs[1].startsWith("n.dec.conv_post.weight") }
                assertEquals("$stem：最后一层带偏置", "n.dec.conv_post.bias", last.inputs[2])

                val stale = shapeRecords(graph.first) - shapeRecords(graph.second)
                assertEquals("$stem：形状变了的记录都删掉", 10, stale.size)
                assertTrue("$stem：$stale", stale.all { it.startsWith("/dec/m_source/") } && angle.outputs[0] in stale)
            }
        }
    }

    private fun shapeRecords(bytes: ByteArray): Set<String> {
        val graph = OnnxGraph.scan(bytes).single { it.field == 7 }
        return OnnxGraph.scan(bytes, graph.payloadStart, graph.end).filter { it.field == 13 }
            .map { record -> text(bytes, OnnxGraph.scan(bytes, record.payloadStart, record.end).first { it.field == 1 }) }.toSet()
    }

    // ---- 没有音高的模型（f0 = 0） ----

    /**
     * 无音高模型和带音高的是同一张网，只是少了几层。把模板里那几层填零，两路音高输入就再也到不了声音，
     * 剩下的计算和原模型一致。这里在每张模板图上从输入往后走一遍来确认。
     */
    @Test fun withThoseLayersZeroedThePitchCannotReachTheSound() {
        for (stem in stems) for (kind in listOf("f32", "qdq")) {
            val model = OnnxGraph.read(kitFile("${stem}_$kind.onnx"))
            // 查零表得零；权重和偏置全是零的卷积，输入是什么都输出零。
            fun silent(node: OnnxGraph.Node) = when (node.op) {
                "Gather" -> node.inputs[0] == "n.${PthTraits.PITCH_EMBEDDING}"
                "Conv" -> node.inputs.size == 3 && node.inputs.drop(1).all { it.startsWith("n.dec.noise_convs.") }
                else -> false
            }
            fun reaches(input: String, blocked: (OnnxGraph.Node) -> Boolean): Boolean {
                val seen = hashSetOf(input)
                for (node in model.nodes) if (!blocked(node) && node.inputs.any { it in seen }) seen += node.outputs
                return "audio" in seen
            }
            for (input in listOf("pitch", "pitchf")) {
                assertTrue("$stem $kind：平时 $input 管用", reaches(input) { false })
                assertFalse("$stem $kind：填零后 $input 不管用", reaches(input, ::silent))
            }
            assertTrue("$stem $kind：特征照常走到声音", reaches("phone", ::silent))
        }
    }

    @Test fun missingPitchLayersAreFilledWithZeros() {
        for (base in bases) {
            val stages = TemplateFit.templates.getValue(base).rates.indices
            val absent = listOf(PthTraits.PITCH_EMBEDDING, "dec.m_source.l_linear.weight", "dec.m_source.l_linear.bias") +
                stages.flatMap { listOf("dec.noise_convs.$it.weight", "dec.noise_convs.$it.bias") }
            val names = weightRows(template("${base}_L35").plan).map { it.src }
            assertEquals("$base：无音高模型少的正是这几张", absent.sorted(), names.filter(PthTraits::isPitchPart).sorted())
        }
        val plan = PthImport.parsePlan(
            "R\tphone\t${PthTraits.PHONE_EMBEDDING}\tplain\t2,3\nR\tpitch\t${PthTraits.PITCH_EMBEDDING}\tplain\t4,2\n" +
                "R\tmix\t${PthTraits.SOURCE_MIX}\tplain\t1,1\nR\tnoise\tdec.noise_convs.0.weight\tplain\t2,1,4",
        )
        val phone = PthTraits.PHONE_EMBEDDING to PthFixture.noise(2, 3)
        withPth(mapOf("weight" to mapOf(phone), "f0" to 0)) { p ->
            assertEquals(0, PthImport.info(p).f0)
            val got = HashMap<String, FloatArray>()
            PthImport.weightsToSink(p, plan) { name, data, dims -> got[name] = data; assertEquals(dims.fold(1, Int::times), data.size) }
            assertTrue("有的照读", got.getValue("phone").any { it != 0f })
            for (name in listOf("pitch", "mix", "noise")) assertTrue("$name 填零", got.getValue(name).all { it == 0f })
        }
        // 只缺一部分是文件坏了，补零会悄悄变成别的声音。
        withPth(mapOf("weight" to mapOf(phone, PthTraits.SOURCE_MIX to PthFixture.noise(1, 1)))) { p ->
            try {
                PthImport.weightsToSink(p, plan) { _, _, _ -> }
                fail("缺一半也补零")
            } catch (e: IllegalArgumentException) {
                assertEquals(PthImportErrors.ERR_STRUCTURE_MISMATCH, PthImportErrors.userMessage(e))
            }
        }
        val zeros = PthImport.quantizeWeight(FloatArray(6), listOf(2, 3), axis = 0)
        assertArrayEquals("全零的权重量化后还是零，缩放不会是零", floatArrayOf(1f, 1f), zeros.scale, 0f)
        assertArrayEquals(ByteArray(6), zeros.data)
    }

    // ---- 真实尺寸走一遍 ----

    private fun <R> withPth(root: Map<String, Any?>, block: (PthImport.Pth) -> R): R {
        val dir = createTempDirectory("structure").toFile()
        try {
            return PthImport.openPth(PthFixture.write(File(dir, "voice.pth"), root)).use(block)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun aPitchlessV1ModelBecomesACompleteGraph() {
        val t = template("v1_40k_L35")
        val i = convertFullSize(t, mapOf("version" to "v1", "sr" to "40k", "f0" to 0)) { !PthTraits.isPitchPart(it) }
        assertEquals(PthImport.Info("v1", 40_000, 0, emptyList(), speakers = 109), i)
        val calibration = createTempDirectory("cal").toFile()
        try {
            val cal = PthImport.readCal(File(calibration, "cal.bin").apply { writeBytes(kitFile("cal.bin")) }, emb = 256)
            assertTrue("v1 用 256 维的校准特征", cal.phone.isNotEmpty() && cal.phone.all { p -> p.size == 100 * 256 && p.all(Float::isFinite) && p.any { it != 0f } })
        } finally {
            calibration.deleteRecursively()
        }
    }

    @Test fun anMrfModelBecomesACompleteGraph() {
        val t = template("v2_32k_L35")
        val adapted = MrfTemplate.adapt(t.plan, t.f32, t.qdq, harmonics = 9)
        val i = convertFullSize(Template(adapted.plan, adapted.f32, adapted.qdq), mapOf("version" to "v2", "sr" to 32_000, "f0" to true, "vocoder" to "MRF HiFi-GAN")) { true }
        assertEquals(PthImport.Info("v2", 32_000, 1, emptyList(), vocoder = PthTraits.MRF_VOCODER, speakers = 109), i)
    }

    /** 按配方造一个真实尺寸的模型，除了要 ORT 的校准全走一遍，成品里配方要的一样都不能少。 */
    private fun convertFullSize(t: Template, facts: Map<String, Any?>, keep: (String) -> Boolean): PthImport.Info {
        val weight = LinkedHashMap<String, Any?>()
        weightRows(t.plan).filter { keep(it.src) }.forEachIndexed { i, row ->
            val dims = row.dims.toIntArray()
            when (row.algo) {
                // Applio 用的是新版 PyTorch 的写法。
                "wn" -> {
                    val layer = row.src.removeSuffix(".weight") + ".parametrizations.weight.original"
                    weight[layer + "0"] = PthFixture.noise(dims[0], 1, 1, seed = i)
                    weight[layer + "1"] = PthFixture.noise(*dims, seed = i)
                }
                "T" -> weight[row.src] = PthFixture.noise(*dims.reversedArray(), seed = i)
                "row0" -> weight[row.src] = PthFixture.noise(1, dims.fold(1, Int::times), seed = i)
                else -> weight[row.src] = PthFixture.noise(*dims, seed = i)
            }
        }
        return withPth(facts + ("weight" to weight)) { p ->
            val dir = createTempDirectory("full").toFile()
            try {
                val info = PthImport.info(p)
                assertNull(PthConvert.checkAdmissible(info))
                val quantized = File(dir, "int8")
                val names = t.plan.rows.filter { it.kind == 'A' }.map { it.name }
                val ranges = PthImport.Ranges(names.associateWith { -1f }, names.associateWith { 3f })
                val f32 = File(dir, "f32.tpl").apply { writeBytes(t.f32) }
                val qdq = File(dir, "qdq.tpl").apply { writeBytes(t.qdq) }
                val pending = PthImport.assemble(t.plan, { PthImport.weightsToSink(p, t.plan, it) }, f32, File(dir, "f32"), quantized)
                val made = File(dir, "voice.onnx")
                PthImport.finish(t.plan, qdq, ranges, pending, quantized, made)
                assertNull(ModelCheck.onnxProblem(made))
                assertEquals("配方要的一样都不少", written(t.plan), InitializerDigests.read(made, written(t.plan)).keys)
                info
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    // ---- 该用哪套模板 ----

    @Test fun theTableMatchesTheShippedTemplates() {
        fun first(node: OnnxGraph.Node, attribute: String): Int {
            val b = node.raw
            val fields = OnnxGraph.scan(b).filter { it.field == 5 }.map { OnnxGraph.scan(b, it.payloadStart, it.end) }
                .first { f -> f.any { it.field == 1 && text(b, it) == attribute } }
            return b[fields.first { it.field == 8 }.payloadStart].toInt()
        }
        assertEquals("安装包里有几套，表里就有几套", 12, stems.size)
        for (stem in stems) {
            val base = stem.substringBeforeLast('_')
            val (version, rate) = base.split('_')
            val t = template(stem)
            val expected = TemplateFit.templates.getValue(base)
            val ups = OnnxGraph.read(t.f32).nodes.filter { it.op == "ConvTranspose" && it.inputs[1].startsWith("n.dec.ups.") }
            assertEquals(stem, expected.rates, ups.map { first(it, "strides") })
            assertEquals(stem, expected.kernels, ups.map { first(it, "kernel_shape") })
            assertEquals(stem, rate.removeSuffix("k").toInt() * 1000, expected.sampleRate)
            assertEquals(base, TemplateFit.base(version, expected.sampleRate))

            val shapes = weightRows(t.plan).associate { row -> stored(row).last() to row.dims.map(Int::toLong).toLongArray() }
            assertEquals("$stem：光看形状就认得出", expected.sampleRate, TemplateFit.sampleRate(version, shapes, emptyList()))
            val pitchless = shapes.filterKeys { !PthTraits.isPitchPart(it) }
            assertEquals("$stem：无音高的再看配置里的倍数", expected.sampleRate, TemplateFit.sampleRate(version, pitchless, expected.rates))
            val twins = expected.rates.size == 5
            assertEquals("$stem：五级的两套形状一样，配置没写就不猜", if (twins) null else expected.sampleRate, TemplateFit.sampleRate(version, pitchless, emptyList()))
        }
    }

    @Test fun theStructureDecidesTheRateAndOddUpsamplingIsRefused() {
        val shapes = weightRows(template("v2_40k_L35").plan).filter { it.src.startsWith("dec.ups.") && it.algo == "wn" }
            .associate { row -> "${row.src}_v" to PthFixture.noise(*row.dims.toIntArray()) }
        fun config(rates: List<Int>, sr: Int) = List<Any?>(12) { 0 } + listOf(rates, 512, listOf(16, 16, 4, 4), 109, 256, sr)
        fun info(vararg fields: Pair<String, Any?>) = withPth(mapOf("version" to "v2", *fields)) { PthImport.info(it) }

        val mislabelled = info("weight" to shapes, "sr" to "48k", "config" to config(listOf(10, 10, 2, 2), 48_000))
        assertEquals("标着 48k，结构是 40k", 40_000, mislabelled.sr)
        assertNull(PthConvert.checkAdmissible(mislabelled))

        val kept = ArrayList<String>()
        PlainWords.keepOriginal = { kept.add(it) }
        val odd = try {
            PthConvert.checkAdmissible(info("weight" to shapes, "config" to config(listOf(8, 5, 5, 2), 40_000))).orEmpty()
        } finally {
            PlainWords.keepOriginal = {}
        }
        assertTrue("给用户的只说后果和办法：$odd", odd.contains("杂音") && PlainWords.isPlain(odd) && "×" !in odd)
        val found = kept.single()
        assertTrue("差在哪里留给诊断报告：$found", found.contains("8×5×5×2") && found.contains("10×10×2×2") && found.contains("v2 40k"))
        assertEquals("按失败提示显示", NoticeTone.ERROR, NoticePolicy.classify(odd))

        val applio24 = PthConvert.checkAdmissible(info("config" to config(listOf(10, 6, 2, 2), 24_000))).orEmpty()
        assertTrue("没有 24k 的模板：$applio24", applio24.contains("24000"))
        assertEquals("数字和文字两种写法", listOf(48_000, 48_000, 0), listOf(48_000, "48000", "未知").map(PthTraits::sampleRate))
    }
}
