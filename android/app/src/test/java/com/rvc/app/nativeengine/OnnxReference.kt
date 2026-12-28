/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.pthimport.OnnxGraph
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.tanh

/**
 * 照 ONNX 的定义用双精度逐个节点算，单测里给出货的内核当裁判。只认声码器用得到的算子，别的当场报错。
 * 电脑上没有 ORT，真实模板对不对得上只能靠它。
 */
internal class OnnxReference(model: ByteArray, private val weights: Map<String, Tensor>) {
    class Tensor(val dims: IntArray, val v: DoubleArray) {
        constructor(dims: List<Int>, v: FloatArray) : this(dims.toIntArray(), DoubleArray(v.size) { v[it].toDouble() })
        init { require(v.size == dims.fold(1, Int::times)) { "形状 ${dims.toList()} 和 ${v.size} 个数对不上" } }
        fun integers() = IntArray(v.size) { v[it].coerceIn(-2e9, 2e9).toInt() }
    }

    private val graph = OnnxGraph.read(model)
    val nodes: List<OnnxGraph.Node> get() = graph.nodes
    private val declared: Map<String, Tensor> = buildMap {
        val b = graph.graphBytes
        for (s in OnnxGraph.scan(b)) if (s.field == 5 && s.wire == 2) tensor(b, s.payloadStart, s.end).let { (name, t) -> put(name, t) }
    }

    /** 算出 [output]，[given] 里的张量直接用，不往它们前面追。 */
    fun run(given: Map<String, Tensor>, output: String): Tensor {
        val wanted = hashSetOf(output)
        val needed = ArrayList<OnnxGraph.Node>()
        for (node in graph.nodes.asReversed()) {
            if (node.outputs.none { it in wanted && it !in given }) continue
            needed += node
            wanted += node.inputs
        }
        val uses = HashMap<String, Int>()
        for (node in needed) for (name in node.inputs) uses.merge(name, 1, Int::plus)
        val known = HashMap<String, Tensor>()
        fun value(name: String) = known[name] ?: given[name] ?: weights[name] ?: declared[name] ?: throw AssertionError("还没有 $name")
        for (node in needed.asReversed()) {
            val x = node.inputs.map { if (it.isEmpty()) null else value(it) }
            known[node.outputs.single()] = evaluate(node, x)
            // 用完就丢，不然几百层的中间结果一起留着，内存装不下。
            for (name in node.inputs) if (uses.merge(name, -1, Int::plus) == 0) known.remove(name)
        }
        return value(output)
    }

    private fun evaluate(node: OnnxGraph.Node, x: List<Tensor?>): Tensor {
        fun a(i: Int) = x[i]!!
        val attributes = Attributes(node.raw)
        return when (node.op) {
            "Constant" -> attributes.tensor("value")
            "Cast" -> a(0)
            "Shape" -> Tensor(intArrayOf(a(0).dims.size), DoubleArray(a(0).dims.size) { a(0).dims[it].toDouble() })
            "ConstantOfShape" -> a(0).integers().let { d -> val fill = attributes.tensor("value").v[0]; Tensor(d, DoubleArray(d.fold(1, Int::times)) { fill }) }
            "Add" -> pair(a(0), a(1)) { p, q -> p + q }
            "Sub" -> pair(a(0), a(1)) { p, q -> p - q }
            "Mul" -> pair(a(0), a(1)) { p, q -> p * q }
            "Div" -> pair(a(0), a(1)) { p, q -> p / q }
            "Mod" -> pair(a(0), a(1)) { p, q -> p % q }
            "Greater" -> pair(a(0), a(1)) { p, q -> if (p > q) 1.0 else 0.0 }
            "Sin" -> map(a(0)) { sin(it) }
            "Tanh" -> map(a(0)) { tanh(it) }
            "LeakyRelu" -> attributes.float("alpha").let { slope -> map(a(0)) { if (it < 0) it * slope else it } }
            "RandomNormalLike" -> map(a(0)) { 0.0 }
            "Unsqueeze" -> { val rank = a(0).dims.size + a(1).v.size; insert(a(0), a(1).integers().map { if (it < 0) it + rank else it }.toSet(), rank) }
            "Reshape" -> reshape(a(0), a(1).integers())
            "Transpose" -> transpose(a(0), attributes.integers("perm"))
            "Gather" -> gather(a(0), a(1), attributes.integers("axis").firstOrNull() ?: 0)
            "Concat" -> concat(x.map { it!! }, attributes.integers("axis").single())
            "Slice" -> slice(a(0), a(1).integers().single(), a(2).integers().single(), a(3).integers().single(), a(4).integers().single())
            "CumSum" -> { val axis = a(1).integers().single(); val t = a(0); alongAxis(t, axis) { from, step, n, out -> var sum = 0.0; for (i in 0 until n) { sum += t.v[from + i * step]; out[from + i * step] = sum } } }
            "Pad" -> pad(a(0), a(1).integers())
            "Resize" -> repeatLast(a(0), a(2).v)
            "MatMul" -> matmul(a(0), a(1))
            "Conv" -> convolve(a(0), a(1), x.getOrNull(2), attributes)
            "ConvTranspose" -> spread(a(0), a(1), x.getOrNull(2), attributes)
            else -> throw AssertionError("没见过的算子 ${node.op}（${node.name}）")
        }
    }

