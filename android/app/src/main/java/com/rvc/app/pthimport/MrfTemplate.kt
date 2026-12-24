/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import kotlin.math.PI
import kotlin.math.abs

/**
 * T-133：让标准模板也能装下 Applio 的 MRF HiFi-GAN 声码器（纯 JVM）。
 *
 * 两种声码器的算法相同，差别只有三处，在手机上现改模板就行，不用多带一套：
 * 1. 残差块和上采样层换了名字，首尾两层卷积也做了权重归一化；
 * 2. 音源除了基频还叠了几条泛音，合成一路的那层多几个输入；
 * 3. 最后一层卷积多一个偏置。
 *
 * 模板里的正弦是 sin(相位 × 2π)，相位以「周」计。把 2π 换成 2π × [1, 2, …, n] 就是全部泛音；
 * 相位锁定的初相加在乘法之前，也会跟着乘上倍数，所以前后两块之间每条泛音都接得上。
 */
internal object MrfTemplate {
    class Adapted(val plan: PthImport.Plan, val f32: ByteArray, val qdq: ByteArray)

    /** 每级上采样后面并排几个残差块（卷积核 3 / 7 / 11）。 */
    private const val BLOCKS_PER_STAGE = 3
    private const val MAX_HARMONICS = 64
    private const val POST_WEIGHT = "n.dec.conv_post.weight"
    private const val POST_BIAS = "n.dec.conv_post.bias"
    private const val PRE_BIAS = "n.dec.conv_pre.bias"
    private const val MIX_WEIGHT = "n.${PthTraits.SOURCE_MIX}"
    private val residual = Regex("dec\\.resblocks\\.(\\d+)\\.convs([12])\\.(\\d+)\\.(weight|bias)")

    /** 把解出来的那一档模板就地改成 MRF 款。 */
    fun rewrite(kit: PthTemplateKit.Kit, tier: String, harmonics: Int) {
        val adapted = adapt(PthImport.parsePlan(kit.plan(tier).readText()), kit.tplF32(tier).readBytes(), kit.tplQdq(tier).readBytes(), harmonics)
        kit.plan(tier).writeText(Tail19Recipe.planText(adapted.plan))
        kit.tplF32(tier).writeBytes(adapted.f32)
        kit.tplQdq(tier).writeBytes(adapted.qdq)
    }

    fun adapt(plan: PthImport.Plan, f32: ByteArray, qdq: ByteArray, harmonics: Int): Adapted {
        require(harmonics in 1..MAX_HARMONICS) { "音源有 $harmonics 条，结构和模板不一致" }
        val float = OnnxGraph.read(f32)
        // 偏置的缩放要用到它那层的输入激活；浮点图里直接就是激活的名字。
        val lastActivation = lastConv(float).inputs[0]
        return Adapted(adaptPlan(plan, harmonics, lastActivation), adaptGraph(float, harmonics), quantized(qdq, harmonics))
    }

    /** 只改量化图：给已经装好的 MRF 音色补另一档的图时用，见 [TierGraph]。 */
    fun quantized(qdq: ByteArray, harmonics: Int): ByteArray = adaptGraph(OnnxGraph.read(qdq), harmonics)

    /** 标准模型里的张量名 → MRF 模型里的张量名。 */
    fun sourceName(standard: String): String {
        residual.matchEntire(standard)?.let { match ->
            val (block, conv, layer, part) = match.destructured
            val index = block.toInt()
            return "dec.mrfs.${index / BLOCKS_PER_STAGE}.${index % BLOCKS_PER_STAGE}.layers.$layer.conv$conv.$part"
        }
        return if (standard.startsWith("dec.ups.")) "dec.upsamples.${standard.removePrefix("dec.ups.")}" else standard
    }

    private fun adaptPlan(plan: PthImport.Plan, harmonics: Int, lastActivation: String): PthImport.Plan {
        val rows = ArrayList<PthImport.PlanRow>(plan.rows.size + 2)
        for (row in plan.rows) {
            rows += when {
                row.kind != 'R' -> row
                row.src == PthTraits.SOURCE_MIX -> row.copy(dims = listOf(1, harmonics))
                row.src == "dec.conv_pre.weight" || row.src == "dec.conv_post.weight" -> row.copy(algo = "wn")
                else -> row.copy(src = sourceName(row.src))
            }
        }
        rows += PthImport.PlanRow('R', POST_BIAS, "dec.conv_post.bias", "plain", listOf(1))
        rows += PthImport.PlanRow('B', POST_BIAS, lastActivation, POST_WEIGHT, emptyList())
        return PthImport.Plan(rows)
    }

    private fun lastConv(model: OnnxGraph.Model): OnnxGraph.Node {
        val conv = model.nodes.single { it.op == "Conv" && it.inputs[1].startsWith(POST_WEIGHT) }
        check(conv.inputs.size == 2) { "模板最后一层卷积已经有偏置" }
        return conv
    }

    private fun adaptGraph(model: OnnxGraph.Model, harmonics: Int): ByteArray {
        val producer = HashMap<String, OnnxGraph.Node>()
        for (node in model.nodes) for (output in node.outputs) producer[output] = node
        val sine = model.nodes.single { it.op == "Sin" && it.outputs[0].contains("l_sin_gen") }
        val angle = producer.getValue(sine.inputs[0])
        val turn = angle.inputs.mapNotNull { producer[it] }.single { it.op == "Constant" }
        val value = OnnxGraph.floatConstant(turn)
        val isTurn = value != null && value.first.isEmpty() && value.second.size == 1 && abs(value.second[0] - TURN) < 1e-5
        check(angle.op == "Mul" && isTurn && model.nodes.count { turn.outputs[0] in it.inputs } == 1) { "模板里的音源不是「相位 × 2π」" }

        val last = lastConv(model)
        // 量化图里的偏置也是整数，照着第一层卷积的那个反量化节点抄一份。
        val bias = model.nodes.firstOrNull { it.op == "DequantizeLinear" && it.outputs[0] == PRE_BIAS }
            ?.let { node -> OnnxGraph.renamed(node) { it.replace("conv_pre", "conv_post") } }
        return OnnxGraph.edit(model, widened(model, turn)) { node ->
            when {
                node === turn -> listOf(
                    OnnxGraph.withFloatConstant(turn, listOf(1, 1, harmonics), FloatArray(harmonics) { (TURN * (it + 1)).toFloat() }),
                )
                node === last -> listOfNotNull(bias, OnnxGraph.withInput(last, POST_BIAS))
                else -> null
            }
        }
    }

    /** 从 [turn] 到合成一路之前，每个中间结果都从一条变成好几条，模板里记的旧形状不能再用。节点按先后排好，走一遍就够。 */
    private fun widened(model: OnnxGraph.Model, turn: OnnxGraph.Node): Set<String> {
        val out = HashSet(turn.outputs)
        for (node in model.nodes) {
            if (node.op != "MatMul" && node.inputs.any { it in out || it == MIX_WEIGHT }) out += node.outputs
        }
        return out
    }

    private const val TURN = 2.0 * PI
}
