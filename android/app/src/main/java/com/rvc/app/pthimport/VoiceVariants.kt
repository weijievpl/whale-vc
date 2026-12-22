/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import org.json.JSONObject

/**
 * T-107 F1：可选生成器附图的私有存储（纯 JVM，可单测）。
 *
 * 布局：`filesDir/voice_variants/<基础 QDQ 完整摘要>/<recipeId>/{graph.onnx, variant.json}`。
 * - 发布：在同卷 `.tmp-*` 目录写好图与 variant.json，逐项验收后一次原子改名；中断只留下自己的临时目录。
 * - 读取：variant.json 的配方身份、摘要、维度、输出率与相位接口必须与请求逐字一致，图文件摘要重算核对；
 *   任何不符返回 null，调用方退回基础图（角色本身照常可用）。
 * - 回收：按基础图摘要引用——没有任何已安装角色再引用的基础图，其附图整目录回收；在用的绝不删。
 *
 * 角色包 `roles/<id>/` 完全不受影响：附图丢失、损坏或从未生成时，旧读者与新读者都照常打开原角色。
 */
object VoiceVariants {
    const val DIR_NAME = "voice_variants"
    const val GRAPH_NAME = "graph.onnx"
    const val META_NAME = "variant.json"
    const val SCHEMA = 1
    private const val TMP_PREFIX = ".tmp-"
    private const val MAX_META_BYTES = 16 * 1024

    fun root(filesDir: File): File = File(filesDir, DIR_NAME)

    /** 为一次发布开同卷临时目录（调用方把候选图写进 `<tmp>/graph.onnx` 再调 [publish]）。 */
    fun newStaging(root: File): File {
        require(root.mkdirs() || root.isDirectory) { "无法创建附图目录" }
        return Files.createTempDirectory(root.toPath(), TMP_PREFIX).toFile()
    }

    /** 本进程正在写的临时目录名：扫描角色时的 [recover] 不得把它们当成中断残留删掉。 */
    private val busy = HashSet<String>()

    /** 开一个临时目录给 [block] 用；结束后（发布成功、失败或取消）清掉剩下的，绝不留半成品。 */
    fun <T> withStaging(root: File, block: (File) -> T): T {
        val staging = synchronized(this) { newStaging(root).also { busy += it.name } }
        try {
            return block(staging)
        } finally {
            synchronized(this) {
                busy -= staging.name
                if (staging.exists()) staging.deleteRecursively()
            }
        }
    }

    /**
     * 验收并原子发布：图必须在 [root] 下的临时目录里、非空、摘要与 [asset] 一致；同一配方已有合格附图时直接复用。
     * 失败只清本次的临时目录。返回指向已发布图的资产。
     */
    @Synchronized
    fun publish(root: File, asset: GeneratorAsset): GeneratorAsset {
        require(asset.key.precision != Precision.QDQ) { "基础 QDQ 图不进附图目录" }
        val staging = asset.graph.parentFile ?: error("附图没有父目录")
        try {
            require(staging.canonicalFile.parentFile == root.canonicalFile && staging.name.startsWith(TMP_PREFIX)) { "附图必须先写进附图目录下的临时目录" }
            require(asset.graph.name == GRAPH_NAME && asset.graph.isFile && asset.graph.length() > 0) { "附图文件无效" }
            require(sha256Of(asset.graph) == asset.graphSha256) { "附图摘要不符" }
            resolve(root, asset.qdqSha256, asset.key, asset.emb, asset.outputHz, asset.hasPh0)?.let { existing ->
                staging.deleteRecursively()
                return existing
            }
            File(staging, META_NAME).writeText(encode(asset).toString())
            val parent = File(root, asset.qdqSha256).also { require(it.mkdirs() || it.isDirectory) { "无法创建附图目录" } }
            val dest = File(parent, asset.key.recipeId)
            if (dest.exists()) dest.deleteRecursively() // 不合格的旧附图（上面 resolve 未通过）
            Files.move(staging.toPath(), dest.toPath(), ATOMIC_MOVE)
            return asset.copy(graph = File(dest, GRAPH_NAME))
        } catch (e: Exception) {
            if (staging.exists() && staging.name.startsWith(TMP_PREFIX)) staging.deleteRecursively()
            throw e
        }
    }

