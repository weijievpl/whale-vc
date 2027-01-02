/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import org.json.JSONArray
import org.json.JSONObject

/** 调不成，[message] 是给用户看的原因。 */
internal class BlendRefused(message: String) : IllegalArgumentException(message)

/** 配方里的一个音色。[share] 是归一以后的份额，整份配方加起来是 1。 */
data class BlendPart(val roleId: String, val name: String, val share: Double)

/**
 * T-239：调色的配方——哪几个音色、各占多少（纯 JVM）。记在调出来的音色的 manifest 里，页面和电脑上的 AI 都看得到。
 */
data class BlendRecipe(val parts: List<BlendPart>) {
    /** 各占百分之几，加起来正好 100。 */
    fun percents(): List<Int> = percents(parts.map { it.share })

    /** 一行说完：「御姐 60% · 少年 40%」。 */
    fun brief(): String = parts.zip(percents()).joinToString(" · ") { (part, percent) -> "${part.name} $percent%" }

    fun toJson(): JSONArray = JSONArray().also { all ->
        for (part in parts) all.put(JSONObject().put("roleId", part.roleId).put("name", part.name).put("weight", part.share))
    }

    companion object {
        /** manifest 里的键。 */
        const val KEY = "blendRecipe"
        const val LEAST = 2
        const val MOST = 6

        /** [asked] 里的 share 是随便多大的正数，这里归一。个数不对、重复、不是正数的拒绝。 */
        internal fun of(asked: List<BlendPart>): BlendRecipe {
            if (asked.size !in LEAST..MOST) throw BlendRefused("要选 $LEAST 到 $MOST 个音色，现在是 ${asked.size} 个")
            if (asked.distinctBy { it.roleId }.size != asked.size) throw BlendRefused("同一个音色只能选一次")
            if (asked.any { !(it.share > 0.0) || !it.share.isFinite() }) throw BlendRefused("每个音色占的份额都要大于 0")
            // 先按最大的那个缩一遍，再大的数也加不出无穷。
            val top = asked.maxOf { it.share }
            val sum = asked.sumOf { it.share / top }
            val parts = asked.map { it.copy(share = it.share / top / sum) }
            if (parts.any { !(it.share > 0.0) }) throw BlendRefused("有一个音色占得太少，调不出来")
            return BlendRecipe(parts)
        }

        /** 不是调出来的、或者记录读不懂的，返回 null。 */
        fun read(manifest: JSONObject): BlendRecipe? = runCatching {
            val all = manifest.optJSONArray(KEY) ?: return null
            of(List(all.length()) { i -> all.getJSONObject(i).let { BlendPart(it.getString("roleId"), it.optString("name").ifBlank { it.getString("roleId") }, it.getDouble("weight")) } })
        }.getOrNull()

        /** 余数大的先进一，加起来正好 100。 */
        fun percents(shares: List<Double>): List<Int> {
            val sum = shares.sum()
            if (shares.isEmpty() || !(sum > 0.0) || !sum.isFinite()) return shares.map { 0 }
            val exact = shares.map { it / sum * 100 }
            val whole = exact.map { it.toInt() }.toIntArray()
            exact.indices.sortedByDescending { exact[it] - whole[it] }.take((100 - whole.sum()).coerceAtLeast(0)).forEach { whole[it]++ }
            return whole.toList()
        }

        /** 能不能和 [first] 调在一起。能就是 null，不能就说为什么。只看体检记录，不读模型。 */
        fun mismatch(first: ModelPassport?, other: ModelPassport?): String? = when {
            other == null -> "旧格式的音色，重新导入一次才能调色"
            first == null -> null
            other.sampleRate != first.sampleRate -> "这个是 ${other.sampleRate / 1000} kHz 的，只能和同样采样率的调"
            other.version != first.version -> "这个是 RVC ${other.version} 的，只能和同一代的调"
            other.pitched != first.pitched -> if (other.pitched) "这个带音高，选好的那个不带" else "这个不带音高，选好的那个带"
            other.vocoder != first.vocoder -> "这个用的是 ${other.vocoder} 声码器，和选好的不一样"
            else -> null
        }
    }
}
