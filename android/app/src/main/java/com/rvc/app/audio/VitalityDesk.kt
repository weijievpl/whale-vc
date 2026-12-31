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
) {
    /** 分段控件选中第几格；-1 = 自定义，一格都不亮。 */
    val tab: Int get() = if (strength == 0) 0 else preset?.let { it.ordinal + 1 } ?: -1

    val title: String get() = when {
        strength == 0 -> "关闭"
        preset != null -> preset.title
        else -> "自定义"
    }

    val value: String get() = String.format(Locale.US, "%d%% · 起伏 ×%.2f", strength, VitalityCurve.gain(strength))

    /** 现在有没有起作用，没有的话该做什么。 */
    val note: String get() = when {
        !pitched -> "这个音色不能移调，语调由它自己决定"
        verdict == VitalityPlan.Verdict.NO_PROFILE -> "先做 5 秒快标，起伏才会放大"
        verdict == VitalityPlan.Verdict.MISALIGNED -> "先对准移调：现在离这个音色的音域太远，起伏没有放大"
        plain -> "现在听到的是没放大的语调，共振峰和机架没变"
        verdict == VitalityPlan.Verdict.READY -> "平着说还是平的，只放大你本来就有的起伏"
        else -> "点一档就好，共振峰和机架一起配齐；关闭会还原"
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

        /** 它有没有自己的一份机架。 */
        val ownRack: Boolean

        /** 机架的改动会不会记进手机。 */
        val lasting: Boolean

        /** 整套换上：账和参数一次写完，正在变声就当场交过去。 */
        fun wear(t: Tuning, rack: RackMove)
    }

    fun pick(preset: VitalityPreset) {
        val voice = body.voice ?: return
        val now = body.now()
        val worn = ledger.worn(voice.id)
        val bare = (worn?.without(now, body.ownRack) ?: TuningWorn.Bare(now, body.ownRack, rackMoved = false)).let { it.copy(tuning = it.tuning.copy(vitality = 0)) }
        val base = bare.tuning
        val next = base.copy(
            formant = preset.formant, formantExact = true, vitality = preset.strength, rack = preset.rack(base.rack),
        )
        ledger.put(voice.id, preset.name, voice, bare, next, body.lasting && !voice.weights.isNullOrEmpty())
        body.wear(next, RackMove.Wear(next.rack, base.rack.takeIf { bare.ownRack }))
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
        val voice = body.voice ?: return
        val now = body.now()
        val worn = ledger.worn(voice.id)
        if (worn == null) {
            if (now.vitality != 0) body.wear(now.copy(vitality = 0), RackMove.Keep)
            return
        }
        val bare = worn.without(now, body.ownRack)
        ledger.drop(voice.id)
        body.wear(bare.tuning.copy(vitality = 0), bare.move)
    }

    /** 现在是哪一档；拖到了别的地方返回 null，界面写「自定义」。 */
    fun preset(id: String?, strength: Int): VitalityPreset? =
        id?.let { VitalityPreset.byName(ledger.worn(it)?.by) }?.takeIf { it.strength == strength }
}