    private inline fun map(t: Tensor, f: (Double) -> Double) = Tensor(t.dims, DoubleArray(t.v.size) { f(t.v[it]) })

    /** 形状前面补 1，凑够 [rank] 维。 */
    private fun padded(t: Tensor, rank: Int) = IntArray(rank) { t.dims.getOrElse(it - rank + t.dims.size) { 1 } }

    private inline fun pair(a: Tensor, b: Tensor, f: (Double, Double) -> Double): Tensor {
        if (a.dims.contentEquals(b.dims)) return Tensor(a.dims, DoubleArray(a.v.size) { f(a.v[it], b.v[it]) })
        val rank = maxOf(a.dims.size, b.dims.size)
        val p = padded(a, rank); val q = padded(b, rank)
        val dims = IntArray(rank) { i -> if (p[i] == 1) q[i] else p[i].also { require(q[i] == 1 || q[i] == it) { "广播不了" } } }
        val out = DoubleArray(dims.fold(1, Int::times))
        for (n in out.indices) {
            var rest = n; var i = 0; var j = 0; var si = 1; var sj = 1
            for (d in rank - 1 downTo 0) {
                val at = rest % dims[d]; rest /= dims[d]
                if (p[d] > 1) i += at * si
                if (q[d] > 1) j += at * sj
                si *= p[d]; sj *= q[d]
            }
            out[n] = f(a.v[i], b.v[j])
        }
        return Tensor(dims, out)
    }

    private fun insert(t: Tensor, axes: Set<Int>, rank: Int): Tensor {
        val rest = t.dims.iterator()
        return Tensor(IntArray(rank) { if (it in axes) 1 else rest.next() }, t.v)
    }

    private fun reshape(t: Tensor, to: IntArray): Tensor {
        val dims = IntArray(to.size) { if (to[it] == 0) t.dims[it] else to[it] }
        val free = dims.indexOf(-1)
        if (free >= 0) dims[free] = t.v.size / dims.filterIndexed { i, _ -> i != free }.fold(1, Int::times)
        return Tensor(dims, t.v)
    }

    private fun strides(dims: IntArray) = IntArray(dims.size).also { s -> var step = 1; for (d in dims.indices.reversed()) { s[d] = step; step *= dims[d] } }

    private fun transpose(t: Tensor, perm: List<Int>): Tensor {
        val from = strides(t.dims)
        val dims = IntArray(perm.size) { t.dims[perm[it]] }
        return Tensor(dims, DoubleArray(t.v.size) { n ->
            var rest = n; var at = 0
            for (d in dims.indices.reversed()) { at += rest % dims[d] * from[perm[d]]; rest /= dims[d] }
            t.v[at]
        })
    }

    /** 每一条沿 [axis] 的线调用一次：起点、步长、长度、输出。 */
    private inline fun alongAxis(t: Tensor, axis: Int, line: (Int, Int, Int, DoubleArray) -> Unit): Tensor {
        val step = strides(t.dims)[axis]; val n = t.dims[axis]
        val out = DoubleArray(t.v.size)
        for (from in t.v.indices) if (from / step % n == 0) line(from, step, n, out)
        return Tensor(t.dims, out)
    }