    /** 读取并逐项核对一张附图；任何不符返回 null（调用方退基础图）。 */
    fun resolve(root: File, qdqSha256: String, key: RecipeKey, emb: Int, outputHz: Int, hasPh0: Boolean): GeneratorAsset? {
        if (!isSha256(qdqSha256)) return null
        val dir = File(File(root, qdqSha256), key.recipeId)
        val graph = File(dir, GRAPH_NAME)
        val meta = File(dir, META_NAME)
        if (!graph.isFile || graph.length() <= 0 || !meta.isFile || meta.length() > MAX_META_BYTES) return null
        val asset = runCatching { decode(JSONObject(meta.readText()), graph) }.getOrNull() ?: return null
        if (asset.qdqSha256 != qdqSha256 || asset.key != key) return null
        if (asset.emb != emb || asset.outputHz != outputHz || asset.hasPh0 != hasPh0) return null
        if (sha256Of(graph) != asset.graphSha256) return null
        return asset
    }

    /** 启动 / 扫描时调用：清掉中断留下的临时目录与缺图、缺元数据的残缺附图。 */
    @Synchronized
    fun recover(root: File) {
        val entries = root.listFiles() ?: return
        for (f in entries) {
            if (f.name.startsWith(TMP_PREFIX)) {
                if (f.name !in busy) runCatching { f.deleteRecursively() }
                continue
            }
            if (!f.isDirectory || !isSha256(f.name)) continue
            for (variant in f.listFiles().orEmpty()) {
                val ok = variant.isDirectory && File(variant, GRAPH_NAME).let { it.isFile && it.length() > 0 } && File(variant, META_NAME).isFile
                if (!ok) runCatching { variant.deleteRecursively() }
            }
            if (f.list()?.isEmpty() == true) runCatching { f.delete() }
        }
    }

    /** 按引用回收：只删没有任何已安装角色引用的基础图摘要下的附图。 */
    @Synchronized
    fun pruneUnreferenced(root: File, liveQdqSha256: Set<String>): Int {
        var removed = 0
        for (f in root.listFiles().orEmpty()) {
            if (f.isDirectory && isSha256(f.name) && f.name !in liveQdqSha256) {
                if (runCatching { f.deleteRecursively() }.getOrDefault(false)) removed++
            }
        }
        return removed
    }

    internal fun encode(a: GeneratorAsset): JSONObject = JSONObject().apply {
        put("schema", SCHEMA)
        put("graph", GRAPH_NAME)
        put("graph_sha256", a.graphSha256)
        put("qdq_sha256", a.qdqSha256)
        put("recipe", JSONObject().apply {
            put("base", a.key.base)
            put("frames", a.key.frames)
            put("precision", a.key.precision.name)
            put("revision", a.key.revision)
            put("template_sha256", a.key.templateSha256)
            put("plan_sha256", a.key.planSha256)
        })
        put("emb", a.emb)
        put("output_hz", a.outputHz)
        put("has_ph0", a.hasPh0)
    }

    /** 严格解码：schema、字段类型与取值都必须合法，未知精度 / 新 schema 一律拒绝（旧读者不误吃新配方）。 */
    internal fun decode(o: JSONObject, graph: File): GeneratorAsset? {
        if (o.optInt("schema", -1) != SCHEMA || o.optString("graph") != GRAPH_NAME) return null
        val r = o.optJSONObject("recipe") ?: return null
        val precision = Precision.entries.firstOrNull { it.name == r.optString("precision") } ?: return null
        val key = runCatching {
            RecipeKey(
                base = r.getString("base"), frames = r.getInt("frames"), precision = precision,
                revision = r.getInt("revision"), templateSha256 = r.getString("template_sha256"), planSha256 = r.getString("plan_sha256"),
            )
        }.getOrNull() ?: return null
        if (!o.has("has_ph0") || !o.has("emb") || !o.has("output_hz")) return null
        return runCatching {
            GeneratorAsset(
                graph = graph, graphSha256 = o.getString("graph_sha256"), qdqSha256 = o.getString("qdq_sha256"),
                key = key, emb = o.getInt("emb"), outputHz = o.getInt("output_hz"), hasPh0 = o.getBoolean("has_ph0"),
            )
        }.getOrNull()
    }
}
