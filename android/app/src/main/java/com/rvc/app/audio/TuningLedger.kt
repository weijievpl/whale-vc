/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import android.content.SharedPreferences
import com.rvc.app.EchidnaRack
import com.rvc.app.VoiceParamText
import com.rvc.app.nativeengine.VoiceParamDefaults
import com.rvc.app.rack.RackCodec
import com.rvc.app.rack.RackVoice
import com.rvc.app.rack.withMicOf
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** 换整套的时候机架怎么办。 */
internal sealed interface RackMove {
    /** 不动它。 */
    data object Keep : RackMove

    /** 不要自己的那份了，跟着默认走。 */
    data object Follow : RackMove

    /** 换上 [rack]。[before] = 之后再点「去闷」关掉时回到哪一份。 */
    data class Wear(val rack: EchidnaRack.Params, val before: EchidnaRack.Params? = null) : RackMove
}

/**
 * 一个音色身上套着的一整套。[base] 是套之前的样子，[worn] 是套上那一刻的样子。
 * 现在还和 [worn] 一样的那几项归这一套管，撤的时候回到 [base]；后来亲手动过的归用户，撤的时候不碰。
 */
internal data class TuningWorn(
    /** 谁套的：哪一档，或者哪个配方。 */
    val by: String,
    /** 给哪个模型套的，见 [RackVoice.weights]。 */
    val weights: Set<String>,
    val revision: Long,
    val base: Tuning,
    /** 套之前机架是不是它自己的一份；不是的话撤完跟着默认走。 */
    val baseOwnRack: Boolean,
    val worn: Tuning,
    /** false = 用户没让机架记住，这一套也只用到关掉应用。 */
    val lasting: Boolean = true,
) {
    /** 现在是 [now] 的话，撤掉以后该是什么样。 */
    fun without(now: Tuning, ownRack: Boolean): Bare {
        val voice = close(now.formant, worn.formant) && now.formantExact == worn.formantExact
        val rack = holdsRack(now)
        return Bare(
            Tuning(
                pitch = if (now.pitch == worn.pitch) base.pitch else now.pitch,
                index = if (close(now.index, worn.index)) base.index else now.index,
                protect = if (close(now.protect, worn.protect)) base.protect else now.protect,
                rms = if (close(now.rms, worn.rms)) base.rms else now.rms,
                formant = if (voice) base.formant else now.formant,
                rack = if (rack) base.rack.withMicOf(now.rack) else now.rack,
                formantExact = if (voice) base.formantExact else now.formantExact,
                vitality = if (now.vitality == worn.vitality) base.vitality else now.vitality,
            ),
            ownRack = if (rack) baseOwnRack else ownRack,
            rackMoved = rack,
        )
    }

    /** 机架还是套上时的那台。麦克风那一头跟着房间走，不算。 */
    fun holdsRack(now: Tuning): Boolean = now.rack.withMicOf(worn.rack) == worn.rack.split()

    data class Bare(val tuning: Tuning, val ownRack: Boolean, val rackMoved: Boolean) {
        val move: RackMove get() = when {
            !rackMoved -> RackMove.Keep
            ownRack -> RackMove.Wear(tuning.rack)
            else -> RackMove.Follow
        }
    }

    companion object {
        /** 滑杆最细是一百分之一，差不到半格就是同一个数。 */
        fun close(a: Float, b: Float): Boolean = abs(a - b) < 0.005f
    }
}

/**
 * T-217：按音色记着的整套参数事务（只在主线程上用）。
 *
 * 共振峰、它的补偿方式、活力强度和「套着哪一套」写在同一次偏好提交里，要么都在，要么都不在。
 * 机架存在另一个文件里，所以先在这次提交里记一笔「机架该换成什么」，那个文件真的存上了才划掉；
 * 写到一半被杀，下次打开这个音色时照这一笔补上。
 */
internal class TuningLedger(private val prefs: SharedPreferences) {
    /** 共振峰、补偿方式、活力。 */
    data class Kept(val formant: Float, val exact: Boolean, val vitality: Int)

    private val seen = HashMap<String, TuningWorn?>()

