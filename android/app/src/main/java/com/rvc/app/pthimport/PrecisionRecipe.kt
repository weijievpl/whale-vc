/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import java.io.File
import java.io.OutputStream
import java.security.MessageDigest

/**
 * T-107 F1（Astra v0.9.6 规格 2.0「公共契约」）：生成器变体的身份契约，纯 JVM。
 *
 * - 基础图永远是现行 CPU QDQ（[Precision.QDQ]），角色包 `roles/<id>/` 的 `_stream_qdq.onnx` /
 *   `_stream_b50_qdq.onnx`、`runtime=stream-qdq` 与主 `files[]` 语义不变；
 * - 可选附图（离线混合 FP16、实时末级 19 层 FP32）另存在 `filesDir/voice_variants/<qdqSha256>/<recipeId>/`，
 *   缺失、损坏或不匹配时一律退回基础图，绝不让旧读者因多出 / 少了附图而拒绝整个角色；
 * - 所有键按值比较、档位排序，摘要一律完整 64 位十六进制，程序不比较前缀。
 */
enum class Precision {
    /** 现行 CPU QDQ 基础图（默认，永远可回退）。 */
    QDQ,
    /** 离线工坊专用混合 FP16（只允许 OFFLINE + ORT）。 */
    OFFLINE_MIX16,
    /** 实时末级 19 层 FP32 实验档。 */
    LIVE_TAIL19,
}

/**
 * 一张生成器图的配方身份。QDQ 基础图的模板随 APK 固定、导入缓存只在进程内，模板 / plan 摘要可留空；
 * 附图配方（F2 起）必须带完整的模板与 plan 摘要，否则拒绝。
 */
data class RecipeKey(
    val base: String,
    val frames: Int,
    val precision: Precision,
    val revision: Int,
    val templateSha256: String,
    val planSha256: String,
) {
    init {
        require(frames > 0) { "配方帧数必须为正：$frames" }
        require(revision >= 0) { "配方修订号不能为负：$revision" }
        require(base.isEmpty() || BASE.matches(base)) { "配方 base 非法：$base" }
        if (precision == Precision.QDQ) {
            require(templateSha256.isEmpty() || isSha256(templateSha256)) { "模板摘要须为完整 SHA-256" }
            require(planSha256.isEmpty() || isSha256(planSha256)) { "plan 摘要须为完整 SHA-256" }
        } else {
            require(BASE.matches(base)) { "附图配方必须指明 base" }
            require(isSha256(templateSha256) && isSha256(planSha256)) { "附图配方必须带完整的模板与 plan 摘要" }
        }
    }

    /** 附图目录名：`v2_40k_L35_offline_mix16_r1`。只由 base / 帧数 / 精度 / 修订号决定，摘要另在 variant.json 里逐字核对。 */
    val recipeId: String get() = "${base.ifEmpty { "any" }}_L${frames}_${precision.name.lowercase()}_r$revision"

    internal fun canonical(): String = Canonical.join(
        "recipe", base, frames.toString(), precision.name, revision.toString(), templateSha256, planSha256,
    )

    companion object {
        private val BASE = Regex("v[12]_(32|40|48)k")

        fun qdq(frames: Int, base: String = ""): RecipeKey = RecipeKey(base, frames, Precision.QDQ, 1, "", "")
    }
}

/** 一张已验收的生成器图（基础图或附图）。 */
data class GeneratorAsset(
    val graph: File,
    val graphSha256: String,
    /** 绑定的基础 QDQ 图完整摘要（附图按它归档；基础图自身时等于 [graphSha256]）。 */
    val qdqSha256: String,
    val key: RecipeKey,
    val emb: Int,
    val outputHz: Int,
    val hasPh0: Boolean,
) {
    init {
        require(isSha256(graphSha256) && isSha256(qdqSha256)) { "生成器摘要须为完整 SHA-256" }
        require(emb == 256 || emb == 768) { "特征维只能是 256 / 768：$emb" }
        require(outputHz in setOf(32_000, 40_000, 48_000)) { "输出采样率只能是 32k / 40k / 48k：$outputHz" }
    }
}

/**
 * 一次端上导入的完整身份：源 `.pth` 内容摘要（不是 URI / 显示名）、可选索引摘要、目标角色 ID、
 * 排序后的配方表、校准与导出器修订。同一 URI 换了权重 / 索引 / 档位 / 配方，键就不同，绝不复用。
 */
class BuildKey private constructor(
    val pthSha256: String,
    val indexSha256: String?,
    val roleId: String,
    val recipes: List<RecipeKey>,
    val calSha256: String?,
    val exporterRev: Int,
) {
    /** 稳定的规范串：有类型、固定键序、长度前缀，缺值显式编码。 */
    val canonical: String = Canonical.join(
        "build-v1", pthSha256, indexSha256 ?: Canonical.NONE, roleId,
        recipes.size.toString(), *recipes.map { it.canonical() }.toTypedArray(),
        calSha256 ?: Canonical.NONE, exporterRev.toString(),
    )

    override fun equals(other: Any?): Boolean = other is BuildKey && other.canonical == canonical
    override fun hashCode(): Int = canonical.hashCode()
    override fun toString(): String = "BuildKey(${pthSha256.take(12)}…, role=$roleId, recipes=${recipes.map { it.recipeId }})"

    companion object {
        /** 导出器修订：转换逻辑改变（影响产物字节）时递增，进程内缓存随之失效。 */
        const val EXPORTER_REV = 1

        fun of(
            pthSha256: String,
            indexSha256: String?,
            roleId: String,
            recipes: Collection<RecipeKey>,
            calSha256: String? = null,
            exporterRev: Int = EXPORTER_REV,
        ): BuildKey {
            require(isSha256(pthSha256)) { ".pth 摘要须为完整 SHA-256" }
            require(indexSha256 == null || isSha256(indexSha256)) { "索引摘要须为完整 SHA-256" }
            require(calSha256 == null || isSha256(calSha256)) { "校准摘要须为完整 SHA-256" }
            require(roleId.isNotBlank()) { "角色 ID 不能为空" }
            require(recipes.isNotEmpty()) { "至少要有一个配方" }
            val sorted = recipes.distinct().sortedWith(compareBy({ it.frames }, { it.precision.ordinal }, { it.base }, { it.revision }))
            return BuildKey(pthSha256, indexSha256, roleId, sorted, calSha256, exporterRev)
        }
    }
}

internal fun isSha256(s: String): Boolean = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }

/** 长度前缀的规范串：`<utf8 字节数>:<值>` 逐项拼接，任何值（含分隔符）都不会串位。 */
internal object Canonical {
    const val NONE = "\u0000none"

    fun join(vararg fields: String): String = buildString {
        for (f in fields) {
            append(f.toByteArray(Charsets.UTF_8).size).append(':').append(f).append(';')
        }
    }
}

/** 边写边算 SHA-256：输入只读一遍，落盘与摘要同步完成。 */
internal class Sha256OutputStream(private val out: OutputStream) : OutputStream() {
    private val md = MessageDigest.getInstance("SHA-256")
    var bytes: Long = 0
        private set

    override fun write(b: Int) {
        out.write(b); md.update(b.toByte()); bytes++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len); md.update(b, off, len); bytes += len
    }

    override fun flush() = out.flush()
    override fun close() = out.close()

    fun hex(): String = md.digest().joinToString("") { "%02x".format(it) }
}

internal fun sha256Of(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}
