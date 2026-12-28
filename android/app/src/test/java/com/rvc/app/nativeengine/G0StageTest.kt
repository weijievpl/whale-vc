/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.pthimport.OnnxGraph
import com.rvc.app.pthimport.PthImport
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import kotlin.math.roundToInt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * T-187 G0：拿安装包里真实的模板配上小号的权重（16 个通道），切出那一级来，
 * 用这里照 ONNX 定义写的一个小解释器跑切出来的图，再和出货的 C++ 内核对答案。
 */
class G0StageTest {
    private val kit = listOf(File("src/main/assets/pthkit.zip"), File("android/app/src/main/assets/pthkit.zip")).first { it.isFile }
    private val channels = 16
    private val positions = 210

    @Before fun attachNative() = HostNativeBuild.loadG0()

    private fun kitBytes(leaf: String) = ZipFile(kit).use { z -> z.getInputStream(z.getEntry(leaf)).use { it.readBytes() } }
    private fun ints(values: IntArray) = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { it.asIntBuffer().put(values) }.array()

    /** 模板后面接上权重和每个激活的缩放，和导入写出来的音色文件是同一种拼法。 */
    private fun voice(ranges: Map<String, ClosedFloatingPointRange<Float>> = emptyMap(), leaveOut: String? = null, base: String = "v2_40k_L55"): ByteArray {
        val random = java.util.Random(187)
        val file = java.io.ByteArrayOutputStream()
        file.write(kitBytes("${base}_qdq.onnx"))
        fun add(name: String, type: Int, dims: List<Int>, raw: ByteArray) { if (name != leaveOut) file.write(PthImport.initMsg(name, type, dims, raw)) }
        for (activation in PthImport.parsePlan(kitBytes("$base.plan").toString(Charsets.UTF_8)).rows.filter { it.kind == 'A' }.map { it.name }) {
            val range = ranges[activation] ?: -1f..1f
            val low = minOf(range.start, 0f)
            val scale = (maxOf(range.endInclusive, 0f) - low) / 255f
            add(activation + "_scale", PthImport.FLOAT, emptyList(), PthImport.littleEndian(floatArrayOf(scale)))
            add(activation + "_zero_point", PthImport.UINT8, emptyList(), byteArrayOf((-low / scale).roundToInt().toByte()))
        }
        for (block in 3..5) for (half in 1..2) for (unit in 0..2) {
            val name = "n.dec.resblocks.$block.convs$half.$unit"
            val taps = listOf(3, 7, 11)[block - 3]
            val spread = 0.45 / Math.sqrt(channels * taps.toDouble())
            add("$name.weight_quantized", PthImport.INT8, listOf(channels, channels, taps), ByteArray(channels * channels * taps) { (random.nextGaussian() * 40).coerceIn(-127.0, 127.0).toInt().toByte() })
            add("$name.weight_scale", PthImport.FLOAT, listOf(channels), PthImport.littleEndian(FloatArray(channels) { (spread / 40 * (1 + it / 16.0)).toFloat() }))
            add("$name.weight_zero_point", PthImport.INT8, listOf(channels), ByteArray(channels))
            add("$name.bias_quantized", PthImport.INT32, listOf(channels), ints(IntArray(channels) { random.nextInt(2000) - 1000 }))
            add("$name.bias_quantized_scale", PthImport.FLOAT, listOf(channels), PthImport.littleEndian(FloatArray(channels) { 5e-5f }))
            add("$name.bias_quantized_zero_point", PthImport.INT32, listOf(channels), ints(IntArray(channels)))
        }
        return file.toByteArray()
    }

    private fun cut(file: ByteArray) = G0Stage.cut(OnnxPieces(ByteBuffer.wrap(file)))

    private val input = java.util.Random(40).let { random -> FloatArray(channels * positions) { (random.nextGaussian() * (0.4 + it / positions * 0.1)).toFloat() } }

