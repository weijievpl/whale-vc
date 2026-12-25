/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.pthimport.PthConvert
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONObject

/**
 * 内置音色 ↔ 本地角色的归属关联（纯 JVM，可单测）。
 *
 * 真机事故：内置下载走 [PthConvert.runFiles]，角色 ID 由**显示名**生成（`猫白灵`、`Rio_男声中音`），
 * 而音色库拿**目录 ID**（`maobailing`、`rio`）去找已安装角色，永远对不上：已下载仍显示下载图标、
 * 标签没写上（我的模型里显示「本机导入」，机架页成了「通用模型」）。
 *
 * 现在安装时在角色目录写一份 [FILE_NAME]（`source=builtin` + `catalogId` + 名称 / 许可 / 标签 / 参考基频），
 * 音色库按它判定「已安装」；老用户已装的同名内置角色由 [match] 做一次安全匹配，再由调用方回填这份文件。
 *
 * 旧版还在这份文件里记过封面地址（`coverUrl`），现在音色不配图，读到了也不管它。
 */
object BuiltinVoiceLink {
    const val FILE_NAME = "builtin_voice.json"
    const val SOURCE_BUILTIN = "builtin"
    const val MAX_BYTES = 16 * 1024

    data class Identity(
        val catalogId: String,
        val name: String,
        val license: String,
        val tags: List<String>,
        val refF0Hz: Float?,
    )

    /** 本地角色在匹配时需要的三样信息。 */
    data class RoleRef(
        val modelId: String,
        /** 角色目录里 [FILE_NAME] 记录的目录 ID；没有这份文件为 null。 */
        val linkedCatalogId: String?,
        /** 端上直导（stream-qdq）角色；内置下载只会产生这种角色。 */
        val pthImported: Boolean,
    )

    /** [legacy] 为 true：旧版按显示名安装、还没有关联文件，调用方应回填。 */
    data class Match(val roleId: String, val legacy: Boolean)

    fun identityOf(entry: UniversalVoiceCatalog.UniversalVoiceEntry): Identity =
        Identity(entry.id, entry.name, entry.license, entry.tags, entry.refF0Hz)

    /** 旧版内置安装时生成的角色 ID（与 [PthConvert.runFiles] 同一规则）。 */
    fun legacyRoleId(entryName: String): String = PthConvert.cleanVoiceId(entryName)

    /**
     * 目录条目 ID → 已安装角色。优先级：关联文件 > 角色 ID 恰好等于目录 ID > 旧版同名安全匹配。
     * 旧版匹配要求：角色 ID 与显示名生成规则完全一致、是端上直导角色、且没有关联到别的目录条目。
     * 每个角色最多认领一个条目，目录里重名时先到先得，绝不一个角色亮两张卡。
     */
    fun match(entries: List<Pair<String, String>>, roles: List<RoleRef>): Map<String, Match> {
        val out = LinkedHashMap<String, Match>()
        val claimed = HashSet<String>()
        fun claim(entryId: String, role: RoleRef?, legacy: Boolean) {
            if (role == null || entryId in out || role.modelId in claimed) return
            out[entryId] = Match(role.modelId, legacy)
            claimed += role.modelId
        }
        for ((id, _) in entries) claim(id, roles.firstOrNull { it.linkedCatalogId == id }, legacy = false)
        for ((id, _) in entries) claim(id, roles.firstOrNull { it.modelId == id && (it.linkedCatalogId == null || it.linkedCatalogId == id) }, legacy = false)
        for ((id, name) in entries) {
            val legacyId = runCatching { legacyRoleId(name) }.getOrNull() ?: continue
            claim(id, roles.firstOrNull { it.modelId == legacyId && it.linkedCatalogId == null && it.pthImported }, legacy = true)
        }
        return out
    }

    fun encode(identity: Identity): String = JSONObject()
        .put("source", SOURCE_BUILTIN)
        .put("catalogId", identity.catalogId)
        .put("name", identity.name)
        .put("license", identity.license)
        .put("tags", JSONArray(identity.tags))
        .apply { identity.refF0Hz?.let { put("refF0Hz", it.toDouble()) } }
        .toString()

    fun decode(text: String): Identity? = runCatching {
        val json = JSONObject(text)
        if (json.optString("source") != SOURCE_BUILTIN) return null
        val catalogId = json.optString("catalogId").takeIf { it.isNotBlank() } ?: return null
        val rawTags = json.optJSONArray("tags")
        val tags = buildList { if (rawTags != null) for (i in 0 until rawTags.length()) (rawTags.opt(i) as? String)?.let(::add) }
        val ref = json.optDouble("refF0Hz", Double.NaN).toFloat().takeIf { it.isFinite() }
        Identity(catalogId, json.optString("name"), json.optString("license"), tags, ref)
    }.getOrNull()

    fun read(roleDir: File): Identity? {
        val file = File(roleDir, FILE_NAME)
        if (!file.isFile || file.length() > MAX_BYTES) return null
        return runCatching { decode(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    /** 原子写入（先写临时文件再改名）；角色目录不存在时抛错，由调用方吞掉，绝不阻断安装。 */
    fun write(roleDir: File, identity: Identity) {
        require(roleDir.isDirectory) { "角色目录不存在" }
        val bytes = encode(identity).toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BYTES) { "$FILE_NAME 超过 16 KiB" }
        val dest = File(roleDir, FILE_NAME)
        val tmp = File(roleDir, ".$FILE_NAME.tmp")
        try {
            tmp.writeBytes(bytes)
            try {
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            tmp.delete()
        }
    }
}
