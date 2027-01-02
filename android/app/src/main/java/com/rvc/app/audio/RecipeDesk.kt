/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.BusHomeCopy
import com.rvc.app.EchidnaRack
import com.rvc.app.VoiceParamText
import com.rvc.app.rack.AirTouch
import com.rvc.app.rack.PostRack
import com.rvc.app.rack.PostRackUnfit
import com.rvc.app.rack.RackPreset
import com.rvc.app.rack.RackVoice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 这台手机、这个音色用得上配方里的哪几样。 */
internal data class RecipeReach(
    /** 能移调。 */
    val pitched: Boolean = true,
    /** 有索引。 */
    val indexed: Boolean = true,
    /** 做过声纹。 */
    val profiled: Boolean = true,
    /** 开发者开关「共振峰自动补偿」开着。 */
    val autoFormant: Boolean = false,
)

/** 对照表里的一行：现在 → 配方 → 用了以后。[note] = 为什么没照配方来；[detail] = 光看名字看不出差别时，动了哪几样。 */
internal data class RecipeRow(
    val name: String, val now: String, val wanted: String, val next: String,
    val note: String? = null, val detail: String? = null, val changes: Boolean = now != next,
)

/** 配方套到现在这个音色上会怎样。只算，不改。 */
internal class RecipeFit(val next: Tuning, val rows: List<RecipeRow>, val notes: List<String>) {
    /** 有几样用不上，要用户点头才只用剩下的。 */
    val partial: Boolean get() = rows.any { it.note != null }

    companion object {
        /** [extra] = 个人档案里跟着配方码走的那几样；分享来的配方没有。 */
        fun of(recipe: Recipe, now: Tuning, reach: RecipeReach, extra: TuningExtra? = null): RecipeFit {
            val pitch = if (reach.pitched) recipe.pitch else now.pitch
            val index = if (reach.indexed) recipe.index / 100f else now.index
            val lively = recipe.vitality == 0 || reach.pitched && reach.profiled
            val vitality = if (lively) recipe.vitality else now.vitality
            // 总开关会连麦克风那一头一起打开；那一头有东西等着的话，不替用户开。
            val asks = !recipe.rack.bypass || extra?.rack != null
            val micWaits = now.rack.gateOn || now.rack.captureHz > 0f
            val master = now.rack.masterEnabled || asks && !micWaits
            val bare = Tuning(
                pitch, index, recipe.protect / 100f, recipe.rms / 100f, recipe.formant / 100f,
                recipe.rack.on(now.rack).copy(masterEnabled = master), formantExact = true, vitality = vitality,
            )
            val next = extra?.on(bare) ?: bare
            val fine = extra?.pro?.say().orEmpty().ifEmpty { "没有" }
            // 自动补偿也算在里头：表上写的是真正听到的。
            val heard = heardFormant(now, reach.autoFormant)
            val rows = listOfNotNull(
                RecipeRow("音调", semitones(now.pitch), semitones(recipe.pitch), semitones(pitch), NO_PITCH.takeIf { !reach.pitched && recipe.pitch != (now.pitch ?: 0) }),
                RecipeRow("共振峰", BusHomeCopy.signedHundredths(heard), BusHomeCopy.signedHundredths(recipe.formant / 100f), BusHomeCopy.signedHundredths(next.formant)),
                RecipeRow("音色度", BusHomeCopy.percent(now.index), "${recipe.index}%", BusHomeCopy.percent(index), NO_INDEX.takeIf { !reach.indexed && "${recipe.index}%" != BusHomeCopy.percent(now.index) }),
                RecipeRow("辅音保护", VoiceParamText.format(now.protect), VoiceParamText.format(recipe.protect / 100f), VoiceParamText.format(next.protect)),
                RecipeRow("音量比", BusHomeCopy.percent(now.rms), "${recipe.rms}%", BusHomeCopy.percent(next.rms)),
                RecipeRow("语调活力", lift(now.vitality), lift(recipe.vitality), lift(vitality), (if (reach.pitched) NO_PROFILE else NO_PITCH).takeIf { !lively }),
                rackRow(now.rack, recipe.rack.on(EchidnaRack.Params()).copy(pro = extra?.rack), next.rack, MASTER_OFF.takeIf { asks && !master }),
                now.pro.say().ifEmpty { "没有" }.takeIf { it != "没有" || fine != "没有" }?.let { RecipeRow("AI 细调", it, fine, fine) },
            )
            return RecipeFit(
                next, rows,
                listOfNotNull(
                    "这个音色不再叠加「共振峰自动补偿」，以配方写的为准".takeIf { reach.autoFormant && !now.formantExact },
                    "听起来还要看音色和你的嗓音，不会和分享的人一模一样",
                ),
            )
        }

        fun heardFormant(now: Tuning, auto: Boolean): Float =
            now.formant + if (auto && !now.formantExact) FormantShifter.autoShiftSt(now.tone) else 0f

        private fun semitones(v: Int?) = v?.let { BusHomeCopy.signed(it) } ?: "—"
        private fun lift(v: Int?) = if (v == null || v == 0) "关" else "$v%"

        /** 两台都叫「自定义」也可能不一样：换没换按数值比，动了哪几样写在底下。 */
        private fun rackRow(now: EchidnaRack.Params, wanted: EchidnaRack.Params, next: EchidnaRack.Params, note: String?): RecipeRow {
            val (from, to) = rackName(now) to rackName(next)
            val moved = PostRack.moved(now, next)
            return RecipeRow(
                "变声后的机架", from, rackName(wanted), to, note,
                detail = moved.takeIf { it.isNotEmpty() && (from == to || to == CUSTOM) }?.joinToString("，"),
                changes = from != to || moved.isNotEmpty(),
            )
        }

        /** 变声后听到的是哪一套。 */
        fun rackName(p: EchidnaRack.Params): String {
            if (!p.masterEnabled) return "关"
            if (!(p.postHz > 0f || p.eqOn || p.deesserOn || p.compOn || (p.pro?.exciter?.mix ?: 0f) > 0f || p.reverbOn && p.reverbWetPercent > 0f)) return "不加工"
            val preset = RackPreset.matching(p) ?: return CUSTOM
            val air = AirTouch.of(p).takeIf { !preset.matches(p) } ?: return preset.title
            return "${preset.title} + ${air.title}"
        }

        private const val CUSTOM = "自定义"
        private const val NO_PITCH = "这个音色不能移调，这项不用"
        private const val NO_INDEX = "这个音色没有索引，这项不用"
        private const val NO_PROFILE = "还没录我的音高，这项不用"
        private const val MASTER_OFF = "机架总开关关着，先存好，打开才听得到"
    }
}

