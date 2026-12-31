/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.audio.ReferenceBlocked
import com.rvc.app.audio.ReferenceProbe
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.json.JSONArray
import org.json.JSONObject

/**
 * T-219：一个音色的参考音高是多少、哪里来的、信不信得过。
 *
 * 存在音色自己目录里的 `role_meta.json`（和模型库那份标签总表同名，不是一个文件）。所有写入都走这里：一把进程锁、
 * 只改自己管的几项、不认识的字段原样留着；先写到旁边、落盘、读回来对过，才一步换过去。写不成，原来那份还在。
 *
 * 老版本只认 `refF0Hz`：没有把握的数绝不写到那里，只记在 `referenceV2.review` 里等用户看。
 */
internal object RoleReferenceStore {
    /** 从高到低排：上面的不会被下面的自动盖掉。 */
    enum class Source(val id: String, val title: String) {
        /** 用户自己导入的参考音。 */
        MATERIAL("material", "参考素材"),

        /** 升级前就有、说不清哪里来的：照用，也不自动盖掉。 */
        KEPT("kept", "已有参考"),

        /** 跟着内置音色目录来的。 */
        CATALOG("catalog", "目录标注"),

        /** 手机自己测的。 */
        MEASURED("measured", "自动估计"),

        /** 用户点的「目标音高」。 */
        TARGET("target", "手选目标"),
        NONE("none", "待补参考"),
        ;

        companion object {
            fun byId(id: String?): Source? = entries.firstOrNull { it.id == id }
        }
    }

    enum class Confidence { HIGH, REVIEW, NONE }

    /** 自己测了一遍的结果。[hz] = 0 是没测出来，[why] 是原因。 */
    data class Probe(
        val hz: Float,
        val confidence: Confidence,
        /** 测的是哪个模型：基础生成器的摘要。 */
        val digest: String,
        val probeRev: Int,
        val estimatorRev: Int,
        val validWindows: Int,
        /** 两组元音差几个半音。 */
        val spreadSt: Float,
        val why: String? = null,
        val speakerSlot: Int = 0,
    )

    data class Reference(
        /** 0 = 还没有。 */
        val hz: Float = 0f,
        val source: Source = Source.NONE,
        /** 用户亲口认过的估计：和自己导入的一样，不再自动换。 */
        val confirmed: Boolean = false,
        /** 给哪个模型定的；null = 老版本写的，没有记。 */
        val digest: String? = null,
        val revision: Long = 0L,
        /** 最近一次测的结果，用没用上都留着。 */
        val probe: Probe? = null,
    ) {
        val known: Boolean get() = hz in HZ

        /** 这个数是不是给现在这个模型定的。[weights] 空 = 清单里没有摘要，认不出来就不拦。 */
        fun fits(weights: Set<String>): Boolean = digest == null || weights.isEmpty() || digest in weights

        /** 能不能拿来用。 */
        fun usable(weights: Set<String>): Float? = hz.takeIf { known && fits(weights) }

        /** 要不要自动去测：现在没有能用的，也没用同一种办法测过这个模型。 */
        fun wantsProbe(digest: String, weights: Set<String>): Boolean = usable(weights) == null &&
            probe?.let { it.digest == digest && it.probeRev == ReferenceProbe.PROBE_REV && it.estimatorRev == ReferenceProbe.METER_REV } != true

        /** 只有用户能换。 */
        val held: Boolean get() = known && (source == Source.MATERIAL || source == Source.KEPT || confirmed)
    }

    /** 有效的参考音高，Hz。 */
    val HZ = 70f..500f

    const val FILE = "role_meta.json"

    /** 读坏了的原样挪到这里，不丢。 */
    const val DAMAGED = "role_meta.json.bad"
    private const val V2 = "referenceV2"
    private const val VERSION = 1

    private val lock = Any()

    /** 没有、读不懂都返回空的。 */
    fun read(roleDir: File): Reference = runCatching { of(load(File(roleDir, FILE)) ?: return Reference()) }.getOrDefault(Reference())