    /** 沿 [axis] 按 [picks] 挑，切片、取值、重复都归到这里。 */
    private fun pick(t: Tensor, axis: Int, picks: IntArray): Tensor {
        val step = strides(t.dims)[axis]; val n = t.dims[axis]
        val dims = t.dims.copyOf().also { it[axis] = picks.size }
        val outer = t.v.size / (step * n).coerceAtLeast(1)
        val out = DoubleArray(outer * picks.size * step)
        for (o in 0 until outer) for ((i, from) in picks.withIndex()) System.arraycopy(t.v, (o * n + from) * step, out, (o * picks.size + i) * step, step)
        return Tensor(dims, out)
    }

    private fun gather(t: Tensor, index: Tensor, axis: Int): Tensor {
        val picked = pick(t, axis, index.integers().map { if (it < 0) it + t.dims[axis] else it }.toIntArray())
        return Tensor((t.dims.take(axis) + index.dims.toList() + t.dims.drop(axis + 1)).toIntArray(), picked.v)
    }

    private fun slice(t: Tensor, start: Int, end: Int, axis0: Int, step: Int): Tensor {
        val axis = if (axis0 < 0) axis0 + t.dims.size else axis0
        val n = t.dims[axis]
        fun real(at: Int) = if (at < 0) at + n else at
        val from = if (step > 0) real(start).coerceIn(0, n) else real(start).coerceIn(0, n - 1)
        val to = if (step > 0) real(end).coerceIn(0, n) else real(end).coerceIn(-1, n)
        val picks = ArrayList<Int>()
        var at = from
        while (if (step > 0) at < to else at > to) { picks += at; at += step }
        return pick(t, axis, picks.toIntArray())
    }

    private fun concat(parts: List<Tensor>, axis: Int): Tensor {
        val dims = parts[0].dims.copyOf().also { it[axis] = parts.sumOf { p -> p.dims[axis] } }
        val inner = strides(dims)[axis]
        val outer = dims.take(axis).fold(1, Int::times)
        val out = DoubleArray(dims.fold(1, Int::times))
        var at = 0
        for (o in 0 until outer) for (p in parts) { val size = p.dims[axis] * inner; System.arraycopy(p.v, o * size, out, at, size); at += size }
        return Tensor(dims, out)
    }

    private fun pad(t: Tensor, pads: IntArray): Tensor {
        val rank = t.dims.size
        val dims = IntArray(rank) { t.dims[it] + pads[it] + pads[it + rank] }
        val from = strides(t.dims)
        return Tensor(dims, DoubleArray(dims.fold(1, Int::times)) { n ->
            var rest = n; var at = 0; var inside = true
            for (d in dims.indices.reversed()) { val i = rest % dims[d] - pads[d]; rest /= dims[d]; if (i in 0 until t.dims[d]) at += i * from[d] else inside = false }
            if (inside) t.v[at] else 0.0
        })
    }

    private fun repeatLast(t: Tensor, scales: DoubleArray): Tensor {
        require(scales.dropLast(1).all { it == 1.0 }) { "只会放大最后一维" }
        val last = t.dims.size - 1
        return pick(t, last, IntArray((t.dims[last] * scales.last()).toInt()) { floor(it / scales.last()).toInt() })
    }

    private fun matmul(a: Tensor, b: Tensor): Tensor {
        val (mid, columns) = b.dims.toList().also { require(it.size == 2) }
        val rows = a.v.size / mid
        val out = DoubleArray(rows * columns)
        for (r in 0 until rows) for (m in 0 until mid) for (c in 0 until columns) out[r * columns + c] += a.v[r * mid + m] * b.v[m * columns + c]
        return Tensor(a.dims.copyOf().also { it[it.size - 1] = columns }, out)
    }

