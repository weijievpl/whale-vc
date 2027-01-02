/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.EchidnaRack
import com.rvc.app.rack.AirTouch
import com.rvc.app.rack.RackPreset
import com.rvc.app.rack.RackVoice
import java.util.Locale

/** 「免夹嗓 · 语调活力」的两档。点一下同时换三样：起伏、共振峰、变声后的机架。 */
internal enum class VitalityPreset(val title: String, val strength: Int, val formant: Float) {
    SASSY("飒爽御姐", 50, 0.55f) {
        override fun rack(base: EchidnaRack.Params) = RackPreset.CLEAR.on(base)
    },
    GIRL("活力少女", 80, 0.85f) {
        override fun rack(base: EchidnaRack.Params) = AirTouch.SOFT.on(RackPreset.NEAR.on(base))
    },
    ;

    abstract fun rack(base: EchidnaRack.Params): EchidnaRack.Params

    companion object {
        fun byName(name: String?): VitalityPreset? = entries.firstOrNull { it.name == name }
    }
}

/** 界面看到的活力。 */
internal data class VitalityLook(
    val strength: Int = 0,
    val preset: VitalityPreset? = null,
    val verdict: VitalityPlan.Verdict = VitalityPlan.Verdict.OFF,
    /** false = 这个音色没有音高可调。 */
    val pitched: Boolean = true,
    /** 正在听没放大之前的语调。 */
    val plain: Boolean = false,
    /** T-236：AI 另外调的细处，和其中起伏、收拢那两样有没有起作用。 */
    val pro: VoicePro = VoicePro.NONE,
    val proVerdict: VitalityPlan.Verdict = VitalityPlan.Verdict.OFF,
) {
    /** 分段控件选中第几格；-1 = 自定义，一格都不亮。 */
    val tab: Int get() = if (strength == 0) 0 else preset?.let { it.ordinal + 1 } ?: -1

    val title: String get() = when {
        strength == 0 -> "关闭"
        preset != null -> preset.title
        else -> "自定义"
    }

    val value: String get() = String.format(Locale.US, "%d%% · 起伏 ×%.2f", strength, VitalityCurve.gain(strength))

    /** AI 另外调的细处写成一行；起伏和收拢没起作用就说为什么。没有就是空的。 */
    val proNote: String get() = pro.say().let { said ->
        when {
            said.isEmpty() -> ""
            !pitched -> "$said。这个音色不能移调，这些不起作用"
            proVerdict == VitalityPlan.Verdict.NO_PROFILE -> "$said。先做 5 秒快标，起伏和收拢才会起作用"
            proVerdict == VitalityPlan.Verdict.MISALIGNED -> "$said。移调离这个音色的音域太远，起伏和收拢没有生效"
            else -> said
        }
    }

    /** 现在有没有起作用，没有的话该做什么。 */
    val note: String get() = when {
        !pitched -> "这个音色不能移调，语调由它自己决定"
        verdict == VitalityPlan.Verdict.NO_PROFILE -> "先做 5 秒快标，起伏才会放大"
        verdict == VitalityPlan.Verdict.MISALIGNED -> "先对准移调：现在离这个音色的音域太远，起伏没有放大"
        plain -> "现在听到的是没放大的语调，共振峰和机架没变"
        verdict == VitalityPlan.Verdict.READY -> "平着说还是平的，只放大你本来就有的起伏"
        else -> "点一档就好；想细调再拖滑杆，拖到底等于关闭"
    }
}

/**
 * T-217：三档怎么换、怎么撤（只在主线程上用）。每次换档都从同一个「套之前的样子」出发，来回点多少次都不会漂。
 */
internal class VitalityDesk(private val ledger: TuningLedger, private val body: Body) {
    /** 现在选着的那个音色。 */
    interface Body {
        val voice: RackVoice?
        fun now(): Tuning

        /** 它自己的那台机架；跟着默认走是 null。 */
        val own: OwnRack?

        /** 「为此音色记住」开着没有。 */
        val lasting: Boolean

        /** 整套换上：账和参数一次写完，正在变声就当场交过去。 */
        fun wear(t: Tuning, rack: RackMove)

        /** 参数照现在的样子再存一次，听到的不变。[rack] = 机架接着要存成什么。 */
        fun save(rack: RackMove)
    }

    /** 音色列表还没读出来时不换也不撤：认不出是哪个模型，记了也不作数。 */
    private val voice: RackVoice? get() = body.voice?.takeIf { it.weights != null }
    private fun lasting(voice: RackVoice) = body.lasting && !voice.weights.isNullOrEmpty()

    fun pick(preset: VitalityPreset) {
        val voice = voice ?: return
        val now = body.now()
        val worn = ledger.worn(voice.id)
        val bare = (worn?.without(now, body.own) ?: TuningWorn.Bare(now, body.own, rackMoved = false)).let { it.copy(tuning = it.tuning.calm()) }
        val base = bare.tuning
        val next = base.copy(
            formant = preset.formant, formantExact = true, vitality = preset.strength, rack = preset.rack(base.rack),
        )
        ledger.put(voice.id, preset.name, voice.weights.orEmpty(), bare, next, lasting(voice))
        body.wear(next, RackMove.Wear(next.rack, base.rack.takeIf { bare.own != null }))
    }

    /** 拖着滑杆：只变起伏，共振峰和机架不动。 */
    fun drag(strength: Int) {
        if (body.voice == null) return
        body.wear(body.now().copy(vitality = strength.coerceIn(0, VitalityCurve.FULL)), RackMove.Keep)
    }

    /** 松手。拖到底就是关闭。 */
    fun settle() {
        if (body.now().vitality == 0) close()
    }

    /** 关闭：还归档位管的几项回到套之前，自己后来动过的留着。 */
    fun close() {
        val voice = voice ?: return
        val now = body.now()
        val worn = ledger.worn(voice.id)
        if (worn == null) {
            if (now != now.calm()) body.wear(now.calm(), RackMove.Keep)
            return
        }
        val bare = worn.without(now, body.own)
        val left = bare.tuning.calm()
        ledger.drop(voice.id, left, lasting(voice))
        body.wear(left, bare.move)
    }

    /** 「为此音色记住」要打开了：只用到关掉应用的那一套先记下来，机架随后就存。 */
    fun keep() {
        val voice = voice?.takeIf { !it.weights.isNullOrEmpty() } ?: return
        if (ledger.keep(voice.id)) body.save(body.own?.let { RackMove.Wear(body.now().rack, it.before) } ?: RackMove.Follow)
    }

    /** 现在是哪一档；拖到了别的地方返回 null，界面写「自定义」。 */
    fun preset(id: String?, strength: Int): VitalityPreset? =
        id?.let { VitalityPreset.byName(ledger.worn(it)?.by) }?.takeIf { it.strength == strength }
}