    /** 只用到关掉应用的那几项，按音色放在内存里。 */
    private val aside = HashMap<String, Kept>()

    /** 这次开着应用时记下的「机架该换成什么」，各自是第几笔。 */
    private val owed = HashMap<String, Long>()

    /** 上一次写出去的那一套，拖滑杆时不必反复编码。 */
    private var written: Pair<TuningWorn, String>? = null

    /** 最近一笔的号，只增不减。 */
    var revision = prefs.getLong(REVISION, 0L)
        private set

    fun worn(id: String): TuningWorn? {
        // 撤掉了记成 null，那也是答案，不能再去偏好里翻出旧的。
        if (id !in seen) seen[id] = decode(prefs.getString(key(id, WORN), null))
        return seen[id]
    }

    /** 记下新的一套；下一次 [save] 和参数一起落盘。 */
    fun put(id: String, by: String, voice: RackVoice, base: TuningWorn.Bare, worn: Tuning, lasting: Boolean): TuningWorn =
        TuningWorn(by, voice.weights.orEmpty(), ++revision, base.tuning, base.ownRack, worn, lasting).also { seen[id] = it }

    fun drop(id: String) {
        if (worn(id)?.lasting == false) aside.remove(id)
        seen[id] = null
        revision++
    }

    /**
     * 把 [id] 现在的样子写进 [edit]。只这次有效的一套不落盘，它没管的那几项照存。
     * [rack] 只传要存进手机的那种；只用到关掉应用的机架不欠账。
     */
    fun save(edit: SharedPreferences.Editor, id: String, now: Tuning, rack: RackMove = RackMove.Keep) {
        val worn = worn(id)
        val kept = Kept(now.formant, now.formantExact, now.vitality ?: 0)
        if (worn?.lasting == false) {
            aside[id] = kept
            if (!TuningWorn.close(now.formant, worn.worn.formant)) saveFormant(edit, id, kept)
            return
        }
        aside.remove(id)
        saveFormant(edit, id, kept)
        edit.putInt(key(id, VoiceParamText.VITALITY_KEY), kept.vitality)
        if (worn == null) edit.remove(key(id, WORN)) else edit.putString(key(id, WORN), text(worn))
        edit.putLong(REVISION, revision)
        if (rack == RackMove.Keep) return
        owed[id] = revision
        edit.putString(key(id, RACK_DUE), if (rack is RackMove.Wear) RackCodec.encode(rack.rack) else FOLLOW)
    }

    private fun saveFormant(edit: SharedPreferences.Editor, id: String, kept: Kept) {
        edit.putString(key(id, VoiceParamText.FORMANT_KEY), VoiceParamText.formant(kept.formant))
        edit.putBoolean(key(id, VoiceParamText.FORMANT_EXACT_KEY), kept.exact)
    }

    /**
     * [id] 该是什么样。[weights] 是现在这个模型的摘要（null = 列表还没读出来，先照存着的来）：
     * 同一个名字换了模型，原来套着的那一套作废，它管的几项回到套之前。
     */
    fun load(id: String, weights: Set<String>?): Kept {
        val worn = worn(id)
        var kept = aside[id] ?: Kept(
            VoiceParamText.parse(prefs.getString(key(id, VoiceParamText.FORMANT_KEY), null), VoiceParamDefaults.FORMANT),
            prefs.getBoolean(key(id, VoiceParamText.FORMANT_EXACT_KEY), false),
            prefs.getInt(key(id, VoiceParamText.VITALITY_KEY), 0).coerceIn(0, VitalityCurve.FULL),
        )
        if (worn == null || weights == null || worn.weights == weights || worn.weights.any { it in weights }) return kept
        if (TuningWorn.close(kept.formant, worn.worn.formant)) kept = kept.copy(formant = worn.base.formant, exact = worn.base.formantExact)
        kept = kept.copy(vitality = worn.base.vitality ?: 0)
        drop(id)
        aside.remove(id)
        prefs.edit().also {
            saveFormant(it, id, kept)
            it.putInt(key(id, VoiceParamText.VITALITY_KEY), kept.vitality)
            it.remove(key(id, WORN)).remove(key(id, RACK_DUE))
        }.apply()
        return kept
    }

