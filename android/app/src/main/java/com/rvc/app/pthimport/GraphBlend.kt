/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.PlainWords
import com.rvc.app.nativeengine.OnnxPieces
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest

/**
 * T-239：几份装好的 8 位模型按份额调成一份（纯 JVM）。
 *
 * 图和算子照抄第一份，只有常数重新算，一次只有一张权重在内存里：
 * - 8 位权重先还原成浮点，按份额加起来，再按导入时的办法逐通道量化回去；
 * - 浮点权重直接加；
 * - 激活的范围取几份里最宽的，谁的动态都装得下；
 * - 偏置的缩放跟着新的激活和权重重算。
 * 几份里一模一样的常数原样抄过去，所以同一个音色自己和自己调，一个字节都不变。
 *
 * [files] 的第一份决定写出来的是哪一档（35 帧还是 55 帧）；[sameTier] 为 false 的那几份是另一档的：
 * 卷积不认长度，两档的权重是同一套，只有图不同。
 */
internal class GraphBlend(files: List<File>, private val shares: DoubleArray, private val sameTier: List<Boolean> = files.map { true }) {
    private class Weight(val scale: String, val zero: String, val axis: Int)
    private class Bias(val scale: String, val zero: String, val activation: String, val weight: String)

    private val graphs = files.map { file -> OnnxPieces(FileChannel.open(file.toPath()).use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }) }
    private val plan = graphs.first()
    private val weights = LinkedHashMap<String, Weight>()
    private val biases = LinkedHashMap<String, Bias>()
    /** 激活的缩放 → 零点。 */
    private val activations = LinkedHashMap<String, String>()

    /** 写完以后才有：调好的模型里认音色那张权重的摘要，口径同 [DecoderPack.Opened.voice]。 */
    var voice: ByteArray? = null
        private set

    init {
        require(files.size == shares.size && files.size == sameTier.size && sameTier.first())
        for (at in 1 until graphs.size) alike(graphs[at], sameTier[at])
        sort()
    }

    /** 常数的名字、形状、类型都要一样；同一档的连图也要一样。 */
    private fun alike(other: OnnxPieces, tier: Boolean) {
        val odd = (plan.constants.keys + other.constants.keys).firstOrNull { name ->
            val a = plan.constants[name]
            val b = other.constants[name]
            a == null || b == null || a.type != b.type || a.dims != b.dims
        }
        if (odd != null) refuse("权重 $odd 对不上")
        if (tier && !digest(plan).contentEquals(digest(other))) refuse("计算图不一样")
    }

    private fun digest(graph: OnnxPieces): ByteArray {
        val sum = MessageDigest.getInstance("SHA-256")
        for (node in graph.nodes) sum.update(graph.read(node.body))
        return sum.digest()
    }

    /** 照图里量化节点的接法，认出每个常数是什么。 */
    private fun sort() {
        val makers = HashMap<String, OnnxPieces.Node>()
        for (node in plan.nodes) for (name in node.outputs) makers[name] = node
        for (node in plan.nodes) {
            if (node.op != "QuantizeLinear" && node.op != "DequantizeLinear") continue
            if (node.inputs.size != 3) refuse("${node.name} 没有写零点")
            val (value, scale, zero) = node.inputs
            when (val type = plan.constants[value]?.type) {
                null -> {
                    if (plan.constants[zero]?.type != PthImport.UINT8 || plan.constants[scale]?.dims?.isEmpty() != true) refuse("${node.name} 的量化方式不认识")
                    activations[scale] = zero
                }
                PthImport.INT8 -> weights[value] = Weight(scale, zero, plan.integers(node, "axis").singleOrNull() ?: 1)
                PthImport.INT32 -> {
                    val user = plan.nodes.filter { node.outputs.single() in it.inputs }.singleOrNull()
                    val feeds = user?.inputs?.map { makers[it] }.orEmpty()
                    if (feeds.size != 3 || feeds.any { it?.op != "DequantizeLinear" } || feeds[2] !== node) refuse("偏置 $value 的接法不认识")
                    biases[value] = Bias(scale, zero, activation = checkNotNull(feeds[0]).inputs[1], weight = checkNotNull(feeds[1]).inputs[0])
                }
                else -> refuse("$value 的存法（$type）不认识")
            }
        }
        for (bias in biases.values) if (bias.activation !in activations || bias.weight !in weights) refuse("偏置 ${bias.scale} 没有配好的激活和权重")
    }

    /** 写出调好的模型。[step] 每算完一个常数叫一次，给的是做完的比例；里面抛异常就停下。 */
    fun write(out: OutputStream, step: (Float) -> Unit = {}) {
        val left = plan.constants.keys.toMutableSet()
        val total = left.size
        fun took(vararg names: String) {
            left -= names.toSet()
            step(1f - left.size.toFloat() / total)
        }
        plan.withoutConstants(out)
        val activationScale = HashMap<String, Float>()
        for ((scale, zero) in activations) {
            activationScale[scale] = activation(out, scale, zero)
            took(scale, zero)
        }
        val weightScale = HashMap<String, FloatArray>()
        for ((name, weight) in weights) {
            weightScale[name] = weight(out, name, weight)
            took(name, weight.scale, weight.zero)
        }
        for ((name, bias) in biases) {
            val values = real(name, bias.scale, bias.zero, axis = 0)
            val (scale, codes) = PthImport.quantizeBias(values, activationScale.getValue(bias.activation), wide(weightScale.getValue(bias.weight), values.size))
            val dims = plan.constants.getValue(name).dims
            out.write(PthImport.initMsg(name, PthImport.INT32, dims, PthImport.littleEndian(codes)))
            out.write(PthImport.initMsg(bias.scale, PthImport.FLOAT, dims, PthImport.littleEndian(scale)))
            out.write(PthImport.initMsg(bias.zero, PthImport.INT32, dims, ByteArray(4 * codes.size)))
            took(name, bias.scale, bias.zero)
        }
        for (name in left.sorted()) {
            plain(out, name)
            took(name)
        }
    }

    private fun activation(out: OutputStream, scale: String, zero: String): Float {
        if (same(scale) && same(zero)) {
            copy(out, scale)
            copy(out, zero)
            return plan.values(scale).float
        }
        var low = 0f
        var high = 0f
        for (graph in graphs) {
            val s = graph.values(scale).float
            val z = graph.values(zero).get().toInt() and 0xff
            if (!(s > 0f) || !s.isFinite()) refuse("$scale 不是正数")
            // 校准时从没动过的激活写的是 1 和 0，不是真有 0 到 255 那么宽。
            if (s == 1f && z == 0) continue
            low = minOf(low, -z * s)
            high = maxOf(high, (255 - z) * s)
        }
        val (s, z) = PthImport.activationScale(low, high)
        out.write(PthImport.initMsg(scale, PthImport.FLOAT, emptyList(), PthImport.littleEndian(floatArrayOf(s))))
        out.write(PthImport.initMsg(zero, PthImport.UINT8, emptyList(), byteArrayOf(z.toByte())))
        return s
    }

    private fun weight(out: OutputStream, name: String, weight: Weight): FloatArray {
        if (same(name) && same(weight.scale) && same(weight.zero)) {
            for (each in listOf(name, weight.scale, weight.zero)) copy(out, each)
            return floats(plan, weight.scale)
        }
        val dims = plan.constants.getValue(name).dims
        val values = real(name, weight.scale, weight.zero, weight.axis)
        // 整张共用一个缩放的，当成只有一个通道。
        val single = plan.constants.getValue(weight.scale).dims.fold(1, Int::times) == 1
        val made = if (single) PthImport.quantizeWeight(values, listOf(1, values.size), 0) else PthImport.quantizeWeight(values, dims, weight.axis)
        val grain = plan.constants.getValue(weight.scale).dims
        out.write(PthImport.initMsg(name, PthImport.INT8, dims, made.data))
        out.write(PthImport.initMsg(weight.scale, PthImport.FLOAT, grain, PthImport.littleEndian(made.scale)))
        out.write(PthImport.initMsg(weight.zero, PthImport.INT8, grain, ByteArray(made.scale.size)))
        return made.scale
    }

    /** 没有量化的。浮点的按份额加；形状参数这些整数必须几份都一样。 */
    private fun plain(out: OutputStream, name: String) {
        val constant = plan.constants.getValue(name)
        if (same(name)) {
            copy(out, name)
            if (name == VOICE && constant.type == PthImport.FLOAT) constant.raw?.let { voice = MessageDigest.getInstance("SHA-256").digest(plan.read(it)) }
            return
        }
        if (constant.type != PthImport.FLOAT && constant.type != InitializerWriter.FLOAT16) refuse("$name 不一样")
        val values = mixed(constant.dims.fold(1, Int::times)) { graph -> floats(graph, name) }
        if (constant.type == PthImport.FLOAT) InitializerWriter.writeFloat(out, name, constant.dims, values) else InitializerWriter.writeHalf(out, name, constant.dims, values)
        if (name == VOICE && constant.type == PthImport.FLOAT) voice = MessageDigest.getInstance("SHA-256").digest(PthImport.littleEndian(values))
    }

    /** 量化的那张，还原成浮点再按份额加起来。[axis] 是每个通道各有一个缩放的那一维。 */
    private fun real(name: String, scale: String, zero: String, axis: Int): FloatArray {
        val dims = plan.constants.getValue(name).dims
        return mixed(dims.fold(1, Int::times)) { graph -> restored(graph, name, scale, zero, axis, dims) }
    }

    private fun restored(graph: OnnxPieces, name: String, scale: String, zero: String, axis: Int, dims: List<Int>): FloatArray {
        val size = dims.fold(1, Int::times)
        val wide = graph.constants.getValue(name).type == PthImport.INT32
        val codes = graph.values(name)
        if (codes.remaining() != if (wide) 4 * size else size) refuse("$name 的长度不对")
        val scales = floats(graph, scale)
        val zeros = graph.values(zero)
        if (zeros.remaining() != if (wide) 4 * scales.size else scales.size) refuse("$zero 的长度不对")
        val single = scales.size == 1
        if (!single && (axis !in dims.indices || dims[axis] != scales.size)) refuse("$scale 的长度不对")
        val inner = if (single) size else dims.drop(axis + 1).fold(1, Int::times)
        return FloatArray(size) { k ->
            val channel = if (single) 0 else k / inner % scales.size
            val code = if (wide) codes.getInt(4 * k) - zeros.getInt(4 * channel) else codes.get(k) - zeros.get(channel)
            code * scales[channel]
        }
    }

    private inline fun mixed(size: Int, read: (OnnxPieces) -> FloatArray): FloatArray {
        val sum = DoubleArray(size)
        graphs.forEachIndexed { i, graph ->
            val values = read(graph)
            if (values.size != size) refuse("权重的长度不对")
            for (k in 0 until size) sum[k] += shares[i] * values[k]
        }
        return FloatArray(size) { sum[it].toFloat().also { v -> if (!v.isFinite()) refuse("权重里有无效的数") } }
    }

    private fun floats(graph: OnnxPieces, name: String): FloatArray {
        val values = graph.values(name)
        return if (graph.constants.getValue(name).type == InitializerWriter.FLOAT16) FloatArray(values.remaining() / 2) { Half.toFloat(values.short) }
        else values.asFloatBuffer().let { from -> FloatArray(from.remaining()).also(from::get) }
    }

    private fun wide(scale: FloatArray, size: Int) = if (scale.size == size) scale else if (scale.size == 1) FloatArray(size) { scale[0] } else refuse("偏置和权重的通道数对不上")

    private fun same(name: String): Boolean {
        val first = plan.constants.getValue(name)
        return graphs.drop(1).all { graph ->
            val other = graph.constants.getValue(name)
            val raw = first.raw != null && other.raw != null
            ByteBuffer.wrap(graph.read(if (raw) checkNotNull(other.raw) else other.body)) == ByteBuffer.wrap(plan.read(if (raw) checkNotNull(first.raw) else first.body))
        }
    }

    private fun copy(out: OutputStream, name: String) {
        val part = PthImport.Pb().apply { bytes(5, plan.read(plan.constants.getValue(name).body)) }
        out.write(PthImport.Pb().apply { bytes(7, part.out()) }.out())
    }

    /**
     * 说话人那一项在声码器里是「投影 × 说话人」：权重各自调好再相乘，和乘好再调，差这么多。见 [DecoderPack.blend]。
     * 图里没有这两张权重的返回 null。
     */
    fun speakerShift(): FloatArray? {
        val name = "${COND}_quantized"
        val weight = weights[name]
        val table = plan.constants[SPEAKERS]
        if (table == null || table.dims.size != 2 || weight == null && COND !in plan.constants) return null
        val dims = plan.constants.getValue(if (weight == null) COND else name).dims
        val width = table.dims[1]
        if (dims.size < 2 || dims[1] != width || dims.drop(2).any { it != 1 }) return null
        val all = graphs.map { graph ->
            (if (weight == null) floats(graph, COND) else restored(graph, name, weight.scale, weight.zero, weight.axis, dims)) to floats(graph, SPEAKERS).copyOf(width)
        }
        fun mean(pick: (Pair<FloatArray, FloatArray>) -> FloatArray) = DoubleArray(pick(all.first()).size) { k -> all.indices.sumOf { shares[it] * pick(all[it])[k] } }
        val cond = mean { it.first }
        val speaker = mean { it.second }
        return FloatArray(dims[0]) { c ->
            (0 until width).sumOf { j -> cond[c * width + j] * speaker[j] - all.indices.sumOf { shares[it] * all[it].first[c * width + j] * all[it].second[j] } }.toFloat()
        }
    }

    /** 哪张权重对不上只写进诊断报告，用户要知道的是这几个调不了。 */
    private fun refuse(found: String): Nothing {
        PlainWords.keepOriginal("调色时对不上：$found")
        throw BlendRefused("这几个音色的内部结构不一样，调不到一起")
    }

    private companion object {
        const val VOICE = "n.${DecoderPack.VOICE_WEIGHT}"
        const val SPEAKERS = "n.${PthTraits.SPEAKER_TABLE}"
        const val COND = "n.dec.cond.weight"
    }
}