    private fun convolve(x: Tensor, w: Tensor, b: Tensor?, attributes: Attributes): Tensor {
        val stride = attributes.integers("strides").single(); val dilation = attributes.integers("dilations").single(); val pads = attributes.integers("pads")
        val (out, into, taps) = w.dims.toList()
        val length = x.dims[2]
        val made = (length + pads.sum() - (taps - 1) * dilation - 1) / stride + 1
        val y = DoubleArray(out * made)
        for (o in 0 until out) {
            if (b != null) y.fill(b.v[o], o * made, (o + 1) * made)
            for (i in 0 until into) for (tap in 0 until taps) {
                val weight = w.v[(o * into + i) * taps + tap]
                val shift = tap * dilation - pads[0]
                val first = maxOf(0, -Math.floorDiv(shift, stride))
                val last = minOf(made - 1, Math.floorDiv(length - 1 - shift, stride))
                for (t in first..last) y[o * made + t] += weight * x.v[i * length + t * stride + shift]
            }
        }
        return Tensor(intArrayOf(1, out, made), y)
    }

    private fun spread(x: Tensor, w: Tensor, b: Tensor?, attributes: Attributes): Tensor {
        val stride = attributes.integers("strides").single(); val pads = attributes.integers("pads")
        val (into, out, taps) = w.dims.toList()
        val length = x.dims[2]
        val made = (length - 1) * stride + taps - pads.sum()
        val y = DoubleArray(out * made)
        for (o in 0 until out) {
            if (b != null) y.fill(b.v[o], o * made, (o + 1) * made)
            for (i in 0 until into) for (tap in 0 until taps) {
                val weight = w.v[(i * out + o) * taps + tap]
                for (t in 0 until length) { val at = t * stride + tap - pads[0]; if (at in 0 until made) y[o * made + at] += weight * x.v[i * length + t] }
            }
        }
        return Tensor(intArrayOf(1, out, made), y)
    }

    private class Attributes(private val raw: ByteArray) {
        private val all = OnnxGraph.scan(raw).filter { it.field == 5 }.map { OnnxGraph.scan(raw, it.payloadStart, it.end) }
        private fun parts(name: String) = all.firstOrNull { a -> a.any { it.field == 1 && String(raw, it.payloadStart, it.end - it.payloadStart) == name } }.orEmpty()
        fun float(name: String): Double = parts(name).single { it.field == 2 && it.wire == 5 }.let { little(raw, it.payloadStart, 4).float.toDouble() }
        fun integers(name: String): List<Int> = parts(name).filter { it.field == 3 || it.field == 8 }.flatMap { numbers(raw, it) }.map(Long::toInt)
        fun tensor(name: String): Tensor = parts(name).single { it.field == 5 && it.wire == 2 }.let { tensor(raw, it.payloadStart, it.end).second }
    }

    private companion object {
        fun little(b: ByteArray, at: Int, size: Int): ByteBuffer = ByteBuffer.wrap(b, at, size).order(ByteOrder.LITTLE_ENDIAN)

        /** 整数可以一个一个存，也可以打成一包；都是变长编码。 */
        fun numbers(b: ByteArray, s: OnnxGraph.Span): List<Long> {
            val out = ArrayList<Long>()
            var at = s.payloadStart
            while (at < s.end) {
                var value = 0L; var shift = 0
                while (true) { val c = b[at++].toInt(); value = value or ((c and 0x7F).toLong() shl shift); shift += 7; if (c >= 0) break }
                out += value
            }
            return out
        }

        fun tensor(b: ByteArray, from: Int, to: Int): Pair<String, Tensor> {
            val fields = OnnxGraph.scan(b, from, to)
            val name = fields.firstOrNull { it.field == 8 }?.let { String(b, it.payloadStart, it.end - it.payloadStart) }.orEmpty()
            val dims = fields.filter { it.field == 1 }.flatMap { numbers(b, it) }.map(Long::toInt).toIntArray()
            val raw = fields.firstOrNull { it.field == 9 }?.let { little(b, it.payloadStart, it.end - it.payloadStart) } ?: throw AssertionError("$name 不是按原始字节存的")
            val count = dims.fold(1, Int::times)
            val type = numbers(b, fields.single { it.field == 2 }).single().toInt()
            return name to Tensor(dims, DoubleArray(count) {
                when (type) { 1 -> raw.float.toDouble(); 7 -> raw.long.toDouble(); 6 -> raw.int.toDouble(); 11 -> raw.double; 9 -> raw.get().toDouble(); else -> throw AssertionError("$name 的类型 $type 没见过") }
            })
        }
    }
}
