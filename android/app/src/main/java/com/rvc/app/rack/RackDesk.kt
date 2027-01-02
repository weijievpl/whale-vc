/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import android.content.SharedPreferences
import com.rvc.app.ClearVoice
import com.rvc.app.EchidnaRack
import com.rvc.app.audio.RackMove
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 能撤销的那一下是在哪里点的：撤销的按钮就出在那里。 */
internal enum class RackSpot(
    /** 在「专业参数」里面；那张卡收起来的时候，撤销得挪到卡面上。 */
    val inExpert: Boolean = true,
) {
    VOICE(inExpert = false), CUT, TONE, SOFTEN, SQUEEZE, ROOM,

    /** AI 加的那几样。 */
    PRO,
}

internal data class RackUndo(val id: Int, val spot: RackSpot, val text: String)

/** 界面看到的机架。 */
internal data class RackView(
    /** 是哪个音色的；null = 还没选音色。 */
    val voice: String?,
    /** 现在听到的；拖着的时候跟着手走。 */
    val rack: EchidnaRack.Params,
    /** 松过手的那一份；没在拖就和 [rack] 是同一份。 */
    val settled: EchidnaRack.Params,
    /** 这个音色有自己的一份。 */
    val own: Boolean = false,
    /** 为这个音色记住。 */
    val remember: Boolean = true,
    /** false = 它的清单里没有模型摘要，换没换过模型认不出来，只能记到关掉应用。 */
    val known: Boolean = true,
    /** 没调过的音色按标签自动配。 */
    val auto: Boolean = false,
    /** 用上了，但没存进手机。 */
    val unsaved: Boolean = false,
    val undo: RackUndo? = null,
)

/**
 * T-205：机架台。现在用着哪一份、每个音色各记着哪一份、怎么撤回，都在这里定；只在主线程上用。
 *
 * 一个音色该用哪份，依次看：这次没让记住的临时改动 → 它自己记着的 → 自动匹配 → 默认的那一份（升级前大家共用的机架）。
 * 麦克风那一头（噪声门、收麦时滤低频）是跟着手机和房间走的，所有音色共用，换音色时不动。
 *
 * 现在用着的那份同时写在偏好里：开始变声、转换文件、试衣间都从那里读。
 */