    /** 按 ONNX 的定义逐个节点算，返回每个张量。节点用到的东西必须先有，顺序错了或缺常数当场就报。 */
    private fun interpret(model: ByteArray): Map<String, FloatArray> {
        val graph = OnnxGraph.read(model)
        val pieces = OnnxPieces(ByteBuffer.wrap(model))
        val known = HashMap<String, FloatArray>()
        known[G0Stage.INPUT] = input
        for ((name, constant) in pieces.constants) {
            val raw = pieces.values(name)
            known[name] = when (constant.type) {
                PthImport.FLOAT -> raw.asFloatBuffer().let { b -> FloatArray(b.remaining()) { b.get() } }
                PthImport.INT32 -> raw.asIntBuffer().let { b -> FloatArray(b.remaining()) { b.get().toFloat() } }
                PthImport.INT8 -> FloatArray(raw.remaining()) { raw.get().toFloat() }
                else -> FloatArray(raw.remaining()) { (raw.get().toInt() and 0xFF).toFloat() }
            }
        }
        for ((node, piece) in graph.nodes.zip(pieces.nodes)) {
            fun operand(i: Int) = known[node.inputs[i]] ?: throw AssertionError("${node.name} 要的 ${node.inputs[i]} 还没有")
            known[node.outputs.single()] = when (node.op) {
                "Constant" -> OnnxGraph.floatConstant(node)!!.second
                "LeakyRelu" -> { val slope = slopeOf(node); operand(0).let { x -> FloatArray(x.size) { if (x[it] < 0) x[it] * slope else x[it] } } }
                "Add" -> { val a = operand(0); val b = operand(1); assertEquals(a.size, b.size); FloatArray(a.size) { a[it] + b[it] } }
                "Div" -> { val a = operand(0); val by = operand(1).single(); FloatArray(a.size) { a[it] / by } }
                "QuantizeLinear" -> { val scale = operand(1).single(); val zero = operand(2).single(); operand(0).let { x -> FloatArray(x.size) { Math.rint((x[it] / scale).toDouble()).toFloat().plus(zero).coerceIn(0f, 255f) } } }
                "DequantizeLinear" -> { val q = operand(0); val scale = operand(1); val zero = operand(2); val each = q.size / scale.size; FloatArray(q.size) { (q[it] - zero[it / each]) * scale[it / each] } }
                "Conv" -> convolve(operand(0), operand(1), operand(2), pieces.integers(piece, "dilations").single(), pieces.integers(piece, "pads"))
                else -> throw AssertionError("没见过的算子 ${node.op}")
            }
        }
        return known
    }

    private fun slopeOf(node: OnnxGraph.Node): Float {
        val raw = node.raw
        val attribute = OnnxGraph.scan(raw).single { it.field == 5 }
        val value = OnnxGraph.scan(raw, attribute.payloadStart, attribute.end).single { it.field == 2 && it.wire == 5 }
        return ByteBuffer.wrap(raw, value.payloadStart, 4).order(ByteOrder.LITTLE_ENDIAN).float
    }

    private fun convolve(x: FloatArray, w: FloatArray, b: FloatArray, dilation: Int, pads: List<Int>): FloatArray {
        val taps = w.size / (channels * channels)
        val length = positions + pads.sum() - (taps - 1) * dilation
        assertEquals("进出一样长", positions, length)
        val y = FloatArray(channels * length)
        for (out in 0 until channels) for (t in 0 until length) {
            var sum = b[out].toDouble()
            for (from in 0 until channels) for (tap in 0 until taps) {
                val at = t - pads[0] + tap * dilation
                if (at in 0 until positions) sum += w[(out * channels + from) * taps + tap].toDouble() * x[from * positions + at]
            }
            y[out * length + t] = sum.toFloat()
        }
        return y
    }

