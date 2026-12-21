/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.pthimport.GeneratorAsset
import com.rvc.app.pthimport.Precision
import com.rvc.app.pthimport.RecipeKey
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream
import org.json.JSONObject

/** 生成器用途：实时（默认）或离线工坊。 */
enum class GeneratorPurpose { LIVE, OFFLINE }

/**
 * T-107 F3（Astra v0.9.6 规格 2.0 第 4 条 / 2A）：冷启动时到底用哪张生成器图（纯 JVM）。
 *
 * - 基础 QDQ 图永远是默认与回退；候选附图只在「用途、精度、后端、帧数 L、特征维、输出率、相位接口、
 *   绑定的基础图完整摘要」全部吻合时才采用，任何一项不合直接退基础图并给出原因。
 * - 混合 FP16 只允许 OFFLINE + ORT；末级 19 层 FP32 只允许 LIVE + ORT；QNN 与全局偏好一律不得串用。
 * - 附图的帧数取自描述符（[RecipeKey.frames]），绝不按新文件名猜 L35。
 */
object GeneratorSelection {
    data class Selection(val base: File, val candidate: GeneratorAsset?, val reason: String) {
        val graph: File get() = candidate?.graph ?: base
    }

    /** 精度 × 用途 × 后端是否准入；不准入返回人话原因。 */
    fun admissible(purpose: GeneratorPurpose, precision: Precision, backend: NativeEngineConfig.BackendPreference): String? = when (precision) {
        Precision.QDQ -> null
        Precision.OFFLINE_MIX16 -> when {
            purpose != GeneratorPurpose.OFFLINE -> "混合 FP16 只用于离线工坊，实时变声不使用"
            backend != NativeEngineConfig.BackendPreference.ORT -> "混合 FP16 只在 CPU（ORT）上运行"
            else -> null
        }
        Precision.LIVE_TAIL19 -> when {
            purpose != GeneratorPurpose.LIVE -> "末级 FP32 实验档只用于实时变声"
            backend != NativeEngineConfig.BackendPreference.ORT -> "末级 FP32 实验档只在 CPU（ORT）上运行"
            else -> null
        }
    }

    /**
     * @param base 角色为该档位选出的基础生成器（[StreamQdqRole.generatorFor]）
     * @param baseSha256 基础生成器的完整摘要（manifest 已验签）；未知则不采用任何附图
     * @param tierFrames 档位窗口所需帧数（[NativeEngineConfig.Tier.len]）
     */
    fun resolveForUse(
        base: File,
        baseSha256: String?,
        baseFrames: Int,
        tierFrames: Int,
        emb: Int,
        phaseLock: Boolean,
        purpose: GeneratorPurpose,
        precision: Precision,
        backend: NativeEngineConfig.BackendPreference,
        candidate: GeneratorAsset?,
    ): Selection {
        if (precision == Precision.QDQ) return Selection(base, null, "基础 QDQ")
        admissible(purpose, precision, backend)?.let { return Selection(base, null, it) }
        val c = candidate ?: return Selection(base, null, "本角色没有可用的附图，使用基础 QDQ")
        val why = when {
            c.key.precision != precision -> "附图精度不符"
            baseSha256 == null || c.qdqSha256 != baseSha256 -> "附图绑定的基础图与当前角色不符"
            c.key.frames != baseFrames -> "附图帧数 L${c.key.frames} 与基础图 L$baseFrames 不符"
            c.key.frames < tierFrames -> "附图帧数 L${c.key.frames} 不够档位窗口 L$tierFrames"
            c.emb != emb -> "附图特征维 ${c.emb} 与角色 $emb 不符"
            c.outputHz !in GeneratorOutputRate.SUPPORTED -> "附图输出率非法"
            c.hasPh0 && !phaseLock -> "附图需要相位输入，但当前未开相位锁定"
            !c.graph.isFile || c.graph.length() <= 0 -> "附图文件缺失"
            else -> null
        }
        return if (why != null) Selection(base, null, "$why，使用基础 QDQ") else Selection(base, c, "使用附图 ${c.key.recipeId}")
    }

    /** APK 内 pthkit.zip 的附图配方清单（`precision_recipes.json`）；没有清单 / 坏清单 = 没有任何附图配方。 */
    fun availableRecipes(pthkitZip: InputStream): List<RecipeKey> {
        ZipInputStream(pthkitZip).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                if (!e.isDirectory && e.name.substringAfterLast('/') == RECIPES_MANIFEST) {
                    val text = zin.readBytes().takeIf { it.size <= 256 * 1024 }?.toString(Charsets.UTF_8) ?: return emptyList()
                    return parseRecipes(text)
                }
                e = zin.nextEntry
            }
        }
        return emptyList()
    }

    const val RECIPES_MANIFEST = "precision_recipes.json"

    internal fun parseRecipes(text: String): List<RecipeKey> {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        if (root.optInt("schema", -1) != 1) return emptyList()
        val arr = root.optJSONArray("recipes") ?: return emptyList()
        val out = ArrayList<RecipeKey>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val precision = Precision.entries.firstOrNull { it.name == o.optString("precision") } ?: continue
            if (precision == Precision.QDQ) continue
            val key = runCatching {
                RecipeKey(o.getString("base"), o.getInt("frames"), precision, o.getInt("revision"), o.getString("template_sha256"), o.getString("plan_sha256"))
            }.getOrNull() ?: continue
            if (o.optString("recipe_id") != key.recipeId) continue
            out += key
        }
        return out
    }
}