/** 5 秒内能撤回的那一下。 */
internal data class RecipeUndo(val id: Int, val text: String)

/** 界面看到的配方。 */
internal data class RecipeLook(
    val page: Page = Page.CLOSED,
    /** 分享：给别人的那串字；null = 现在这一套写不下，原因在 [said]。 */
    val code: String? = null,
    /** 分享时是会写进去的七样，粘贴时是对照表。 */
    val rows: List<RecipeRow> = emptyList(),
    val notes: List<String> = emptyList(),
    /** 有几样用不上。 */
    val partial: Boolean = false,
    /** 认不出配方、现在的设置变了之类。 */
    val said: String? = null,
    val undo: RecipeUndo? = null,
) {
    enum class Page { CLOSED, SHARE, PASTE, CHECK }
}

/**
 * T-219：「分享调音 / 粘贴配方」（只在主线程上用）。不联网、不看历史，剪贴板只在用户点「粘贴」时由界面读一次。
 *
 * 套用是一下子换完：音色参数、机架、账本一起走 [VitalityDesk.Body.wear]，和活力档同一套事务，写到一半被杀也会补齐。
 * 对照表出来以后设置又变过，不照旧表套，重新算一遍给用户看。
 */
internal class RecipeDesk(private val ledger: TuningLedger, private val body: VitalityDesk.Body, private val phone: Phone) {
    interface Phone {
        val reach: RecipeReach

        /** 音调是不是亲手定过的；用了配方就算。 */
        var picked: Boolean
    }

    /** 对照表是照哪一刻算的。 */
    private data class Stamp(val voice: RackVoice, val now: Tuning, val own: OwnRack?, val reach: RecipeReach)

    private class Offer(val recipe: Recipe, val stamp: Stamp, val fit: RecipeFit)
    private class Back(val mark: TuningLedger.Mark, val stamp: Stamp, val rackMoved: Boolean, val picked: Boolean, val written: Boolean)

    private var offer: Offer? = null
    private var back: Back? = null
    private var stamps = 0
    private val _look = MutableStateFlow(RecipeLook())
    val look: StateFlow<RecipeLook> = _look.asStateFlow()

    /** 音色列表还没读出来时认不出是哪个模型，先不动。 */
    private fun stamp(): Stamp? = body.voice?.takeIf { it.weights != null }?.let { Stamp(it, body.now(), body.own, phone.reach) }

