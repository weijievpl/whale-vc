/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.pthimport.PthImport
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * .onnx 里的节点和常数，只记位置，不把权重搬进内存。
 * 装好的音色 = 模板，后面接着一段段权重，每段都是一个 graph 字段，要合在一起看。
 */
internal class OnnxPieces(file: ByteBuffer) {
    class Unfit(message: String) : IllegalArgumentException(message)

    class Piece(val from: Int, val to: Int)
    private class Field(val number: Int, val wire: Int, val value: Long, val start: Int, val from: Int, val to: Int)

    class Node(val op: String, val name: String, val inputs: List<String>, val outputs: List<String>, val body: Piece)
    class Constant(val type: Int, val dims: List<Int>, val body: Piece, val raw: Piece?)

    private val bytes: ByteBuffer = file.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    val nodes = ArrayList<Node>()
    val constants = HashMap<String, Constant>()
    /** 图的输入，名字 → 类型和形状那一段。 */
    val inputs = LinkedHashMap<String, Piece>()
    /** 格式版本和算子版本，切出来的小图照抄。 */
    val header = java.io.ByteArrayOutputStream()

    init {
        for (top in fields(Piece(0, bytes.limit()))) {
            if (top.number == 1 || top.number == 8) header.write(read(Piece(top.start, top.to)))
            if (top.number != 7 || top.wire != 2) continue
            for (part in fields(Piece(top.from, top.to))) {
                if (part.wire != 2) continue
                val body = Piece(part.from, part.to)
                if (part.number == 1) nodes += node(body)
                if (part.number == 5) constant(body)
                if (part.number == 11) fields(body).firstOrNull { it.number == 1 }?.let { inputs[text(it)] = body }
            }
        }
    }

    private fun node(body: Piece): Node {
        val fields = fields(body)
        fun all(number: Int) = fields.filter { it.number == number }.map(::text)
        return Node(all(4).firstOrNull().orEmpty(), all(3).firstOrNull().orEmpty(), all(1), all(2), body)
    }

    private fun constant(body: Piece) {
        val fields = fields(body)
        val name = fields.firstOrNull { it.number == 8 }?.let(::text) ?: return
        constants[name] = Constant(
            type = fields.firstOrNull { it.number == 2 }?.value?.toInt() ?: 0,
            dims = fields.filter { it.number == 1 }.flatMap(::numbers).map(Long::toInt),
            body = body,
            raw = fields.firstOrNull { it.number == 9 }?.let { Piece(it.from, it.to) },
        )
    }

    /** 从 [output] 往前追，到 [stops] 为止，按原来的顺序返回要用到的节点。 */
    fun behind(output: String, stops: Set<String>): List<Node> {
        val makers = HashMap<String, Node>()
        for (node in nodes) for (name in node.outputs) makers[name] = node
        val wanted = HashSet<Node>()
        val left = ArrayDeque(listOf(output))
        while (left.isNotEmpty()) {
            val name = left.removeLast()
            if (name in stops || name.isEmpty() || name in constants) continue
            val node = makers[name] ?: throw Unfit("找不到 $name 是谁算出来的")
            if (wanted.add(node)) left += node.inputs
        }
        return nodes.filter { it in wanted }
    }

    fun read(piece: Piece): ByteArray = ByteArray(piece.to - piece.from).also {
        val at = bytes.duplicate()
        at.position(piece.from)
        at.get(it)
    }

    /** 整数属性，比如卷积的扩张；没写返回空。 */
    fun integers(node: Node, attribute: String): List<Int> =
        fields(node.body).filter { it.number == 5 }.map { fields(Piece(it.from, it.to)) }
            .firstOrNull { parts -> parts.any { it.number == 1 && text(it) == attribute } }
            ?.filter { it.number == 8 || it.number == 3 }?.flatMap(::numbers)?.map(Long::toInt).orEmpty()

    /** 同一个节点，输入换个名字。 */
    fun withInputs(node: Node, rename: (String) -> String): ByteArray {
        val out = PthImport.Pb()
        for (field in fields(node.body)) {
            if (field.number == 1) out.bytes(1, rename(text(field)).toByteArray()) else out.b.write(read(Piece(field.start, field.to)))
        }
        return out.out()
    }

    /** 整个文件去掉常数，别的一个字节不改。常数另外一段一段接在后面，就又是一份完整的模型。 */
    fun withoutConstants(out: java.io.OutputStream) {
        for (top in fields(Piece(0, bytes.limit()))) {
            if (top.number != 7 || top.wire != 2) {
                out.write(read(Piece(top.start, top.to)))
                continue
            }
            val kept = PthImport.Pb()
            for (part in fields(Piece(top.from, top.to))) if (part.number != 5) kept.b.write(read(Piece(part.start, part.to)))
            if (kept.b.size() > 0) out.write(PthImport.Pb().apply { bytes(7, kept.out()) }.out())
        }
    }

