/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.nativeengine.PitchBy
import com.rvc.app.nativeengine.VoiceParamDefaults
import com.rvc.app.rack.ProRack
import com.rvc.app.rack.RackCodec
import java.util.Locale
import org.json.JSONObject

/**
 * T-236：韵律的四根细杆，只有 AI 连接能调；都在默认值时和没有它一样。
 *
 * 前三样绕着说话人自己的音高中位算，和语调活力是同一条直线、同一次软膝，见 [VitalityPlan]：
 * 起伏先放大 [rangeScale] 倍（活力再乘在上面），再整体朝目标收拢 [compress] 这么多，1 就是一条平线。
 * [tailLift] 只看声音是不是正在收尾，不用知道说话人多高，见 [TailSense]。
 */
data class Prosody(
    val rangeScale: Float = 1f,
    /** 一句话收尾时抬（正）或压（负）几个半音。 */
    val tailLift: Float = 0f,
    /** 朝哪个音高收拢，Hz；0 = 用音色自己的中心。 */
    val targetHz: Float = 0f,
    val compress: Float = 0f,
) {
    /** 动了起伏或者收拢：要知道说话人平时多高才算得了。 */
    val shapes: Boolean get() = rangeScale != 1f || compress > 0f
    val plain: Boolean get() = this == PLAIN

    /** 收进范围；不是数的当没写。 */
    fun clamped(): Prosody = Prosody(
        rangeScale.within(RANGE, 1f), tailLift.within(TAIL, 0f), if (targetHz > 0f) targetHz.within(TARGET_HZ, 0f) else 0f, compress.within(COMPRESS, 0f),
    )

    companion object {
        val PLAIN = Prosody()
        val RANGE = 0.5f..2f
        val TAIL = -1.5f..2.5f
        val TARGET_HZ = 70f..450f
        val COMPRESS = 0f..1f
        private fun Float.within(range: ClosedFloatingPointRange<Float>, other: Float) = if (isFinite()) coerceIn(range) else other
    }
}

/** T-236：一个音色除了那几项常用参数以外，AI 替它调的细处。 */
data class VoicePro(
    /** 音调在整半音之外再加百分之几个半音，−50…45，一格 5。用户自己动了音调就归零。 */
    val cents: Int = 0,
    /** 用哪个音高算法；平时跟着设置走。 */
    val pitchBy: PitchBy = PitchBy.INHERIT,
    val prosody: Prosody = Prosody.PLAIN,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("cents", cents).put("f0", pitchBy.key).put("range", prosody.rangeScale.plain()).put("tail", prosody.tailLift.plain())
        .put("target", prosody.targetHz.plain()).put("compress", prosody.compress.plain())

    /** 给人看的一行；都没动是空的。 */
    fun say(): String = listOfNotNull(
        "音调微调 ${signed(cents / 100f)}".takeIf { cents != 0 },
        pitchBy.takeIf { it != PitchBy.INHERIT }?.let { "用${it.core?.label ?: "自动选的"}听音高" },
        "起伏 ×${number(prosody.rangeScale)}".takeIf { prosody.rangeScale != 1f },
        "句尾 ${signed(prosody.tailLift)} 半音".takeIf { prosody.tailLift != 0f },
        "往${if (prosody.targetHz > 0f) " ${prosody.targetHz.toInt()} Hz " else "中间"}收拢 ${Math.round(prosody.compress * 100)}%".takeIf { prosody.compress > 0f },
        "目标 ${prosody.targetHz.toInt()} Hz（还没往那边收）".takeIf { prosody.targetHz > 0f && prosody.compress == 0f },
    ).joinToString("、")

    companion object {
        val NONE = VoicePro()
        const val STEP = 0.05f
        private const val GRID = 20

        /** 音调拆成整半音和零头。 */
        fun split(tone: Float): Pair<Int, Int> {
            val limit = VoiceParamDefaults.PITCH_LIMIT
            val steps = Math.round(tone.coerceIn(-limit, limit) * GRID)
            val whole = Math.round(steps / GRID.toFloat())
            return whole to steps * (100 / GRID) - whole * 100
        }

        /** 有一处不对就整份不要。 */
        fun decode(text: String?): VoicePro? = runCatching { of(JSONObject(text ?: return null)) }.getOrNull()

        fun of(from: JSONObject): VoicePro {
            fun number(name: String) = from.getDouble(name).toFloat()
            val made = VoicePro(
                from.getInt("cents"), requireNotNull(PitchBy.named(from.getString("f0"))), Prosody(number("range"), number("tail"), number("target"), number("compress")),
            )
            require(made.cents in -50..45 && made.cents % (100 / GRID) == 0 && made.prosody == made.prosody.clamped())
            return made
        }

        private fun Float.plain(): Double = toString().toDouble()
        private fun number(v: Float) = String.format(Locale.US, "%.2f", v)
        private fun signed(v: Float) = String.format(Locale.US, "%+.2f", v)
    }
}

/** 关掉免夹嗓：活力回到 0，AI 另外加的起伏也一起收走。 */
internal fun Tuning.calm(): Tuning = copy(vitality = 0, pro = pro.copy(prosody = Prosody.PLAIN))

/** T-236：配方码 `WV1.` 的写法定死了，写不下的这几样另外带着走。 */
internal data class TuningExtra(val pro: VoicePro, val rack: ProRack?) {
    fun on(t: Tuning): Tuning = t.copy(pro = pro, rack = t.rack.copy(pro = rack))

    fun encode(): String = JSONObject().put("voice", pro.toJson()).also { o -> rack?.let { o.put("rack", JSONObject(it.toJson())) } }.toString()

    companion object {
        /** 配方码全写得下就是 null。总开关关着时机架听不见，和配方码一样当没有。 */
        fun of(t: Tuning): TuningExtra? = TuningExtra(t.pro, t.rack.pro.takeIf { t.rack.masterEnabled }).takeIf { it.pro != VoicePro.NONE || it.rack != null }

        /** 去掉这几样，剩下的配方码写得下。 */
        fun bare(t: Tuning): Tuning = t.copy(pro = VoicePro.NONE, rack = t.rack.copy(pro = null))

        fun decode(text: String): TuningExtra? = runCatching {
            val from = JSONObject(text)
            require(from.keys().asSequence().all { it == "voice" || it == "rack" })
            TuningExtra(VoicePro.of(from.getJSONObject("voice")), if (from.has("rack")) requireNotNull(RackCodec.decodePro(from.getJSONObject("rack").toString())) else null)
        }.getOrNull()
    }
}
