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

/** 一个音色有自己的一台机架。[before] = 它的「去闷」关掉时回到哪一份。 */
internal data class OwnRack(val before: EchidnaRack.Params? = null)

/**
 * 一个音色身上套着的一整套。[base] 是套之前的样子，[worn] 是套上那一刻的样子。
 * 现在还和 [worn] 一样的那几项归这一套管，撤的时候回到 [base]；后来亲手动过的归用户，撤的时候不碰。
 */
internal data class TuningWorn(
    /** 谁套的：哪一档，或者哪个配方。 */
    val by: String,
    /** 给哪个模型套的，见 [com.rvc.app.rack.RackVoice.weights]。 */
    val weights: Set<String>,
    val revision: Long,
    val base: Tuning,
    /** 套之前它自己的那台机架；null = 跟着默认走，撤完也一样。 */
    val baseOwn: OwnRack?,
    val worn: Tuning,
) {
    /** 是不是给这个模型套的。null = 列表还没读出来，先当作是。 */
    fun fits(now: Set<String>?): Boolean = now == null || weights == now || weights.any { it in now }

    /** 现在是 [now] 的话，撤掉以后该是什么样。[own] 是现在它自己的那台机架。 */
    fun without(now: Tuning, own: OwnRack?): Bare {
        val voice = close(now.formant, worn.formant) && now.formantExact == worn.formantExact
        val rack = holdsRack(now)
        // 零头跟着整半音走：只还一半的话，音调就成了谁都没定过的数。
        val tone = now.pitch == worn.pitch && now.pro.cents == worn.pro.cents
        return Bare(
            Tuning(
                pitch = if (tone) base.pitch else now.pitch,
                index = if (close(now.index, worn.index)) base.index else now.index,
                protect = if (close(now.protect, worn.protect)) base.protect else now.protect,
                rms = if (close(now.rms, worn.rms)) base.rms else now.rms,
                formant = if (voice) base.formant else now.formant,
                rack = if (rack) base.rack.withMicOf(now.rack) else now.rack,
                formantExact = if (voice) base.formantExact else now.formantExact,
                vitality = if (now.vitality == worn.vitality) base.vitality else now.vitality,
                pro = VoicePro(
                    cents = (if (tone) base else now).pro.cents,
                    pitchBy = (if (now.pro.pitchBy == worn.pro.pitchBy) base else now).pro.pitchBy,
                    prosody = (if (now.pro.prosody == worn.pro.prosody) base else now).pro.prosody,
                ),
            ),
            own = if (rack) baseOwn else own,
            rackMoved = rack,
        )
    }

    /** 机架还是套上时的那台。麦克风那一头跟着房间走，不算。 */
    fun holdsRack(now: Tuning): Boolean = now.rack.withMicOf(worn.rack) == worn.rack.split()

    data class Bare(val tuning: Tuning, val own: OwnRack?, val rackMoved: Boolean) {
        val move: RackMove get() = when {
            !rackMoved -> RackMove.Keep
            own != null -> RackMove.Wear(tuning.rack, own.before)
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
 *
 * 关着「为此音色记住」时换的、撤的整套只放在内存里：手机里的几项和机架都不动，重新打开还是上次记住的那一套。
 */
internal class TuningLedger(private val prefs: SharedPreferences) {
    /** 共振峰、补偿方式、活力，和 AI 另外调的细处。 */
    data class Kept(val formant: Float, val exact: Boolean, val vitality: Int, val pro: VoicePro = VoicePro.NONE) {
        constructor(t: Tuning) : this(t.formant, t.formantExact, t.vitality ?: 0, t.pro)
    }

    /** [all] = 连音调、音色度这几样也只放在内存里（用了别人的配方，又关着「记住」）；null = 那几样照常存。 */
    private class Aside(val worn: TuningWorn?, var kept: Kept, var all: Tuning? = null)

    private val seen = HashMap<String, TuningWorn?>()

    /** 只用到关掉应用的那些。 */
    private val aside = HashMap<String, Aside>()

    /** 这次开着应用时记下的「机架该换成什么」，各自是第几笔。 */
    private val owed = HashMap<String, Long>()

    /** 上一次写出去的那一套，拖滑杆时不必反复编码。 */
    private var written: Pair<TuningWorn, String>? = null

    /** 最近一笔的号，只增不减。 */
    var revision = prefs.getLong(REVISION, 0L)
        private set

    /** 身上套着哪一套；没套是 null。 */
    fun worn(id: String): TuningWorn? = aside[id].let { if (it != null) it.worn else noted(id) }

    /** 手机里记着的那一套。 */
    private fun noted(id: String): TuningWorn? {
        // 撤掉了记成 null，那也是答案，不能再去偏好里翻出旧的。
        if (id !in seen) seen[id] = decode(prefs.getString(key(id, WORN), null))
        return seen[id]
    }

    /** 换上新的一套；下一次 [save] 和参数一起落盘。[lasting] = false 只用到关掉应用。 */
    fun put(id: String, by: String, weights: Set<String>, base: TuningWorn.Bare, worn: Tuning, lasting: Boolean) =
        turn(id, TuningWorn(by, weights, revision + 1, base.tuning, base.own, worn), worn, lasting)

    /** 撤掉，剩下 [left]。 */
    fun drop(id: String, left: Tuning, lasting: Boolean) = turn(id, null, left, lasting)

    /** T-219：整套换成 [now]，每一项都算用户自己定的。[lasting] = false 时连音调、音色度这几样也只用到关掉应用。 */
    fun adopt(id: String, now: Tuning, lasting: Boolean) = turn(id, null, now, lasting, whole = true)

    private fun turn(id: String, next: TuningWorn?, now: Tuning, lasting: Boolean, whole: Boolean = aside[id]?.all != null) {
        revision++
        if (lasting) {
            aside.remove(id)
            seen[id] = next
        } else {
            aside[id] = Aside(next, Kept(now), now.takeIf { whole })
        }
    }

    /** 只在内存里的那一整套；没有返回 null，那几样照手机里存着的来。 */
    fun trial(id: String): Tuning? = aside[id]?.all

    /** [id] 此刻的账，撤销时原样放回来。 */
    class Mark(val id: String, internal val worn: TuningWorn?, internal val kept: Kept?, internal val all: Tuning?)

    fun mark(id: String): Mark = aside[id].let { if (it != null) Mark(id, it.worn, it.kept, it.all) else Mark(id, noted(id), null, null) }

    /**
     * 回到 [to] 那一刻，[was] 是那时的整套。[written] = 换的时候写进手机了，[lasting] = 现在还开着「为此音色记住」。
     * 中间拨过这个开关的话，参数和机架也得一起进退：要么都写回去，要么手机里都留着换过的，撤只撤到关掉应用。
     */
    fun back(to: Mark, was: Tuning, lasting: Boolean, written: Boolean) {
        revision++
        val own = when {
            lasting -> null
            written -> Aside(to.worn, Kept(was), was)
            else -> to.kept?.let { Aside(to.worn, it, to.all) }
        }
        if (own != null) aside[to.id] = own else {
            aside.remove(to.id)
            seen[to.id] = to.worn
        }
    }

    /** 「为此音色记住」打开了：内存里的那一套转成要存的，跟着调一次 [save]。没有就返回 false。 */
    fun keep(id: String): Boolean {
        val own = aside.remove(id) ?: return false
        seen[id] = own.worn
        revision++
        return true
    }

    /** 把 [id] 现在的样子写进 [edit]；只用到关掉应用的不写。[rack] = 机架接着要换成什么。 */
    fun save(edit: SharedPreferences.Editor, id: String, now: Tuning, rack: RackMove = RackMove.Keep) {
        val kept = Kept(now)
        aside[id]?.let {
            it.kept = kept
            if (it.all != null) it.all = now
            return
        }
        val worn = noted(id)
        saveFormant(edit, id, kept)
        edit.putInt(key(id, VoiceParamText.VITALITY_KEY), kept.vitality)
        savePro(edit, id, kept.pro)
        if (worn == null) edit.remove(key(id, WORN)) else edit.putString(key(id, WORN), text(worn))
        edit.putLong(REVISION, revision)
        if (rack == RackMove.Keep) return
        owed[id] = revision
        edit.putString(key(id, RACK_DUE), encode(rack))
    }

    private fun saveFormant(edit: SharedPreferences.Editor, id: String, kept: Kept) {
        edit.putString(key(id, VoiceParamText.FORMANT_KEY), VoiceParamText.formant(kept.formant))
        edit.putBoolean(key(id, VoiceParamText.FORMANT_EXACT_KEY), kept.exact)
    }

    private fun savePro(edit: SharedPreferences.Editor, id: String, pro: VoicePro) {
        if (pro == VoicePro.NONE) edit.remove(key(id, PRO)) else edit.putString(key(id, PRO), pro.toJson().toString())
    }

    /**
     * [id] 该是什么样。[weights] 是现在这个模型的摘要（null = 列表还没读出来，先照存着的来）：
     * 同一个名字换了模型，原来套着的那一套作废，它管的几项回到套之前。
     */
    fun load(id: String, weights: Set<String>?): Kept {
        aside[id]?.let {
            if (it.worn == null || it.worn.fits(weights)) return it.kept
            aside.remove(id)
        }
        val worn = noted(id)
        var kept = Kept(
            VoiceParamText.parse(prefs.getString(key(id, VoiceParamText.FORMANT_KEY), null), VoiceParamDefaults.FORMANT),
            prefs.getBoolean(key(id, VoiceParamText.FORMANT_EXACT_KEY), false),
            prefs.getInt(key(id, VoiceParamText.VITALITY_KEY), 0).coerceIn(0, VitalityCurve.FULL),
            VoicePro.decode(prefs.getString(key(id, PRO), null)) ?: VoicePro.NONE,
        )
        if (worn == null || worn.fits(weights)) return kept
        if (TuningWorn.close(kept.formant, worn.worn.formant)) kept = kept.copy(formant = worn.base.formant, exact = worn.base.formantExact)
        kept = kept.copy(vitality = worn.base.vitality ?: 0, pro = if (kept.pro == worn.worn.pro) worn.base.pro else kept.pro)
        seen[id] = null
        owed.remove(id)
        prefs.edit().also {
            saveFormant(it, id, kept)
            it.putInt(key(id, VoiceParamText.VITALITY_KEY), kept.vitality)
            savePro(it, id, kept.pro)
            it.remove(key(id, WORN)).remove(key(id, RACK_DUE))
        }.apply()
        return kept
    }

    /** T-235：上次没来得及存上的那一笔，只看一眼，不算领走。这次开着应用时记的不算，机架那头已经是新的了。 */
    fun due(id: String): RackMove? = if (id in owed) null else prefs.getString(key(id, RACK_DUE), null)?.let { decodeMove(it) }

    /** 上次开着应用时没来得及存上的机架；没有返回 null。每个音色只给一次，存上了由 [landed] 划掉。 */
    fun unfinished(id: String): RackMove? {
        if (id in owed) return null
        val due = prefs.getString(key(id, RACK_DUE), null) ?: return null
        // 每一笔各有各的号：别的音色先存上了，划不到这一笔。
        owed[id] = ++revision
        val move = decodeMove(due)
        if (move == null) paid(listOf(id))
        return move
    }

    /** 存机架（IO 线程）：前面记的账先真的落盘，落不了就不写机架。反过来的话，写到一半被杀就对不上了。 */
    fun before(saveRacks: () -> Boolean): Boolean = prefs.edit().commit() && saveRacks()

    /** 机架那个文件存上了，到第 [upTo] 笔为止的都算数。 */
    fun landed(upTo: Long) = paid(owed.filterValues { it <= upTo }.keys.toList())

    private fun paid(ids: List<String>) {
        if (ids.isEmpty()) return
        prefs.edit().also { edit -> ids.forEach { edit.remove(key(it, RACK_DUE)) } }.apply()
        ids.forEach(owed::remove)
    }

    /** 音色删掉了：套着的那一套和它管的几项都不留。 */
    fun forget(id: String) {
        val worn = noted(id)
        val formant = VoiceParamText.parse(prefs.getString(key(id, VoiceParamText.FORMANT_KEY), null), VoiceParamDefaults.FORMANT)
        seen.remove(id)
        aside.remove(id)
        owed.remove(id)
        prefs.edit().also {
            if (worn != null && TuningWorn.close(formant, worn.worn.formant)) saveFormant(it, id, Kept(worn.base.formant, worn.base.formantExact, 0))
            for (name in listOf(WORN, RACK_DUE, VoiceParamText.VITALITY_KEY, PRO, ZoneChoice.KEY)) it.remove(key(id, name))
        }.apply()
    }

    private fun text(w: TuningWorn): String {
        written?.let { (what, text) -> if (what === w) return text }
        return encode(w).also { written = w to it }
    }

    private fun encode(w: TuningWorn): String = JSONObject()
        .put("v", 1).put("by", w.by).put("rev", w.revision).put("weights", JSONArray(w.weights))
        .put("own", w.baseOwn != null).also { o -> w.baseOwn?.before?.let { o.put("before", RackCodec.encode(it)) } }
        .put("base", encode(w.base)).put("worn", encode(w.worn)).toString()

    private fun encode(move: RackMove): String = when (move) {
        is RackMove.Wear -> JSONObject().put("rack", RackCodec.encode(move.rack)).also { o -> move.before?.let { o.put("before", RackCodec.encode(it)) } }.toString()
        else -> FOLLOW
    }

    private fun decodeMove(text: String): RackMove? {
        if (text == FOLLOW) return RackMove.Follow
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        return RackCodec.decode(o.optString("rack"))?.let { RackMove.Wear(it, RackCodec.decode(o.optString("before"))) }
    }

    private fun encode(t: Tuning): JSONObject = JSONObject()
        .put("pitch", t.pitch ?: JSONObject.NULL)
        .put("index", t.index.toDouble()).put("protect", t.protect.toDouble()).put("rms", t.rms.toDouble())
        .put("formant", t.formant.toDouble()).put("exact", t.formantExact).put("vitality", t.vitality ?: 0)
        .put("rack", RackCodec.encode(t.rack)).also { o -> if (t.pro != VoicePro.NONE) o.put("pro", t.pro.toJson()) }

    /** 坏了一处就整份不要：没有它，各项参数都还在，只是不能一键撤回。 */
    private fun decode(text: String?): TuningWorn? = runCatching {
        val root = JSONObject(text ?: return null)
        require(root.getInt("v") == 1)
        val list = root.getJSONArray("weights")
        TuningWorn(
            by = root.getString("by"), weights = List(list.length()) { list.getString(it) }.toSet(), revision = root.getLong("rev"),
            base = tuning(root.getJSONObject("base")),
            baseOwn = if (root.getBoolean("own")) OwnRack(RackCodec.decode(root.optString("before"))) else null,
            worn = tuning(root.getJSONObject("worn")),
        )
    }.getOrNull()

    private fun tuning(o: JSONObject): Tuning {
        fun number(name: String) = o.getDouble(name).toFloat().also { require(it.isFinite()) }
        return Tuning(
            pitch = if (o.isNull("pitch")) null else o.getInt("pitch"),
            index = number("index"), protect = number("protect"), rms = number("rms"), formant = number("formant"),
            rack = requireNotNull(RackCodec.decode(o.getString("rack"))),
            formantExact = o.getBoolean("exact"), vitality = o.getInt("vitality").coerceIn(0, VitalityCurve.FULL),
            pro = if (o.has("pro")) VoicePro.of(o.getJSONObject("pro")) else VoicePro.NONE,
        )
    }

    companion object {
        private const val WORN = "worn"
        private const val RACK_DUE = "rackdue"
        private const val PRO = "pro"
        private const val FOLLOW = "-"
        private const val REVISION = "tuning_revision"

        fun key(id: String, name: String): String = "rvc_par_${id}_$name"
    }
}