    /** 常数里的数，按小端原样存放的才认。 */
    fun values(name: String): ByteBuffer {
        val raw = constants[name]?.raw ?: throw Unfit("读不出 $name")
        return ByteBuffer.wrap(read(raw)).order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun text(field: Field) = String(read(Piece(field.from, field.to)), Charsets.UTF_8)

    /** 重复的整数有两种存法：一个一个，或者打成一包。 */
    private fun numbers(field: Field): List<Long> {
        if (field.wire == 0) return listOf(field.value)
        val out = ArrayList<Long>()
        var at = field.from
        while (at < field.to) { val (value, next) = varint(at, field.to); out += value; at = next }
        return out
    }

    private fun varint(from: Int, end: Int): Pair<Long, Int> {
        var value = 0L
        var at = from
        var shift = 0
        while (true) {
            if (at >= end || shift > 63) throw Unfit("文件不完整")
            val b = bytes.get(at++).toInt()
            value = value or ((b and 0x7F).toLong() shl shift)
            if (b >= 0) return value to at
            shift += 7
        }
    }

    private fun fields(piece: Piece): List<Field> {
        val out = ArrayList<Field>()
        var at = piece.from
        while (at < piece.to) {
            val start = at
            val (key, from) = varint(at, piece.to)
            val number = (key ushr 3).toInt()
            var value = 0L
            var body = from
            val end: Long = when ((key and 7).toInt()) {
                0 -> varint(from, piece.to).let { value = it.first; it.second.toLong() }
                1 -> from + 8L
                2 -> varint(from, piece.to).let { body = it.second; it.second + it.first }
                5 -> from + 4L
                else -> throw Unfit("不是认识的模型格式")
            }
            if (end > piece.to || end < body) throw Unfit("文件不完整")
            at = end.toInt()
            out += Field(number, (key and 7).toInt(), value, start, body, at)
        }
        return out
    }
}

/**
 * 从装好的音色里切出声码器第二级残差（三个残差块、18 层卷积，一直到三块取平均），权重就是实时变声正在用的那一份。
 *
 * - [quantizedModel]：原样的节点和 8 位权重，交给 ORT 跑出来的就是现在线上的算法和速度；
 * - [floatModel]：拿掉量化、权重还原成浮点的同一张图，给 C++ 的全精度结果当裁判；
 * - [weight]、[bias]：同一份还原后的浮点权重，交给 C++ 内核。
 */
internal class G0Stage private constructor(
    private val pieces: OnnxPieces,
    private val nodes: List<OnnxPieces.Node>,
    private val makers: Map<String, OnnxPieces.Node>,
    val channels: Int,
    val taps: IntArray,
    val dilations: IntArray,
    val weight: FloatArray,
    val bias: FloatArray,
) {
    fun quantizedModel(positions: Int): ByteArray = model(positions, nodes.map { pieces.read(it.body) }) { graph ->
        for (name in nodes.flatMap { it.inputs }.distinct()) pieces.constants[name]?.let { graph.bytes(5, pieces.read(it.body)) }
    }

    fun floatModel(positions: Int): ByteArray {
        val real = nodes.filterNot { it.op == QUANTIZE || it.op == DEQUANTIZE }
        val names = LinkedHashSet<String>()
        val bodies = real.map { node -> pieces.withInputs(node) { plain(it).also(names::add) } }
        return model(positions, bodies) { graph ->
            for (name in names) {
                pieces.constants[name]?.let { graph.bytes(5, pieces.read(it.body)) }
                val source = makers[name]?.takeIf { it.op == DEQUANTIZE } ?: continue
                val dims = pieces.constants.getValue(source.inputs[0]).dims
                val tensor = PthImport.Pb()
                dims.forEach { tensor.int(1, it.toLong()) }
                tensor.int(2, PthImport.FLOAT.toLong())
                tensor.bytes(8, name.toByteArray())
                tensor.bytes(9, PthImport.littleEndian(restored(pieces, source)))
                graph.bytes(5, tensor.out())
            }
        }
    }

    /** 量化再还原的那一对跳过去，直接接到量化之前的浮点张量。 */
    private fun plain(name: String): String {
        val maker = makers[name]?.takeIf { it.op == DEQUANTIZE } ?: return name
        val quantized = makers[maker.inputs[0]] ?: return name
        return plain(quantized.inputs[0])
    }

    private fun model(positions: Int, bodies: List<ByteArray>, constants: (PthImport.Pb) -> Unit): ByteArray {
        val graph = PthImport.Pb()
        for (body in bodies) graph.bytes(1, body)
        graph.bytes(2, "g0".toByteArray())
        constants(graph)
        graph.bytes(11, tensorInfo(INPUT, listOf(1, channels, positions)))
        graph.bytes(12, tensorInfo(OUTPUT, listOf(1, channels, positions)))
        val model = PthImport.Pb()
        model.b.write(pieces.header.toByteArray())
        model.bytes(7, graph.out())
        return model.out()
    }

    companion object {
        const val INPUT = "/dec/Add_4_output_0"
        const val OUTPUT = "/dec/Div_1_output_0"
        private const val QUANTIZE = "QuantizeLinear"
        private const val DEQUANTIZE = "DequantizeLinear"
        private const val LAYERS = 18
        private val LAYER = Regex("""^/dec/resblocks\.([345])/convs([12])\.([012])/Conv$""")

        /** 结构和认识的不一样就抛 [OnnxPieces.Unfit]，不拿猜的结构去测。 */
        fun cut(pieces: OnnxPieces): G0Stage {
            val makers = HashMap<String, OnnxPieces.Node>()
            for (node in pieces.nodes) for (name in node.outputs) makers[name] = node
            val nodes = pieces.behind(OUTPUT, setOf(INPUT))
            val layers = arrayOfNulls<OnnxPieces.Node>(LAYERS)
            for (node in nodes.filter { it.op == "Conv" }) {
                val (block, half, unit) = LAYER.matchEntire(node.name)?.destructured ?: throw OnnxPieces.Unfit("多出一层卷积 ${node.name}")
                layers[((block.toInt() - 3) * 3 + unit.toInt()) * 2 + half.toInt() - 1] = node
            }
            val taps = IntArray(LAYERS)
            val dilations = IntArray(LAYERS)
            val weights = ArrayList<FloatArray>()
            val biases = ArrayList<FloatArray>()
            var channels = 0
            for (i in 0 until LAYERS) {
                val node = layers[i] ?: throw OnnxPieces.Unfit("第 ${i + 1} 层卷积不见了")
                val sources = node.inputs.mapNotNull { name -> makers[name]?.takeIf { it.op == DEQUANTIZE } }
                if (node.inputs.size != 3 || sources.size != 3) throw OnnxPieces.Unfit("${node.name} 不是 8 位卷积")
                val (_, kernel, offset) = sources
                val dims = pieces.constants[kernel.inputs[0]]?.dims.orEmpty()
                if (i == 0) channels = dims.firstOrNull() ?: 0
                val dilation = pieces.integers(node, "dilations").firstOrNull() ?: 1
                val pad = (dims.lastOrNull() ?: 0) / 2 * dilation
                if (dims.size != 3 || dims[0] != channels || dims[1] != channels || pieces.integers(node, "pads") != listOf(pad, pad) ||
                    (pieces.integers(node, "strides").firstOrNull() ?: 1) != 1 || (pieces.integers(node, "group").firstOrNull() ?: 1) != 1
                ) throw OnnxPieces.Unfit("${node.name} 的形状和预期不同")
                taps[i] = dims[2]
                dilations[i] = dilation
                weights += restored(pieces, kernel)
                biases += restored(pieces, offset)
            }
            return G0Stage(pieces, nodes, makers, channels, taps, dilations, joined(weights), joined(biases))
        }

        private fun joined(parts: List<FloatArray>): FloatArray {
            val out = FloatArray(parts.sumOf { it.size })
            var at = 0
            for (part in parts) { part.copyInto(out, at); at += part.size }
            return out
        }

        /** 把量化过的权重或偏置还原成浮点，和 ORT 的 DequantizeLinear 一样：（整数 − 零点）× 缩放，按第一维分通道。 */
        private fun restored(pieces: OnnxPieces, node: OnnxPieces.Node): FloatArray {
            val constant = pieces.constants[node.inputs[0]] ?: throw OnnxPieces.Unfit("缺少 ${node.inputs[0]}")
            val raw = pieces.values(node.inputs[0])
            val numbers: IntArray = when (constant.type) {
                PthImport.INT8 -> IntArray(raw.remaining()) { raw.get().toInt() }
                PthImport.INT32 -> IntArray(raw.remaining() / 4) { raw.getInt() }
                else -> throw OnnxPieces.Unfit("${node.inputs[0]} 不是整数权重")
            }
            val scale = pieces.values(node.inputs[1]).asFloatBuffer().let { b -> FloatArray(b.remaining()) { b.get() } }
            val zero = node.inputs.getOrNull(2)?.let { pieces.values(it) }
            if (zero != null) while (zero.hasRemaining()) if (zero.get() != 0.toByte()) throw OnnxPieces.Unfit("${node.inputs[0]} 的零点不是 0")
            if (scale.isEmpty() || numbers.size % scale.size != 0 || scale.size > 1 && scale.size != constant.dims.firstOrNull()) {
                throw OnnxPieces.Unfit("${node.inputs[0]} 的缩放对不上")
            }
            val each = numbers.size / scale.size
            return FloatArray(numbers.size) { numbers[it].toFloat() * scale[it / each] }
        }

        internal fun tensorInfo(name: String, dims: List<Int>): ByteArray {
            val shape = PthImport.Pb()
            for (size in dims) shape.bytes(1, PthImport.Pb().apply { int(1, size.toLong()) }.out())
            val tensor = PthImport.Pb().apply { int(1, PthImport.FLOAT.toLong()); bytes(2, shape.out()) }
            val type = PthImport.Pb().apply { bytes(1, tensor.out()) }
            return PthImport.Pb().apply { bytes(1, name.toByteArray()); bytes(2, type.out()) }.out()
        }
    }
}
