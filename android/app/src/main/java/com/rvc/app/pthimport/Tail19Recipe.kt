/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import java.io.ByteArrayOutputStream

/**
 * 最小 ONNX protobuf 读改（纯 JVM）：只解析 ModelProto.graph(7) → GraphProto.node(1) → NodeProto 的
 * input(1) / output(2) / name(3) / op_type(4)；其余所有字段按原字节保留。用于从 APK 自带的 QDQ 骨架
 * 推导并改写「末级 19 层 FP32」图（T-107 F4），不引入任何 ONNX 依赖。
 */
internal object OnnxGraph {
    class Node internal constructor(
        val name: String,
        val op: String,
        val inputs: List<String>,
        val outputs: List<String>,
        internal val raw: ByteArray,
    )

    class Model internal constructor(
        internal val bytes: ByteArray,
        internal val graphSpan: Span,
        internal val graphBytes: ByteArray,
        internal val nodeSpans: List<Span>,
        val nodes: List<Node>,
        /** 图输入与模板自带 initializer 的名字（推导时视为已定义）。 */
        val declared: Set<String>,
    )

    internal class Span(val field: Int, val wire: Int, val start: Int, val payloadStart: Int, val end: Int)

    private fun varint(b: ByteArray, at: Int): Pair<Long, Int> {
        var r = 0L
        var shift = 0
        var i = at
        while (true) {
            require(i < b.size) { "protobuf 截断" }
            val c = b[i++].toInt() and 0xff
            r = r or ((c and 0x7f).toLong() shl shift)
            if (c < 0x80) return r to i
            shift += 7
            require(shift < 64) { "protobuf varint 过长" }
        }
    }

    internal fun scan(b: ByteArray, from: Int = 0, to: Int = b.size): List<Span> {
        val out = ArrayList<Span>()
        var i = from
        while (i < to) {
            val start = i
            val (key, p) = varint(b, i)
            i = p
            val field = (key ushr 3).toInt()
            val wire = (key and 7).toInt()
            var payloadStart = i
            when (wire) {
                0 -> i = varint(b, i).second
                1 -> i += 8
                2 -> {
                    val (len, q) = varint(b, i)
                    payloadStart = q
                    i = q + len.toInt()
                }
                5 -> i += 4
                else -> throw IllegalArgumentException("不支持的 protobuf wire 类型 $wire")
            }
            require(i <= to) { "protobuf 字段越界" }
            out += Span(field, wire, start, payloadStart, i)
        }
        return out
    }

    private fun str(b: ByteArray, s: Span) = String(b, s.payloadStart, s.end - s.payloadStart, Charsets.UTF_8)

    fun read(bytes: ByteArray): Model {
        val graph = scan(bytes).singleOrNull { it.field == 7 && it.wire == 2 } ?: throw IllegalArgumentException("缺少 graph")
        val g = bytes.copyOfRange(graph.payloadStart, graph.end)
        val spans = scan(g)
        val nodeSpans = spans.filter { it.field == 1 && it.wire == 2 }
        val nodes = nodeSpans.map { ns ->
            val raw = g.copyOfRange(ns.payloadStart, ns.end)
            val f = scan(raw)
            Node(
                name = f.firstOrNull { it.field == 3 }?.let { str(raw, it) } ?: "",
                op = f.firstOrNull { it.field == 4 }?.let { str(raw, it) } ?: "",
                inputs = f.filter { it.field == 1 }.map { str(raw, it) },
                outputs = f.filter { it.field == 2 }.map { str(raw, it) },
                raw = raw,
            )
        }
        val declared = HashSet<String>()
        for (s in spans) {
            if (s.wire != 2) continue
            val sub = g.copyOfRange(s.payloadStart, s.end)
            when (s.field) {
                11 -> scan(sub).firstOrNull { it.field == 1 && it.wire == 2 }?.let { declared += str(sub, it) } // ValueInfoProto.name
                5 -> scan(sub).firstOrNull { it.field == 8 && it.wire == 2 }?.let { declared += str(sub, it) } // TensorProto.name
            }
        }
        return Model(bytes, graph, g, nodeSpans, nodes, declared)
    }

