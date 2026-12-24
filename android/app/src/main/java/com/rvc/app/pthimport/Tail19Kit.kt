/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream

/** 由 APK 自带模板推导出的「末级 19 层 FP32」配方：身份、原 plan、改写后的 plan 与 QDQ 骨架。 */
internal class Tail19Template(val key: RecipeKey, val sourcePlan: PthImport.Plan, val plan: PthImport.Plan, val graph: ByteArray)

/** T-116：从 pthkit.zip 取出某个底模的模板并推导配方（纯 JVM）。 */
internal object Tail19Kit {
    /** 四级上采样的底模；其余（v1_32k / v1_48k）是五级，末级不是 resblocks.9–11，没有配方。 */
    val SUPPORTED_BASES = setOf("v1_40k", "v2_32k", "v2_40k", "v2_48k")

    fun baseOf(version: Int, sr: Int): String = "v${version}_${sr / 1000}k"

    /** 这个底模不能生成附图的原因；能生成返回 null。 */
    fun unsupportedReason(base: String): String? =
        if (base in SUPPORTED_BASES) null else "$base 是五级模板，不支持末级 FP32，继续用标准 QDQ"

    /** 配方按标准声码器推导；MRF 款的残差块和最后一层都不一样，先不做。 */
    fun unsupportedVocoder(vocoder: String): String? =
        if (vocoder == PthTraits.STANDARD_VOCODER) null else "$vocoder 声码器的音色不支持末级 FP32，继续用标准 QDQ"

    fun derive(base: String, frames: Int, planText: String, graph: ByteArray): Tail19Template {
        val sourcePlan = PrecisionPlan.parseStrict(planText)
        val model = OnnxGraph.read(graph)
        val derivation = Tail19Recipe.derive(model, sourcePlan)
        val plan = Tail19Recipe.rewritePlan(sourcePlan, derivation)
        val rewritten = Tail19Recipe.rewriteGraph(model, derivation)
        return Tail19Template(Tail19Recipe.recipeKey(base, frames, Tail19Recipe.planText(plan), rewritten), sourcePlan, plan, rewritten)
    }

    fun fromZip(zip: InputStream, base: String, frames: Int): Tail19Template? {
        val planLeaf = "${base}_L$frames.plan"
        val graphLeaf = "${base}_L${frames}_qdq.onnx"
        var plan: ByteArray? = null
        var graph: ByteArray? = null
        ZipInputStream(zip).use { zin ->
            var e = zin.nextEntry
            while (e != null && (plan == null || graph == null)) {
                when (e.name.substringAfterLast('/')) {
                    planLeaf -> plan = zin.readBytes()
                    graphLeaf -> graph = zin.readBytes()
                }
                e = zin.nextEntry
            }
        }
        return derive(base, frames, (plan ?: return null).toString(Charsets.UTF_8), graph ?: return null)
    }

    /** 模板随 APK 固定，进程内推导一次就够。 */
    private val keys = ConcurrentHashMap<String, RecipeKey>()

    fun keyFor(base: String, frames: Int, openKit: () -> InputStream): RecipeKey? {
        val id = "$base|$frames"
        keys[id]?.let { return it }
        return openKit().use { fromZip(it, base, frames) }?.key?.also { keys[id] = it }
    }
}