    /** 用户导入了参考音：频谱也一起换。 */
    fun saveMaterial(roleDir: File, profile: RoleReferenceProfiler.Profile, digest: String?): Boolean {
        require(profile.spectralBands5.size == 5 && profile.spectralBands5.all { it.isFinite() })
        return change(roleDir) { json, now ->
            put(json, profile.refF0Hz, profile.sourceLabel, profile.updatedAt, profile.spectralBands5)
            now.copy(hz = profile.refF0Hz, source = Source.MATERIAL, confirmed = false, digest = digest)
        }
    }

    /** 目录里标着的，或者用户点的目标。[weights] 是现在这个音色的几档模型，主的在前。盖不过更可信的，返回 false。 */
    fun saveHint(roleDir: File, hz: Float, source: Source, label: String, weights: List<String>): Boolean {
        require(source == Source.CATALOG || source == Source.TARGET)
        require(roleDir.isDirectory && hz.isFinite() && hz in HZ)
        return change(roleDir) { json, now ->
            if (!yields(now, source, weights.toSet())) return@change null
            put(json, hz, label, System.currentTimeMillis(), null)
            now.copy(hz = hz, source = source, confirmed = false, digest = weights.firstOrNull())
        }
    }

    /**
     * 测完了。结果总要记一笔，免得下次又测；只有 [adopt] 开着、把握大、又没有更可信的，才拿来用。
     * [seen] = 开始测的时候是第几版，中间有人改过就不用；音色目录没了、模型换了（[weights] 是现在的）一概不写，返回 false。
     * 原来那份读不懂、不能动它，就抛 [ReferenceBlocked] 说清楚。
     */
    fun saveProbe(roleDir: File, probe: Probe, adopt: Boolean, seen: Long, weights: () -> Set<String>): Boolean {
        var stale = false
        val saved = change(roleDir, repair = false) { json, now ->
            val current = weights()
            if (probe.digest !in current) {
                stale = true
                return@change null
            }
            val take = adopt && probe.confidence == Confidence.HIGH && now.revision == seen && yields(now, Source.MEASURED, current)
            if (!take) return@change now.copy(probe = probe)
            put(json, probe.hz, Source.MEASURED.title, System.currentTimeMillis(), null)
            now.copy(hz = probe.hz, source = Source.MEASURED, confirmed = false, digest = probe.digest, probe = probe)
        }
        if (saved || stale) return saved
        throw ReferenceBlocked(
            if (load(File(roleDir, FILE)) == null) "参考音高的记录坏了，测出来也存不下；导入一次参考音就会重建" else "参考音高是更新的版本写的，先升级鲸变",
        )
    }

    /** 用户看过，说就用测出来的这个。什么来源都换得掉。 */
    fun confirmProbe(roleDir: File, weights: Set<String>): Boolean = change(roleDir) { json, now ->
        val probe = now.probe?.takeIf { it.hz in HZ && it.digest in weights } ?: return@change null
        put(json, probe.hz, Source.MEASURED.title, System.currentTimeMillis(), null)
        now.copy(hz = probe.hz, source = Source.MEASURED, confirmed = true, digest = probe.digest)
    }

    /** [by] 能不能换掉现在这个。现在这个要是给别的模型定的（现在的几档 [weights] 里都没有它），谁来都能换。 */
    private fun yields(now: Reference, by: Source, weights: Set<String>): Boolean =
        !now.known || !now.fits(weights) || !now.held && by.ordinal <= now.source.ordinal

    private fun put(json: JSONObject, hz: Float, label: String, at: Long, bands: List<Float>?) {
        json.put("refF0Hz", hz.toDouble()).put("sourceLabel", label.take(512)).put("updatedAt", at)
        when {
            bands != null -> json.put(BANDS, JSONArray().apply { bands.forEach { put(it.toDouble()) } }).put(BANDS_VALID, true)
            // 没有频谱：老版本要求有五个数，写 0，另外标明不能当真。
            json.optJSONArray(BANDS)?.length() != 5 -> json.put(BANDS, JSONArray().apply { repeat(5) { put(0.0) } }).put(BANDS_VALID, false)
        }
    }