    private fun writeVarint(o: ByteArrayOutputStream, v0: Long) {
        var v = v0
        while (true) {
            if (v and 0x7fL.inv() == 0L) { o.write(v.toInt()); return }
            o.write(((v and 0x7f) or 0x80).toInt())
            v = v ushr 7
        }
    }

    private fun writeBytesField(o: ByteArrayOutputStream, field: Int, payload: ByteArray) {
        writeVarint(o, ((field shl 3) or 2).toLong())
        writeVarint(o, payload.size.toLong())
        o.write(payload)
    }

    /** 删掉 [drop] 里的节点，把其余节点的输入按 [rename] 改名；图与模型的其余字段逐字节保留。 */
    fun rewrite(model: Model, drop: Set<Node>, rename: Map<String, String>): ByteArray {
        val g = ByteArrayOutputStream(model.graphBytes.size)
        var nodeIndex = 0
        for (s in scan(model.graphBytes)) {
            if (s.field == 1 && s.wire == 2) {
                val node = model.nodes[nodeIndex++]
                if (node in drop) continue
                val n = ByteArrayOutputStream(node.raw.size + 32)
                for (f in scan(node.raw)) {
                    if (f.field == 1 && f.wire == 2) {
                        val old = str(node.raw, f)
                        writeBytesField(n, 1, (rename[old] ?: old).toByteArray(Charsets.UTF_8))
                    } else {
                        n.write(node.raw, f.start, f.end - f.start)
                    }
                }
                writeBytesField(g, 1, n.toByteArray())
            } else {
                g.write(model.graphBytes, s.start, s.end - s.start)
            }
        }
        return withGraph(model, g.toByteArray())
    }

    private fun withGraph(model: Model, graph: ByteArray): ByteArray {
        val m = ByteArrayOutputStream(model.bytes.size)
        for (s in scan(model.bytes)) {
            if (s === model.graphSpan || (s.field == 7 && s.wire == 2)) writeBytesField(m, 7, graph)
            else m.write(model.bytes, s.start, s.end - s.start)
        }
        return m.toByteArray()
    }

    /**
     * T-133：逐个节点改图。[change] 返回 null 表示原样保留，否则用返回的节点顶替它（可以多于一个）。
     * 名字在 [forgetShapes] 里的形状记录（value_info，可有可无）删掉，免得和改后的形状打架。其余字段逐字节保留。
     */
    fun edit(model: Model, forgetShapes: Set<String>, change: (Node) -> List<ByteArray>?): ByteArray {
        val b = model.graphBytes
        val g = ByteArrayOutputStream(b.size + 1024)
        var nodeIndex = 0
        for (s in scan(b)) {
            val instead = if (s.field == 1 && s.wire == 2) change(model.nodes[nodeIndex++]) else null
            val stale = s.field == 13 && s.wire == 2 &&
                scan(b, s.payloadStart, s.end).any { it.field == 1 && it.wire == 2 && str(b, it) in forgetShapes }
            when {
                stale -> Unit
                instead == null -> g.write(b, s.start, s.end - s.start)
                else -> for (raw in instead) writeBytesField(g, 1, raw)
            }
        }
        return withGraph(model, g.toByteArray())
    }

    /** 在原有输入后面多接一个。 */
    fun withInput(node: Node, name: String): ByteArray {
        val n = ByteArrayOutputStream(node.raw.size + name.length + 4)
        n.write(node.raw)
        writeBytesField(n, 1, name.toByteArray(Charsets.UTF_8))
        return n.toByteArray()
    }

    /** 同款节点，输入、输出和节点名各换个名字。 */
    fun renamed(node: Node, rename: (String) -> String): ByteArray {
        val n = ByteArrayOutputStream(node.raw.size + 32)
        for (f in scan(node.raw)) {
            if (f.field in 1..3 && f.wire == 2) writeBytesField(n, f.field, rename(str(node.raw, f)).toByteArray(Charsets.UTF_8))
            else n.write(node.raw, f.start, f.end - f.start)
        }
        return n.toByteArray()
    }