    /** 上次开着应用时没来得及存上的机架；没有返回 null。每个音色只给一次，存上了由 [landed] 划掉。 */
    fun unfinished(id: String): RackMove? {
        if (id in owed) return null
        val due = prefs.getString(key(id, RACK_DUE), null) ?: return null
        owed[id] = revision
        if (due == FOLLOW) return RackMove.Follow
        val rack = RackCodec.decode(due)
        if (rack == null) {
            paid(listOf(id))
            return null
        }
        return RackMove.Wear(rack, worn(id)?.takeIf { it.baseOwnRack }?.base?.rack)
    }

    /** 机架那个文件存上了，到第 [upTo] 笔为止的都算数。 */
    fun landed(upTo: Long) = paid(owed.filterValues { it <= upTo }.keys.toList())

    private fun paid(ids: List<String>) {
        if (ids.isEmpty()) return
        prefs.edit().also { edit -> ids.forEach { edit.remove(key(it, RACK_DUE)) } }.apply()
        ids.forEach(owed::remove)
    }

    /** 音色删掉了：套着的那一套和它管的几项都不留。 */
    fun forget(id: String) {
        val worn = worn(id)
        val formant = VoiceParamText.parse(prefs.getString(key(id, VoiceParamText.FORMANT_KEY), null), VoiceParamDefaults.FORMANT)
        seen.remove(id)
        aside.remove(id)
        owed.remove(id)
        prefs.edit().also {
            if (worn != null && TuningWorn.close(formant, worn.worn.formant)) saveFormant(it, id, Kept(worn.base.formant, worn.base.formantExact, 0))
            for (name in listOf(WORN, RACK_DUE, VoiceParamText.VITALITY_KEY)) it.remove(key(id, name))
        }.apply()
    }

    private fun text(w: TuningWorn): String {
        written?.let { (what, text) -> if (what === w) return text }
        return encode(w).also { written = w to it }
    }

    private fun encode(w: TuningWorn): String = JSONObject()
        .put("v", 1).put("by", w.by).put("rev", w.revision).put("weights", JSONArray(w.weights))
        .put("own", w.baseOwnRack).put("base", encode(w.base)).put("worn", encode(w.worn)).toString()

    private fun encode(t: Tuning): JSONObject = JSONObject()
        .put("pitch", t.pitch ?: JSONObject.NULL)
        .put("index", t.index.toDouble()).put("protect", t.protect.toDouble()).put("rms", t.rms.toDouble())
        .put("formant", t.formant.toDouble()).put("exact", t.formantExact).put("vitality", t.vitality ?: 0)
        .put("rack", RackCodec.encode(t.rack))

    /** 坏了一处就整份不要：没有它，各项参数都还在，只是不能一键撤回。 */
    private fun decode(text: String?): TuningWorn? = runCatching {
        val root = JSONObject(text ?: return null)
        require(root.getInt("v") == 1)
        val list = root.getJSONArray("weights")
        TuningWorn(
            by = root.getString("by"), weights = List(list.length()) { list.getString(it) }.toSet(), revision = root.getLong("rev"),
            base = tuning(root.getJSONObject("base")), baseOwnRack = root.getBoolean("own"), worn = tuning(root.getJSONObject("worn")),
        )
    }.getOrNull()

    private fun tuning(o: JSONObject): Tuning {
        fun number(name: String) = o.getDouble(name).toFloat().also { require(it.isFinite()) }
        return Tuning(
            pitch = if (o.isNull("pitch")) null else o.getInt("pitch"),
            index = number("index"), protect = number("protect"), rms = number("rms"), formant = number("formant"),
            rack = requireNotNull(RackCodec.decode(o.getString("rack"))),
            formantExact = o.getBoolean("exact"), vitality = o.getInt("vitality").coerceIn(0, VitalityCurve.FULL),
        )
    }

    companion object {
        private const val WORN = "worn"
        private const val RACK_DUE = "rackdue"
        private const val FOLLOW = "-"
        private const val REVISION = "tuning_revision"

        fun key(id: String, name: String): String = "rvc_par_${id}_$name"
    }
}