    fun share() {
        offer = null
        val now = stamp() ?: return show(RecipeLook(RecipeLook.Page.SHARE, said = NO_VOICE))
        show(
            try {
                val recipe = Recipe.of(now.now, RecipeFit.heardFormant(now.now, now.reach.autoFormant))
                // 照别人收到的样子列：显示的就是取整以后、真的写进去的数。
                val given = RecipeFit.of(recipe, now.now, RecipeReach())
                RecipeLook(RecipeLook.Page.SHARE, code = RecipeCode.write(recipe), rows = given.rows)
            } catch (e: PostRackUnfit) {
                RecipeLook(RecipeLook.Page.SHARE, said = e.why)
            },
        )
    }

    fun paste() {
        offer = null
        show(RecipeLook(RecipeLook.Page.PASTE))
    }

    /** 认一认 [text]。认得就摆出对照表；认不得只说原因，什么也不改。 */
    fun check(text: String) = when (val read = RecipeCode.read(text)) {
        is RecipeCode.Read.No -> {
            offer = null
            show(RecipeLook(RecipeLook.Page.PASTE, said = read.why.say))
        }
        is RecipeCode.Read.Good -> lay(read.recipe, null)
    }

    private fun lay(recipe: Recipe, said: String?) {
        val now = stamp()
        if (now == null) {
            offer = null
            return show(RecipeLook(RecipeLook.Page.PASTE, said = NO_VOICE))
        }
        val fit = RecipeFit.of(recipe, now.now, now.reach)
        offer = Offer(recipe, now, fit)
        show(RecipeLook(RecipeLook.Page.CHECK, rows = fit.rows, notes = fit.notes, partial = fit.partial, said = said))
    }

    /** 用上。对照表过时了就重新摆一张，不套。 */
    fun apply() {
        val offer = offer ?: return
        val now = stamp()
        if (now == null || now != offer.stamp) return lay(offer.recipe, if (now?.voice?.id == offer.stamp.voice.id) CHANGED else TURNED)
        val next = offer.fit.next
        this.offer = null
        if (next == now.now) return show(RecipeLook(said = SAME))
        val id = now.voice.id
        val lasting = body.lasting && !now.voice.weights.isNullOrEmpty()
        val rackMoves = next.rack != now.now.rack
        val point = Back(ledger.mark(id), now, rackMoves, phone.picked, written = lasting)
        ledger.adopt(id, next, lasting)
        body.wear(next, if (rackMoves) RackMove.Wear(next.rack, now.now.rack.takeIf { now.own != null }) else RackMove.Keep)
        if (lasting && next.pitch != null) phone.picked = true
        back = point
        show(RecipeLook(), RecipeUndo(++stamps, if (offer.fit.partial) "已用上配方里能用的几项" else "已用上这份配方"))
    }

    /** 整套回到用配方之前。换过音色就不撤了。 */
    fun undo() {
        val to = back ?: return
        dropUndo()
        if (body.voice?.id != to.stamp.voice.id) return
        val lasting = body.lasting
        ledger.back(to.mark, to.stamp.now, lasting, to.written)
        val rack = when {
            !to.rackMoved -> RackMove.Keep
            to.stamp.own != null -> RackMove.Wear(to.stamp.now.rack, to.stamp.own.before)
            else -> RackMove.Follow
        }
        body.wear(to.stamp.now, rack)
        // 手机里还留着配方那一套的话，它的音调仍然算亲手定的。
        if (lasting || !to.written) phone.picked = to.picked
    }

    /** 时间到了；已经是下一次了就不管。 */
    fun expire(id: Int) {
        if (_look.value.undo?.id == id) dropUndo()
    }

    /** 换了音色：没确认的不算数，撤销也到此为止。 */
    fun turned() {
        if (back != null && back?.stamp?.voice?.id != body.voice?.id) dropUndo()
        offer?.let { if (it.stamp.voice.id != body.voice?.id) lay(it.recipe, TURNED) }
    }

    fun close() {
        offer = null
        show(RecipeLook())
    }

    /** 说过的那句话看到了。 */
    fun heard() {
        if (_look.value.page == RecipeLook.Page.CLOSED && _look.value.said != null) _look.value = _look.value.copy(said = null)
    }

    private fun dropUndo() {
        back = null
        _look.value = _look.value.copy(undo = null)
    }

    private fun show(next: RecipeLook, undo: RecipeUndo? = _look.value.undo) {
        _look.value = next.copy(undo = undo)
    }

    private companion object {
        const val NO_VOICE = "先选一个音色"
        const val CHANGED = "刚才的设置变过了，对照表已经更新，请再看一眼"
        const val TURNED = "音色换过了，下面是套到现在这个音色上的样子"
        const val SAME = "现在用的就是这一套"
    }
}