    /** 一张 TensorProto 的形状：[b] 是它所在的字节，[fields] 是它的各个字段。 */
    fun dims(b: ByteArray, fields: List<Span>): List<Int> =
        fields.filter { it.field == 1 && it.wire == 0 }.map { varint(b, it.payloadStart).first.toInt() }

    /** Constant 节点里的浮点数和形状；不是浮点常数返回 null。 */
    fun floatConstant(node: Node): Pair<List<Int>, FloatArray>? {
        val b = node.raw
        val attribute = scan(b).singleOrNull { it.field == 5 && it.wire == 2 } ?: return null
        val tensor = scan(b, attribute.payloadStart, attribute.end).singleOrNull { it.field == 5 && it.wire == 2 } ?: return null
        val fields = scan(b, tensor.payloadStart, tensor.end)
        val type = fields.firstOrNull { it.field == 2 && it.wire == 0 } ?: return null
        val raw = fields.firstOrNull { it.field == 9 && it.wire == 2 } ?: return null
        if (varint(b, type.payloadStart).first != PthImport.FLOAT.toLong()) return null
        val dims = dims(b, fields)
        val values = java.nio.ByteBuffer.wrap(b, raw.payloadStart, raw.end - raw.payloadStart).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        return dims to FloatArray((raw.end - raw.payloadStart) / 4) { values.float }
    }

    /** 同一个 Constant 节点，里面换成另一张浮点张量。 */
    fun withFloatConstant(node: Node, dims: List<Int>, values: FloatArray): ByteArray {
        val tensor = ByteArrayOutputStream()
        for (d in dims) { writeVarint(tensor, 1L shl 3); writeVarint(tensor, d.toLong()) }
        writeVarint(tensor, 2L shl 3); writeVarint(tensor, PthImport.FLOAT.toLong())
        writeBytesField(tensor, 9, PthImport.littleEndian(values))
        val attribute = ByteArrayOutputStream()
        writeBytesField(attribute, 1, "value".toByteArray(Charsets.UTF_8))
        writeBytesField(attribute, 5, tensor.toByteArray())
        writeVarint(attribute, 20L shl 3); writeVarint(attribute, TENSOR_ATTRIBUTE)
        val n = ByteArrayOutputStream(node.raw.size + 64)
        for (f in scan(node.raw)) {
            if (f.field == 5 && f.wire == 2) writeBytesField(n, 5, attribute.toByteArray())
            else n.write(node.raw, f.start, f.end - f.start)
        }
        return n.toByteArray()
    }

    /** AttributeProto.type：值是一张张量。 */
    private const val TENSOR_ATTRIBUTE = 4L
}

/**
 * T-107 F4（Astra v0.9.6 规格 2B）：实时「末级 19 层 FP32」配方，从 APK 自带的 QDQ 骨架与 plan 推导（纯 JVM）。
 *
 * - 目标：四级上采样模板的 `resblocks.9–11.convs{1,2}.{0,1,2}`（18 个）+ `conv_post`，按精确名展开，不按名称片段整图替换；
 * - 每个目标 Conv 的权重 / 偏置改 FLOAT，输入接回量化前激活、输出旁路 Q→DQ（下游改接浮点激活）；
 *   输入激活的 Q→DQ 仍被区外算子使用时拒绝（需单独评审新拓扑），留 QDQ。
 * - 五级模板（v1_32k / v1_48k，真实末级是 resblocks.12–14）**拒绝**，留 QDQ，另出配方前不开放。
 * - 结果可复现：同一模板推导出的配方与图字节完全一致（摘要即身份）。
 */
internal object Tail19Recipe {
    class Rejected(message: String) : IllegalArgumentException(message)

    const val REVISION = 1
    const val WHITELIST_STAGES = 4

