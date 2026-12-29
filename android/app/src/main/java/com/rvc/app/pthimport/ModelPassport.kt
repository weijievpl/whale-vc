/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.ArchivePathSafety
import com.rvc.app.nativeengine.FaissIvfIndex
import java.io.File
import java.util.Locale
import org.json.JSONObject

/**
 * T-133：模型体检身份证——一份模型是什么结构、哪些参数对它有用（纯 JVM）。
 *
 * 导入时从张量形状和配置里读出来，随角色包记进 manifest；索引条数每次从索引文件头现读。
 * 内置音色和旧版导入的没有这份记录：它们都是带音高的标准声码器，这两项仍然确定；说话人和特征模型就不显示，不猜。
 */
data class ModelPassport(
    val version: String,
    val sampleRate: Int,
    val pitched: Boolean = true,
    val vocoder: String = PthTraits.STANDARD_VOCODER,
    /** 训练了几个人；0 = 文件没写明。 */
    val speakers: Int = 0,
    val embedder: String? = null,
    /** 索引里的特征条数；0 = 没有索引，-1 = 文件读不出来。 */
    val indexVectors: Int = 0,
    /** 导入时记过体检结果；内置音色和旧版导入的没有。 */
    val recorded: Boolean = true,
    /** 导入时带了索引、却没用上的原因。 */
    val indexNote: String? = null,
) {
    data class Row(val label: String, val value: String, val note: String? = null)

    /** 每一帧特征有多少个数，索引里每一条也是这么多。 */
    val features: Int get() = if (version == "v1") 256 else 768

    /** 一行说完，转换进度里用。 */
    fun brief(): String = listOf("RVC $version", rate(), if (pitched) "有音高" else "没有音高", vocoder).joinToString(" · ")

    /** 能不能用，哪些参数对它不起作用。 */
    fun verdict(): String {
        val idle = listOfNotNull("移调".takeIf { !pitched }, "音色度".takeIf { indexVectors <= 0 }, "辅音保护".takeIf { indexVectors <= 0 })
        return if (idle.isEmpty()) "可以正常使用，全部参数都起作用" else "可以正常使用，${idle.joinToString("、")}对它不起作用"
    }

    /** 用的人该知道的问题，一句一条；没有就是空的。结构参数在 [rows] 里，平时不摆出来。 */
    fun caveats(): List<String> =
        listOfNotNull("没有索引文件，导入时选上 .index 才有音色度可调".takeIf { indexVectors == 0 && indexNote == null }) + problems()

    /** 真出了问题的那几条。[index] 为 false：索引的事已经说过了。 */
    fun problems(index: Boolean = true): List<String> = listOfNotNull(
        indexNote?.takeIf { index && indexVectors == 0 }?.let { "索引文件没用上：$it" },
        "索引文件读不出来，删除后重新导入可以修复".takeIf { index && indexVectors < 0 },
        "训练时用的不是常见的特征模型，咬字可能不清楚".takeIf { recorded && embedder != null && !usesContentVec() },
    )

    /** 一眼要看到的几样：版本、采样率、有没有索引、能不能移调。 */
    fun facts(): List<String> = listOf(
        "RVC $version", rate(),
        if (indexVectors > 0) "有索引" else if (indexVectors < 0) "索引读不出来" else if (indexNote != null) "索引没用上" else "没有索引",
        if (pitched) "可以移调" else "不能移调",
    )

    fun rows(): List<Row> = buildList {
        add(Row("版本", "RVC $version", "$features 维特征"))
        add(Row("训练采样率", rate(), "变声时统一输出 48 kHz"))
        add(if (pitched) Row("音高", "有", "可以移调") else Row("音高", "没有", "语调由模型决定，不能移调"))
        add(Row("声码器", vocoder))
        if (recorded) {
            add(Row("说话人", if (speakers > 0) "$speakers 个" else "没写明", if (speakers == 1) null else "固定用第 1 个"))
            add(embedderRow())
        }
        add(indexRow())
    }

    fun indexRow(): Row = when {
        indexVectors > 0 -> Row("索引文件", String.format(Locale.ROOT, "%,d 条", indexVectors), "每条 $features 维")
        indexVectors == 0 && indexNote != null -> Row("索引文件", "没用上", indexNote)
        indexVectors == 0 -> Row("索引文件", "没有", "导入时选上 .index 才有音色度可调")
        else -> Row("索引文件", "读不出来", "删除后重新导入可以修复")
    }

    private fun rate(): String = "${sampleRate / 1000} kHz"

    private fun usesContentVec(): Boolean = embedder?.let { it.lowercase(Locale.ROOT).replace('-', '_') in contentVec } == true

    private fun embedderRow(): Row = when {
        embedder == null -> Row("特征模型", "没写明", "按 ContentVec 处理")
        usesContentVec() -> Row("特征模型", "ContentVec")
        else -> Row("特征模型", embedder, "不是 ContentVec 时，咬字可能不清楚")
    }

    companion object {
        /** manifest 里放体检记录的键；版本和采样率 manifest 本来就有。 */
        const val KEY = "traits"
        private const val MAX_NOTE = 120
        private val contentVec = setOf("contentvec", "contentvec_base", "hubert", "hubert_base")

        fun of(info: PthImport.Info): ModelPassport = ModelPassport(
            info.version, info.sr, pitched = info.f0 != 0, vocoder = info.vocoder, speakers = info.trained, embedder = info.embedder,
        )

        fun record(info: PthImport.Info, indexNote: String? = null): JSONObject = JSONObject().apply {
            put("f0", info.f0)
            put("vocoder", info.vocoder)
            put("speakers", info.trained)
            info.embedder?.let { put("embedder", it) }
            indexNote?.let { put("index_note", it.take(MAX_NOTE)) }
        }

        /** 从角色包的 manifest 里读（字段和引擎打开角色时读的一样）。旧格式的角色，或者版本、采样率写得不对的，返回 null。 */
        fun read(manifest: JSONObject, dir: File): ModelPassport? {
            if (manifest.optString("runtime") != "stream-qdq") return null
            val version = "v" + (manifest.opt("rvc_version") ?: manifest.opt("version") ?: 2).toString().removePrefix("v")
            val sampleRate = manifest.optInt("sr")
            if (TemplateFit.base(version, sampleRate) !in TemplateFit.templates) return null
            val traits = manifest.optJSONObject(KEY)
            val index = manifest.optString("index")
            return ModelPassport(
                version = version,
                sampleRate = sampleRate,
                pitched = traits == null || traits.optInt("f0", 1) != 0,
                vocoder = traits?.optString("vocoder").orEmpty().ifEmpty { PthTraits.STANDARD_VOCODER },
                speakers = traits?.optInt("speakers") ?: 0,
                embedder = traits?.optString("embedder").orEmpty().ifEmpty { null },
                indexVectors = if (index.isEmpty()) 0 else vectorsIn(dir, index),
                recorded = traits != null,
                indexNote = traits?.optString("index_note").orEmpty().ifEmpty { null },
            )
        }

        private fun vectorsIn(dir: File, index: String): Int = runCatching {
            FaissIvfIndex.vectorCount(ArchivePathSafety.resolveContained(dir, ArchivePathSafety.validateRelativePath(index)))
        }.getOrDefault(-1)
    }
}
