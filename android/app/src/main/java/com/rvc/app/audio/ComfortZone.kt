/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.RoleReferenceStore.Reference
import com.rvc.app.RoleReferenceStore.Source
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/** 「按角色音域使用」：这个音色上用户怎么选的。 */
internal enum class ZoneChoice(val id: String?) {
    /** 没选过：贴着「角色」标签的跟，别的不跟。 */
    AUTO(null),
    FOLLOW("on"),
    FREE("off"),
    ;

    companion object {
        /** 存在每个音色自己的参数里，见 [TuningLedger.key]。 */
        const val KEY = "zone"
        fun byId(id: String?): ZoneChoice = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

/**
 * T-219：要不要把说话人的起伏收进这个音色顺口的那一段（C2），不收的话差在哪。
 * 实时变声、试衣间、文件转换都从 [of] 拿，听到的才是同一回事。不按音高高低猜这是什么音色。
 */
internal data class ComfortZone(val gate: Gate, val config: PitchRangeMapper.Config? = null, val hz: Float? = null, val source: Source = Source.NONE) {
    enum class Gate {
        /** 开发者选项里关着。 */
        OFF,

        /** 用户在这个音色上不要它。 */
        DECLINED,

        /** 模型不能移调。 */
        NO_PITCH,

        /** 全音域模型，默认自由发挥。 */
        ROAMING,

        /** 没贴「角色」标签，也没说要跟。 */
        OPTIONAL,
        NO_PROFILE,
        NO_REFERENCE,

        /** 参考音高是给另一个模型定的。 */
        MISMATCH,
        READY,
    }

    companion object {
        fun of(
            on: Boolean, choice: ZoneChoice, pitched: Boolean, kind: ModelVoiceCard.Kind, profile: VoiceProfile?, reference: Reference, weights: Set<String>,
        ): ComfortZone {
            val gate = when {
                !on -> Gate.OFF
                choice == ZoneChoice.FREE -> Gate.DECLINED
                !pitched -> Gate.NO_PITCH
                choice == ZoneChoice.AUTO && kind == ModelVoiceCard.Kind.FULL_RANGE -> Gate.ROAMING
                choice == ZoneChoice.AUTO && !ModelVoiceCard.defaults(kind).lockComfortZone -> Gate.OPTIONAL
                profile == null -> Gate.NO_PROFILE
                !reference.known -> Gate.NO_REFERENCE
                !reference.fits(weights) -> Gate.MISMATCH
                else -> Gate.READY
            }
            if (gate != Gate.READY || profile == null) return ComfortZone(gate)
            val config = PitchRangeMapper.Config(profile.f0P10, profile.f0P50, profile.f0P90, reference.hz)
            // 声纹里的数对不上（高低颠倒之类）：等于没有声纹，要重录。
            return if (config.isValid()) ComfortZone(gate, config, reference.hz, reference.source) else ComfortZone(Gate.NO_PROFILE)
        }
    }
}

/** 引擎真正拿来用的那一份：哪个音色、第几版、收到哪里（null = 没在收）。[on] = 这次开始变声时开关是不是开着。 */
internal data class ZoneReceipt(val roleKey: String, val rev: Long, val centerHz: Float?, val on: Boolean)

/** 音域这一行写什么、给什么按钮。没有引擎回执，绝不说「已生效」。 */
internal data class ZoneLine(val text: String, val action: Action? = null) {
    enum class Action(val label: String) {
        FOLLOW("按角色音域使用"),
        RELEASE("不限制"),
        MEASURE("重新核对"),
    }

    companion object {
        /** [sent] 是最近发出去的那一份，[got] 是引擎的回执。 */
        fun of(zone: ComfortZone, live: Boolean, sent: RoleRange?, got: ZoneReceipt?): ZoneLine = when (zone.gate) {
            ComfortZone.Gate.OFF -> ZoneLine("开发者选项里的「音域映射总开关」关着")
            ComfortZone.Gate.DECLINED -> ZoneLine("自由发挥，不限制高低", Action.FOLLOW)
            ComfortZone.Gate.NO_PITCH -> ZoneLine("这个音色不能移调，用不上")
            ComfortZone.Gate.ROAMING -> ZoneLine("全音域 · 自由发挥", Action.FOLLOW)
            ComfortZone.Gate.OPTIONAL -> ZoneLine("没有限制，喊得太高可能破音", Action.FOLLOW)
            ComfortZone.Gate.NO_PROFILE -> ZoneLine("先录一次我的音高")
            ComfortZone.Gate.NO_REFERENCE -> ZoneLine("还缺这个音色的参考音高")
            ComfortZone.Gate.MISMATCH -> ZoneLine("参考音高是给换掉的那个模型定的", Action.MEASURE)
            ComfortZone.Gate.READY -> ZoneLine(ready(zone, live, sent, got), Action.RELEASE)
        }

        private fun ready(zone: ComfortZone, live: Boolean, sent: RoleRange?, got: ZoneReceipt?): String {
            val what = "${zone.hz?.roundToInt()} Hz · ${zone.source.title}"
            return when {
                !live -> "$what，开始变声后生效"
                sent == null || got == null || got.roleKey != sent.roleKey -> "$what，正在换上"
                !got.on -> "$what，下次开启生效"
                got.rev < sent.rev || got.centerHz == null -> "$what，正在换上"
                else -> "已生效 · $what"
            }
        }
    }
}

/**
 * 「我 103 Hz → 模型 206 Hz · 建议 +12 半音 / 共振峰 +0.60」。只是个起点：共振峰该多少，光看音高定不下来。
 * [left] = 按整半音移完，离得还有几音分；[reachable] = false 是差得太多，两头够不着，不给一键套用。
 */
internal data class PitchAdvice(val userHz: Float, val modelHz: Float, val pitch: Int, val formant: Float, val left: Int, val reachable: Boolean) {
    val line: String get() =
        "我 ${userHz.roundToInt()} Hz → 模型 ${modelHz.roundToInt()} Hz · 建议 ${signed(pitch)} 半音 / 共振峰 ${com.rvc.app.BusHomeCopy.signedHundredths(formant)}"

    val note: String get() = when {
        !reachable -> "差得太多，移到头也对不准，换一个音色更合适"
        left == 0 -> "正好对准"
        else -> "移完还差 ${abs(left)} 音分，听不太出来"
    }

    /** 照建议换上音调和共振峰，AI 加的零头不留；别的不动。 */
    fun on(now: Tuning): Tuning = now.copy(pitch = pitch, formant = formant, formantExact = true, pro = now.pro.copy(cents = 0))

    /** 现在听到的就是这样，不用再点。[auto] = 开着「共振峰自动补偿」，那一份也算在里头。 */
    fun inUse(now: Tuning, auto: Boolean): Boolean = now.pitch == pitch && now.pro.cents == 0 && TuningWorn.close(RecipeFit.heardFormant(now, auto), formant)

    companion object {
        fun of(userHz: Float?, modelHz: Float?): PitchAdvice? {
            val pitch = ModelVoiceCard.pitchTo(userHz, modelHz) ?: return null
            if (userHz == null || modelHz == null) return null
            val exact = 12f * ln(modelHz / userHz) / ln(2f)
            return PitchAdvice(userHz, modelHz, pitch, TuningAdvisor.formantFor(pitch), ((exact - pitch) * 100).roundToInt(), exact.roundToInt() in -24..24)
        }

        private fun signed(v: Int) = com.rvc.app.BusHomeCopy.signed(v)
    }
}