    data class Derivation(
        val stages: Int,
        val targets: List<String>,
        val biases: List<String>,
        val inputs: Set<String>,
        val outputs: Set<String>,
        val removedActivations: Set<String>,
        internal val dropped: Set<OnnxGraph.Node>,
        internal val rename: Map<String, String>,
    ) {
        val removedQ: Int get() = dropped.count { it.op == "QuantizeLinear" }
        val removedDq: Int get() = dropped.count { it.op == "DequantizeLinear" }
    }

    fun stagesOf(plan: PthImport.Plan): Int {
        val rx = Regex("resblocks\\.(\\d+)\\.")
        val max = plan.rows.mapNotNull { r -> rx.find(r.name)?.groupValues?.get(1)?.toInt() }.maxOrNull()
            ?: throw Rejected("plan 里没有 resblocks")
        return (max + 1) / 3
    }

    fun targetWeights(stages: Int): List<String> {
        val last = stages * 3 - 1
        return (last - 2..last).flatMap { k -> listOf(1, 2).flatMap { c -> (0..2).map { j -> "n.dec.resblocks.$k.convs$c.$j.weight" } } } +
            "n.dec.conv_post.weight"
    }

    fun derive(model: OnnxGraph.Model, plan: PthImport.Plan): Derivation {
        val stages = stagesOf(plan)
        if (stages != WHITELIST_STAGES) throw Rejected("五级上采样模板（末级是 resblocks.${stages * 3 - 3}–${stages * 3 - 1}）不套用 9–11，留 QDQ")
        val nodes = model.nodes
        val producer = HashMap<String, OnnxGraph.Node>()
        val consumers = HashMap<String, MutableList<OnnxGraph.Node>>()
        for (n in nodes) {
            for (o in n.outputs) require(producer.put(o, n) == null) { "重复输出 $o" }
            for (i in n.inputs) if (i.isNotEmpty()) consumers.getOrPut(i) { ArrayList() } += n
        }
        val weights = targetWeights(stages)
        val targets = ArrayList<OnnxGraph.Node>()
        val dropped = LinkedHashSet<OnnxGraph.Node>()
        val rename = LinkedHashMap<String, String>()
        val biases = ArrayList<String>()
        val inputs = LinkedHashSet<String>()
        val outputs = LinkedHashSet<String>()
        for (w in weights) {
            val dq = nodes.singleOrNull { it.op == "DequantizeLinear" && it.inputs.firstOrNull() == "${w}_quantized" }
                ?: throw Rejected("找不到 $w 的权重反量化节点")
            val conv = consumers[dq.outputs[0]].orEmpty().singleOrNull { it.op == "Conv" }
                ?: throw Rejected("$w 不是唯一一个 Conv 的权重")
            if (consumers[dq.outputs[0]].orEmpty().size != 1) throw Rejected("$w 的反量化输出还有别的消费者")
            targets += conv
            dropped += dq
            rename[dq.outputs[0]] = w
            if (w.endsWith("conv_post.weight")) {
                if (conv.inputs.size > 2 && conv.inputs[2].isNotEmpty()) throw Rejected("conv_post 不应有偏置")
            } else {
                val biasIn = conv.inputs.getOrNull(2) ?: throw Rejected("$w 的 Conv 缺偏置")
                val bdq = producer[biasIn]?.takeIf { it.op == "DequantizeLinear" } ?: throw Rejected("$w 的偏置不是反量化输出")
                val b = w.removeSuffix(".weight") + ".bias"
                if (bdq.inputs.firstOrNull() != "${b}_quantized") throw Rejected("偏置名不符：${bdq.inputs.firstOrNull()}")
                dropped += bdq
                rename[biasIn] = b
                biases += b
            }
        }
        val targetSet = targets.toSet()
        val removedActs = LinkedHashSet<String>()
        for (conv in targets) {
            // 输入：DQ ← Q ← 激活
            val dq = producer[conv.inputs[0]]?.takeIf { it.op == "DequantizeLinear" } ?: throw Rejected("${conv.name} 输入不是反量化输出")
            val q = producer[dq.inputs[0]]?.takeIf { it.op == "QuantizeLinear" } ?: throw Rejected("${conv.name} 输入缺量化节点")
            val act = q.inputs[0]
            inputs += act
            rename[conv.inputs[0]] = act
            // 输出：激活 → Q → DQ → 下游（改接浮点激活）
            val out = conv.outputs[0]
            outputs += out
            for (oq in consumers[out].orEmpty().filter { it.op == "QuantizeLinear" }) {
                dropped += oq
                for (odq in consumers[oq.outputs[0]].orEmpty()) {
                    if (odq.op != "DequantizeLinear") throw Rejected("${conv.name} 输出量化后不是反量化")
                    dropped += odq
                    rename[odq.outputs[0]] = out
                }
            }
            removedActs += out
        }
        // 输入激活：所有 Q→DQ 的消费者都是目标时整条支路移除，否则保留支路给区外算子。
        for (act in inputs) {
            val qs = consumers[act].orEmpty().filter { it.op == "QuantizeLinear" }
            val dqs = qs.flatMap { consumers[it.outputs[0]].orEmpty() }
            val onlyTargets = dqs.all { d -> d.op == "DequantizeLinear" && consumers[d.outputs[0]].orEmpty().all { it in targetSet } }
            // 规格：其他消费者仍需量化时必须保留支路并单独评审新拓扑——首版直接拒绝，留 QDQ。
            if (!onlyTargets) throw Rejected("输入激活 $act 的量化支路还被区外算子使用，需单独评审")
            dropped += qs
            dropped += dqs
            removedActs += act
        }
        val planActs = plan.rows.filter { it.kind == 'A' }.map { it.name }.toSet()
        return Derivation(stages, weights, biases, inputs, outputs, removedActs.filter { it in planActs }.toSet(), dropped, rename)
    }