    /**
     * 唯一的写入口。[edit] 改顶层的几项，返回新的 [Reference]；返回 null = 不改。
     * 原来那份读坏了：[repair] 时先挪开再写新的，否则不动它。更新的版本写的，一律不动。
     */
    private fun change(roleDir: File, repair: Boolean = true, edit: (JSONObject, Reference) -> Reference?): Boolean = synchronized(lock) {
        require(roleDir.isDirectory) { "当前角色目录不可用" }
        val file = File(roleDir, FILE)
        val read = load(file)
        val damaged = read == null && file.exists()
        if (damaged && !repair) return false
        val json = read ?: JSONObject()
        if ((json.optJSONObject(V2)?.optInt("version", VERSION) ?: VERSION) > VERSION) return false
        val now = of(json)
        val next = edit(json, now) ?: return false
        json.put(V2, write(json.optJSONObject(V2) ?: JSONObject(), next.copy(revision = now.revision + 1)))
        // 老版本读不到顶层的数会整份不认。
        if (!json.has("refF0Hz")) put(json, 0f, "", System.currentTimeMillis(), null)
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= RoleReferenceProfiler.MAX_META_BYTES) { "role_meta.json 超过 16 KiB" }
        val part = File(roleDir, ".role_meta-${System.nanoTime()}.tmp")
        try {
            FileOutputStream(part).use {
                it.write(bytes)
                it.fd.sync()
            }
            check(part.readBytes().contentEquals(bytes)) { "没能写进手机" }
            if (damaged) Files.move(file.toPath(), File(roleDir, DAMAGED).toPath(), REPLACE_EXISTING)
            Files.move(part.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            part.delete()
        }
        true
    }

    private fun load(file: File): JSONObject? =
        if (!file.isFile || file.length() > RoleReferenceProfiler.MAX_META_BYTES) null
        else runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()

    private fun of(json: JSONObject): Reference {
        val hz = json.optDouble("refF0Hz", 0.0).toFloat().takeIf { it in HZ } ?: 0f
        val label = json.optString("sourceLabel")
        val v2 = json.optJSONObject(V2)
        val source = when {
            hz == 0f -> Source.NONE
            v2 != null -> Source.byId(v2.optString("source")) ?: Source.KEPT
            label == RoleReferenceProfiler.TARGET_ESTIMATE_LABEL -> Source.TARGET
            label == RoleReferenceProfiler.CATALOG_LABEL -> Source.CATALOG
            else -> Source.KEPT
        }
        return Reference(
            hz, source, v2?.optBoolean("confirmed") == true, v2?.optString("modelDigest")?.takeIf { it.isNotEmpty() },
            v2?.optLong("revision") ?: 0L, v2?.optJSONObject("review")?.let(::probe),
        )
    }

    private fun probe(o: JSONObject): Probe? {
        val hz = o.optDouble("hz", 0.0).toFloat()
        return Probe(
            hz.takeIf { it in HZ } ?: 0f, Confidence.entries.firstOrNull { it.name == o.optString("confidence") } ?: return null,
            o.optString("modelDigest").takeIf { it.isNotEmpty() } ?: return null, o.optInt("probeRev"), o.optInt("estimatorRev"),
            o.optInt("validWindows"), o.optDouble("spreadSt", 0.0).toFloat(), o.optString("why").takeIf { it.isNotEmpty() }, o.optInt("speakerSlot"),
        )
    }

    private fun write(o: JSONObject, r: Reference): JSONObject {
        val measured = r.probe?.takeIf { r.source == Source.MEASURED }
        o.put("version", VERSION).put("source", r.source.id).put("confirmed", r.confirmed).put("modelDigest", r.digest.orEmpty())
            .put("revision", r.revision)
            .put("confidence", (if (r.known) Confidence.HIGH else Confidence.NONE).name)
        fields(o, measured)
        r.probe?.let { p ->
            o.put("review", fields(JSONObject(), p).put("hz", p.hz.toDouble()).put("confidence", p.confidence.name).put("modelDigest", p.digest).put("why", p.why.orEmpty()))
        }
        return o
    }

    private fun fields(o: JSONObject, p: Probe?): JSONObject = o
        .put("speakerSlot", p?.speakerSlot ?: 0).put("probeRev", p?.probeRev ?: 0).put("estimatorRev", p?.estimatorRev ?: 0)
        .put("validWindows", p?.validWindows ?: 0).put("spreadSt", (p?.spreadSt ?: 0f).toDouble())

    private const val BANDS = "spectralBands5"
    private const val BANDS_VALID = "bandsValid"
}