    @Test fun theKernelsComputeWhatTheRealTemplateSays() {
        val stage = cut(voice())
        assertEquals(channels, stage.channels)
        assertArrayEquals(intArrayOf(3, 3, 3, 3, 3, 3, 7, 7, 7, 7, 7, 7, 11, 11, 11, 11, 11, 11), stage.taps)
        assertArrayEquals(IntArray(18) { if (it % 2 == 1) 1 else listOf(1, 3, 5)[it / 2 % 3] }, stage.dilations)

        val model = stage.floatModel(positions)
        val ops = OnnxGraph.read(model).nodes.groupingBy { it.op }.eachCount()
        assertEquals("量化全拿掉了，别的一个不少", mapOf("Conv" to 18, "LeakyRelu" to 16, "Add" to 11, "Div" to 1, "Constant" to 1), ops)
        val truth = interpret(model).getValue(G0Stage.OUTPUT)

        G0Kernels(stage.channels, stage.taps, stage.dilations, stage.weight, stage.bias).use { kernels ->
            for (method in listOf(G0Native.DIRECT, G0Native.FAST)) {
                assertTrue(kernels.compile(G0Native.FLOAT, method)!! >= 0)
                assertEquals("编过一次就不再编", 0L, kernels.compile(G0Native.FLOAT, method))
                val run = kernels.run(G0Native.FLOAT, method, input, positions, listOf(-1, -1), 0, 256 * 1024, 2)
                val snr = snrDb(truth, run.output)
                assertTrue("算法 $method 与模板相差 $snr dB", snr > 110)
                assertTrue(run.timesNs.all { it > 0 })
            }
            assertTrue("快速卷积要多存权重", kernels.weightBytes(G0Native.FLOAT, G0Native.FAST) > kernels.weightBytes(G0Native.FLOAT, G0Native.DIRECT))
            assertEquals("没有半精度的芯片上安全跳过", null, kernels.compile(G0Native.HALF, G0Native.FAST))
            assertEquals(G0Native.UNSUPPORTED, assertThrows(G0Kernels.Failed::class.java) {
                kernels.run(G0Native.HALF, G0Native.FAST, input, positions, listOf(-1), 0, 256 * 1024, 1)
            }.code)
        }
    }

    /** 交给 ORT 的 8 位小图：节点和权重原样搬过来，算出来是同一个声音加上量化的那点误差。 */
    @Test fun theQuantizedModelIsTheOneThatRunsLive() {
        val plain = interpret(cut(voice()).floatModel(positions))
        val ranges = plain.mapValues { (_, values) -> values.min()..values.max() }
        val file = voice(ranges)
        val stage = cut(file)
        val model = stage.quantizedModel(positions)
        val whole = OnnxPieces(ByteBuffer.wrap(file))
        val part = OnnxPieces(ByteBuffer.wrap(model))
        val before = whole.nodes.associateBy { it.outputs.first() }
        assertEquals(151, part.nodes.size)
        for (node in part.nodes) assertArrayEquals(node.name, whole.read(before.getValue(node.outputs.first()).body), part.read(node.body))
        for ((name, constant) in part.constants) assertArrayEquals(name, whole.read(whole.constants.getValue(name).body), part.read(constant.body))
        assertArrayEquals("算子版本照抄", whole.header.toByteArray(), part.header.toByteArray())

        val snr = snrDb(plain.getValue(G0Stage.OUTPUT), interpret(model).getValue(G0Stage.OUTPUT))
        assertTrue("8 位的误差应该看得见，但不离谱：$snr dB", snr in 20.0..60.0)
    }

    /** 输入、输出写明了类型和形状，ORT 才肯收。 */
    @Test fun theCutModelDeclaresWhatGoesInAndOut() {
        val graph = OnnxGraph.read(cut(voice()).floatModel(positions)).graphBytes
        fun inside(b: ByteArray, field: Int) = OnnxGraph.scan(b).filter { it.field == field }.map { b.copyOfRange(it.payloadStart, it.end) }
        for ((field, name) in listOf(11 to G0Stage.INPUT, 12 to G0Stage.OUTPUT)) {
            val value = inside(graph, field).single()
            assertEquals(name, inside(value, 1).single().toString(Charsets.UTF_8))
            val tensor = inside(inside(value, 2).single(), 1).single()
            assertEquals("单精度浮点", PthImport.FLOAT, inside(tensor, 1).single().single().toInt())
            val dims = inside(inside(tensor, 2).single(), 1).map { dim -> inside(dim, 1).single().foldIndexed(0) { i, sum, b -> sum or ((b.toInt() and 0x7F) shl (7 * i)) } }
            assertEquals(listOf(1, channels, positions), dims)
        }
    }