    /** 配方改写：19 个 W 与 18 个 B 改 F，去掉不再被引用的 A；R 不变。 */
    fun rewritePlan(plan: PthImport.Plan, d: Derivation): PthImport.Plan {
        val toFloat = (d.targets + d.biases).toSet()
        val rows = ArrayList<PthImport.PlanRow>()
        for (r in plan.rows) {
            when {
                (r.kind == 'W' || r.kind == 'B') && r.name in toFloat -> Unit
                r.kind == 'A' && r.name in d.removedActivations -> Unit
                else -> rows += r
            }
        }
        for (name in toFloat.sorted()) rows += PthImport.PlanRow('F', name, "", "", emptyList())
        return PthImport.Plan(rows)
    }

    fun rewriteGraph(model: OnnxGraph.Model, d: Derivation): ByteArray = OnnxGraph.rewrite(model, d.dropped, d.rename)

    /** 与 .plan 文件同格式的文本（R / W / B / A / F），用于摘要与落盘。 */
    fun planText(plan: PthImport.Plan): String = buildString {
        for (r in plan.rows) {
            when (r.kind) {
                'R' -> append("R\t").append(r.name).append('\t').append(r.src).append('\t').append(r.algo).append('\t').append(r.dims.joinToString(",")).append('\n')
                'W' -> append("W\t").append(r.name).append('\t').append(r.src).append('\n')
                'B' -> append("B\t").append(r.name).append('\t').append(r.src).append('\t').append(r.algo).append('\n')
                else -> append(r.kind).append('\t').append(r.name).append('\n')
            }
        }
    }

    /** 由模板与 plan 推导出的配方身份（摘要即身份：同一模板推导结果逐字节一致）。 */
    fun recipeKey(base: String, frames: Int, planText: String, graph: ByteArray): RecipeKey {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        fun hex(b: ByteArray) = md.digest(b).joinToString("") { "%02x".format(it) }
        return RecipeKey(base, frames, Precision.LIVE_TAIL19, REVISION, hex(graph), hex(planText.toByteArray(Charsets.UTF_8)))
    }
}