internal class RackDesk(
    private val prefs: SharedPreferences,
    /** 上次用的音色；它的模型摘要要等列表读完才知道，在那之前先照偏好里的来。 */
    last: String?,
    /** 存进手机，存完说一声成没成。 */
    private val save: (Map<String, RackNote>, (Boolean) -> Unit) -> Unit,
) {
    private val notes = HashMap<String, RackNote>()
    private var loaded = false

    /** 关着「为此音色记住」时改的，只用到关掉应用。 */
    private val trials = HashMap<String, RackNote>()
    private val passing = HashSet<String>()
    private var voice: RackVoice? = last?.let { RackVoice(it, null) }

    /** 还不知道摘要就改过了：知道以后补记。 */
    private var early = false

    /** 开始拖之前的样子；没在拖是 null。 */
    private var held: EchidnaRack.Params? = null
    private var back: Back? = null
    private var stamps = 0

    private val _view: MutableStateFlow<RackView>
    val view: StateFlow<RackView>

    init {
        val now = EchidnaRack.fromPreferences(prefs)
        // 第一次打开这一版：大家原来共用的那台留作默认，以后谁都不改它。
        if (!prefs.contains(KEY_BASE)) prefs.edit().putString(KEY_BASE, RackCodec.encode(now)).apply()
        _view = MutableStateFlow(RackView(voice?.id, now.split(), now.split(), auto = prefs.getBoolean(KEY_AUTO, false)))
        view = _view.asStateFlow()
    }

    private class Back(val voice: String?, val note: RackNote?, val trial: RackNote?, val rack: EchidnaRack.Params, val base: String?)

    val rack: EchidnaRack.Params get() = _view.value.rack

    /** 现在这个音色自己的那一份；跟着默认走是 null。 */
    val own: RackNote? get() = noteOf(voice)

    // ---- 换音色

    /** 手机里存着的读出来了。只认头一次：之后以这里的为准。 */
    fun load(saved: Map<String, RackNote>) {
        if (loaded) return
        loaded = true
        notes += saved
    }

    /** 换成 [next]：拖到一半的不算，撤销也到此为止。还是同一个、模型也没换，就只更新标签。 */
    fun open(next: RackVoice?) {
        val was = voice
        if (next == was) return
        if (next?.id != was?.id) {
            cancel()
            dropUndo()
        }
        voice = next
        if (early && next != null && next.id == was?.id) {
            early = false
            return store(rack)
        }
        early = false
        val found = rackOf(next)
        if (found == settled) tell() else {
            held = null
            show(found)
        }
    }

    /** [v] 该用哪一份。[due] 是上次没来得及存上的那一笔，有就以它为准。只算，不换。 */
    fun rackOf(v: RackVoice?, due: RackMove? = null): EchidnaRack.Params = when (due) {
        is RackMove.Wear -> due.rack
        RackMove.Follow -> plainOf(v)
        RackMove.Keep, null -> noteOf(v)?.rack ?: plainOf(v)
    }.withMicOf(settled)

    /** T-235：[id] 现在让不让记。 */
    fun lasting(id: String): Boolean = id !in passing

    /** T-235：给没在用的音色 [v] 换一份，现在听到的不变。麦克风那一头是共用的，不跟着换。 */
    fun leave(v: RackVoice, next: EchidnaRack.Params) {
        val note = RackNote(v.weights ?: return, next.withMicOf(settled))
        if (v.id in passing) trials[v.id] = note else {
            notes[v.id] = note
            keep()
        }
    }

    /** 音色删掉了，它的那份也不留。 */
    fun forget(id: String) {
        trials.remove(id)
        passing.remove(id)
        if (notes.remove(id) != null) keep()
    }

    private fun noteOf(v: RackVoice?): RackNote? = v?.let { (trials[it.id] ?: notes[it.id])?.takeIf { note -> note.fits(it) } }

    /** 没有自己的一份时用哪份。 */
    private fun plainOf(v: RackVoice?): EchidnaRack.Params {
        val base = (RackCodec.decode(prefs.getString(KEY_BASE, null)) ?: EchidnaRack.Params(masterEnabled = false)).split()
        return if (v != null && _view.value.auto) RackMatch.pick(v.tags).on(base) else base
    }

    // ---- 改

    /** 拖着的时候：马上听得到，还不算数。 */
    fun preview(next: EchidnaRack.Params) {
        if (held == null) held = rack
        _view.value = _view.value.copy(rack = next, settled = settled)
    }

    /** 松手，算数。 */
    fun commit() {
        val from = held ?: return
        held = null
        val next = rack
        dropUndo()
        // 只动了麦克风那一头的，不算给这个音色调过。
        if (next.withMicOf(from) == from) show(next) else store(next, before = noteOf(voice)?.before?.takeIf { clearOn(next) })
    }

    /** 这一下不算，回到拖之前。 */
    fun cancel() {
        val from = held ?: return
        held = null
        _view.value = _view.value.copy(rack = from, settled = from)
    }

    fun edit(change: (EchidnaRack.Params) -> EchidnaRack.Params) {
        cancel()
        preview(change(rack))
        commit()
    }

    /** 改完 5 秒之内能撤销的那种。 */
    fun editUndoable(spot: RackSpot, text: String, change: (EchidnaRack.Params) -> EchidnaRack.Params) {
        cancel()
        if (change(rack) == rack) return
        val point = point()
        edit(change)
        offerUndo(point, spot, text)
    }

    /** T-217：整台换掉（麦克风那一头还是现在的）。[before] 是之后点「去闷」关掉时回到哪一份。 */
    fun wear(next: EchidnaRack.Params, before: EchidnaRack.Params? = null) {
        cancel()
        dropUndo()
        store(next.withMicOf(rack), before?.withMicOf(rack))
    }

    /** T-217：不要自己的那份了，跟着默认走。关着「记住」时手机里记着的那份不动，下次打开还是它。 */
    fun follow() {
        val v = voice ?: return
        cancel()
        dropUndo()
        if (noteOf(v) == null) return
        if (v.id in passing && notes[v.id]?.fits(v) == true) store(plainOf(v).withMicOf(rack)) else release()
    }

    fun pick(preset: RackPreset) {
        if (preset == RackPreset.CLEAR && !clearOn(rack)) clear(true) else edit(preset::on)
    }

    /** 首页和机架页的「去闷」：打开前的样子收着，再点一次原样放回来；重复打开不会盖掉收着的那份。 */
    fun clear(on: Boolean) {
        cancel()
        val now = rack
        if (on == clearOn(now)) return
        dropUndo()
        val note = noteOf(voice)
        if (on && voice == null) prefs.edit().putString(ClearVoice.KEPT_KEY, ClearVoice.encode(now)).apply()
        if (on) return store(RackPreset.CLEAR.on(now), before = if (note != null || voice == null) now else null)
        val plain = plainOf(voice)
        val old = (note?.before ?: plain).takeIf { !clearOn(it) }
            // 升级前就开着：那时收着的一份还在。
            ?: ClearVoice.decode(prefs.getString(ClearVoice.KEPT_KEY, null))?.takeIf { !clearOn(it) }
            ?: now.copy(masterEnabled = false)
        if (note != null && old == plain) release() else store(old.withMicOf(now))
    }

    /** 不要它自己的那份了，跟着默认走。 */
    private fun release() {
        val v = voice ?: return
        trials.remove(v.id)
        if (notes.remove(v.id) != null) keep()
        show(rackOf(v))
    }

    private fun store(next: EchidnaRack.Params, before: EchidnaRack.Params? = null) {
        val v = voice
        when {
            v == null -> prefs.edit().putString(KEY_BASE, RackCodec.encode(next)).apply()
            v.weights == null -> early = true
            v.id in passing || v.weights.isEmpty() -> trials[v.id] = RackNote(v.weights, next, before)
            else -> {
                notes[v.id] = RackNote(v.weights, next, before)
                keep()
            }
        }
        show(next)
    }

    // ---- 记不记、配不配

    fun setRemember(on: Boolean) {
        val id = voice?.id ?: return
        if (on) {
            passing.remove(id)
            if (voice?.weights?.isEmpty() != true) trials.remove(id)?.let {
                // 和默认一样就不必自己留一份。
                if (it.rack == plainOf(voice).withMicOf(it.rack)) notes.remove(id) else notes[id] = it
                keep()
            }
        } else {
            passing += id
        }
        tell()
    }

    fun setAuto(on: Boolean) {
        cancel()
        dropUndo()
        prefs.edit().putBoolean(KEY_AUTO, on).apply()
        _view.value = _view.value.copy(auto = on)
        if (noteOf(voice) == null) show(rackOf(voice)) else tell()
    }

    /** 还原默认：只丢这个音色自己的那份。 */
    fun restore() {
        cancel()
        if (noteOf(voice) == null) return
        val point = point()
        release()
        offerUndo(point, RackSpot.VOICE, "已还原默认")
    }

    /** 没存上的再存一次。 */
    fun retry() = keep()

    private fun keep() = save(HashMap(notes)) { ok -> _view.value = _view.value.copy(unsaved = !ok) }

    // ---- 撤销

    private fun point() = Back(voice?.id, notes[voice?.id], trials[voice?.id], rack, prefs.getString(KEY_BASE, null))

    private fun offerUndo(point: Back, spot: RackSpot, text: String) {
        back = point
        _view.value = _view.value.copy(undo = RackUndo(++stamps, spot, text))
    }

    fun undo() {
        val to = back ?: return
        dropUndo()
        if (to.voice != voice?.id) return
        cancel()
        if (to.voice == null) prefs.edit().putString(KEY_BASE, to.base).apply() else {
            if (to.trial == null) trials.remove(to.voice) else trials[to.voice] = to.trial
            if (to.note != notes[to.voice]) {
                if (to.note == null) notes.remove(to.voice) else notes[to.voice] = to.note
                keep()
            }
        }
        show(to.rack)
    }

    /** 时间到了。已经换成别的一下了就不管。 */
    fun expire(id: Int) {
        if (_view.value.undo?.id == id) dropUndo()
    }

    private fun dropUndo() {
        back = null
        if (_view.value.undo != null) _view.value = _view.value.copy(undo = null)
    }

    // ---- 给界面看，也写进偏好

    private val settled: EchidnaRack.Params get() = held ?: rack

    private fun show(next: EchidnaRack.Params) {
        val clean = next.split()
        prefs.edit().also { EchidnaRack.write(it, clean) }.apply()
        _view.value = _view.value.copy(rack = clean, settled = clean)
        tell()
    }

    private fun tell() {
        val v = voice
        _view.value = _view.value.copy(voice = v?.id, own = noteOf(v) != null, remember = v == null || v.id !in passing, known = v?.weights?.isEmpty() != true)
    }

    companion object {
        /** 升级前大家共用的那台机架，没调过的音色都用它。 */
        const val KEY_BASE = "rack_base"
        const val KEY_AUTO = "rack_auto_match"

        fun clearOn(p: EchidnaRack.Params): Boolean = RackPreset.matching(p) == RackPreset.CLEAR
    }
}

/** 麦克风那一头照 [live] 的来。 */
internal fun EchidnaRack.Params.withMicOf(live: EchidnaRack.Params): EchidnaRack.Params = split().copy(
    gateOn = live.gateOn, gateThresholdDb = live.gateThresholdDb, gateReleaseMs = live.gateReleaseMs, captureHighpassHz = live.captureHz,
)