    /** 每一种模板都切得出同一级：v1 / v2、三种采样率、两种长度。 */
    @Test fun everyTemplateHasTheSameStage() {
        for (version in listOf("v1", "v2")) for (rate in listOf("32k", "40k", "48k")) for (length in listOf("L35", "L55")) {
            val stage = cut(voice(base = "${version}_${rate}_$length"))
            assertEquals("${version}_${rate}_$length", listOf(channels, 18 * channels), listOf(stage.channels, stage.bias.size))
            assertEquals(channels * channels * 126, stage.weight.size)
        }
    }

    @Test fun anUnfamiliarFileIsRefusedInsteadOfGuessed() {
        val file = voice()
        assertThrows("没有权重的模板", OnnxPieces.Unfit::class.java) { cut(kitBytes("v2_40k_L55_qdq.onnx")) }
        assertThrows("少一份权重", OnnxPieces.Unfit::class.java) { cut(voice(leaveOut = "n.dec.resblocks.4.convs2.1.weight_quantized")) }
        assertThrows("少一份缩放", OnnxPieces.Unfit::class.java) { cut(voice(leaveOut = "n.dec.resblocks.5.convs1.0.weight_scale")) }
        assertThrows("文件只下了一半", OnnxPieces.Unfit::class.java) { cut(file.copyOf(file.size - 7)) }
        assertThrows("不是模型", OnnxPieces.Unfit::class.java) { cut(ByteArray(64) { 0x7F }) }
    }

    @Test fun badRequestsComeBackAsCodesNotCrashes() {
        val stage = cut(voice())
        assertThrows(G0Kernels.Failed::class.java) { G0Kernels(24, stage.taps, stage.dilations, stage.weight, stage.bias) }
        assertThrows(G0Kernels.Failed::class.java) { G0Kernels(channels, IntArray(18) { 5 }, stage.dilations, stage.weight, stage.bias) }
        assertThrows(G0Kernels.Failed::class.java) { G0Kernels(channels, stage.taps, stage.dilations, stage.weight.copyOf(100), stage.bias) }
        G0Kernels(stage.channels, stage.taps, stage.dilations, stage.weight, stage.bias).use { kernels ->
            fun run(cores: List<Int> = listOf(-1), smalls: Int = 0, positions: Int = this.positions, budget: Int = 1024) =
                kernels.run(G0Native.FLOAT, G0Native.DIRECT, input, positions, cores, smalls, budget, 1)
            assertThrows("还没换过权重摆法", G0Kernels.Failed::class.java) { run() }
            kernels.compile(G0Native.FLOAT, G0Native.DIRECT)
            run()
            assertThrows("没有线程", G0Kernels.Failed::class.java) { run(cores = emptyList()) }
            assertThrows("线程太多", G0Kernels.Failed::class.java) { run(cores = List(9) { -1 }) }
            assertThrows("小核比人还多", G0Kernels.Failed::class.java) { run(smalls = 2) }
            assertThrows("长度对不上", G0Kernels.Failed::class.java) { run(positions = positions + 1) }
            assertThrows("一次什么都不处理", G0Kernels.Failed::class.java) { run(budget = 0) }
        }
    }

    @Test fun bothAlgorithmsHoldUnderSanitizersAndSimulatedHalfPrecision() {
        val (exit, log) = HostNativeBuild.runSanitizedG0SelfTest()
        assertEquals("ASan / UBSan / LSan 自测：\n$log", 0, exit)
        assertTrue(log, log.contains("g0 selftest ok"))
        HostNativeBuild.note("[T-187] ${log.trim()}（AddressSanitizer + UBSan + LeakSanitizer）")
    }
}
