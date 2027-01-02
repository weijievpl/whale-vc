/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sign

/** 这台机架配方里写不下。[why] 直接给用户看。 */
internal class PostRackUnfit(val why: String) : Exception(why)

/**
 * T-219：变声后那一级，按配方的刻度写成整数；关着的就是没有。麦克风那一头（噪声门、收麦滤低频）和总开关都不在里面。
 * 两台机架这一份相等，变声后听起来就一样。
 */
internal data class PostRack(
    /** Hz；0 = 关。 */
    val highpass: Int = 0,
    val eq: List<EqBand>? = null,
    val soften: Soften? = null,
    val squeeze: Squeeze? = null,
    /** 混响百分比；0 = 关。 */
    val room: Int = 0,
) {
    /** 增益一格 0.1 dB，Q 一格 0.01。 */
    data class EqBand(val hz: Int, val gain: Int, val q: Int)

    /** 去齿音。门限和最多收多少都是一格 0.5 dB。 */
    data class Soften(val hz: Int, val at: Int, val most: Int)

    /** 压缩。门限一格 0.5 dB，压缩比和补偿一格 0.1，时间一格 1 毫秒。 */
    data class Squeeze(val at: Int, val ratio: Int, val attack: Int, val release: Int, val lift: Int)

    /** 变声后什么都不加。 */
    val bypass: Boolean get() = this == BYPASS

    /** 每个数都在能调的范围里，频率一段比一段高。解码以后也用这一条查。 */
    fun fits(): Boolean = (highpass == 0 || highpass in HIGHPASS) &&
        (eq == null || eq.size == EQ_HZ.size && eq.indices.all { eq[it].hz in EQ_HZ[it] && eq[it].gain in GAIN && eq[it].q in Q } &&
            eq.zipWithNext().all { (low, high) -> apart(low.hz, high.hz) }) &&
        (soften == null || soften.hz in SOFTEN_HZ && soften.at in SOFTEN_AT && soften.most in SOFTEN_MOST) &&
        (squeeze == null || squeeze.at in SQUEEZE_AT && squeeze.ratio in SQUEEZE_RATIO && squeeze.attack in SQUEEZE_ATTACK &&
            squeeze.release in SQUEEZE_RELEASE && squeeze.lift in SQUEEZE_LIFT) &&
        room in 0..ROOM_MOST

    /** 装到 [live] 变声后的那一级上；麦克风那一头和总开关还是 [live] 的。关着的几样填默认的数。 */
    fun on(live: EchidnaRack.Params): EchidnaRack.Params {
        val plain = EchidnaRack.Params()
        return live.split().copy(
            highpassOn = highpass > 0, highpassHz = if (highpass > 0) highpass.toFloat() else plain.highpassHz,
            eqOn = eq != null,
            eqHz = eq?.map { it.hz.toFloat() } ?: plain.eqHz,
            eqGains = eq?.map { it.gain / 10f } ?: plain.eqGains,
            eqQ = eq?.map { it.q / 100f } ?: plain.eqQ,
            deesserOn = soften != null,
            deesserHz = soften?.hz?.toFloat() ?: plain.deesserHz,
            deesserThresholdDb = soften?.let { it.at / 2f } ?: plain.deesserThresholdDb,
            deesserMaxCutDb = soften?.let { it.most / 2f } ?: plain.deesserMaxCutDb,
            compOn = squeeze != null,
            compThresholdDb = squeeze?.let { it.at / 2f } ?: plain.compThresholdDb,
            compRatio = squeeze?.let { it.ratio / 10f } ?: plain.compRatio,
            compAttackMs = squeeze?.attack?.toFloat() ?: plain.compAttackMs,
            compReleaseMs = squeeze?.release?.toFloat() ?: plain.compReleaseMs,
            compMakeupDb = squeeze?.let { it.lift / 10f } ?: plain.compMakeupDb,
            reverbOn = room > 0, reverbWetPercent = if (room > 0) room.toFloat() else plain.reverbWetPercent,
            pro = null,
        )
    }

    companion object {
        val BYPASS = PostRack()

        // 范围就是机架页滑杆的范围（见 RackKnobs、EqLimits），换成这里的刻度。
        val HIGHPASS = 61..160
        val EQ_HZ = listOf(50..220, 180..650, 600..1_800, 1_600..5_000, 4_500..14_000)
        val GAIN = -60..60
        val Q = 40..300
        val SOFTEN_HZ = 4_000..9_500
        val SOFTEN_AT = -90..-30
        val SOFTEN_MOST = 0..20
        val SQUEEZE_AT = -80..-20
        val SQUEEZE_RATIO = 10..50
        val SQUEEZE_ATTACK = 1..40
        val SQUEEZE_RELEASE = 40..400
        val SQUEEZE_LIFT = 0..40
        const val ROOM_MOST = 20

        /** 高的那一段至少是低的 1.12 倍。 */
        private fun apart(low: Int, high: Int): Boolean = high * 100 >= low * 112

        /** 现在听到的那一级。有一项写不下就抛 [PostRackUnfit]，不替用户收回来。 */
        fun of(live: EchidnaRack.Params): PostRack {
            if (!live.masterEnabled) return BYPASS
            val p = live.split()
            // 配方的写法已经定死了，里面没有这几样的位置。
            val pro = p.pro?.let { it.copy(bands = if (p.eqOn) it.bands else emptyList(), kneeDb = if (p.compOn) it.kneeDb else ProRack.KNEE_DB) }
            if (pro != null && pro != ProRack()) throw PostRackUnfit("AI 给这个音色加了${pro.say()}，配方里写不下，先在机架页去掉")
            val room = if (p.reverbOn) step(p.reverbWetPercent, 1f, 0..ROOM_MOST, "混响") else 0
            return PostRack(
                highpass = if (p.postHz > 0f) step(p.postHz, 1f, HIGHPASS, "低频切除") else 0,
                eq = if (p.eqOn) bands(p) else null,
                soften = if (!p.deesserOn) null else Soften(
                    step(p.deesserHz, 1f, SOFTEN_HZ, "去齿音"),
                    step(p.deesserThresholdDb, 2f, SOFTEN_AT, "去齿音"),
                    step(p.deesserMaxCutDb, 2f, SOFTEN_MOST, "去齿音"),
                ),
                squeeze = if (!p.compOn) null else Squeeze(
                    step(p.compThresholdDb, 2f, SQUEEZE_AT, "压缩"),
                    step(p.compRatio, 10f, SQUEEZE_RATIO, "压缩"),
                    step(p.compAttackMs, 1f, SQUEEZE_ATTACK, "压缩"),
                    step(p.compReleaseMs, 1f, SQUEEZE_RELEASE, "压缩"),
                    step(p.compMakeupDb, 10f, SQUEEZE_LIFT, "压缩"),
                ),
                room = room,
            )
        }

        /** 变声后那一级从 [from] 换到 [to]，听起来动了哪几样；差不到配方一格的不算。写不进配方的机架也比得了。 */
        fun moved(from: EchidnaRack.Params, to: EchidnaRack.Params): List<String> = cells(from).zip(cells(to)).mapNotNull { (a, b) ->
            when {
                a.steps == b.steps -> null
                a.say == b.say -> "${a.name}的数值不同"
                else -> "${a.name} ${a.say} → ${b.say}"
            }
        }

        /** 一样效果和它的刻度；[steps] 空 = 关着。 */
        private class Cell(val name: String, val steps: List<Int?>, on: String) {
            val say = if (steps.isEmpty()) "关" else on
        }

        private fun cells(live: EchidnaRack.Params): List<Cell> {
            val p = live.split()
            fun cell(name: String, on: Boolean, vararg steps: Int?, say: String = "开") = Cell(name, if (p.masterEnabled && on) steps.toList() else emptyList(), say)
            val low = steps(p.postHz, 1f)
            val wet = steps(p.reverbWetPercent, 1f)
            val air = p.pro?.exciter
            return listOf(
                cell("低频切除", p.postHz > 0f, low, say = "$low Hz"),
                cell("均衡", p.eqOn, *p.bands().flatMap { listOf(steps(it.hz, 1f), steps(it.gainDb, 10f), steps(it.q, 100f), it.shape.ordinal) }.toTypedArray()),
                cell("去齿音", p.deesserOn, steps(p.deesserHz, 1f), steps(p.deesserThresholdDb, 2f), steps(p.deesserMaxCutDb, 2f)),
                cell(
                    "压缩", p.compOn, steps(p.compThresholdDb, 2f), steps(p.compRatio, 10f), steps(p.compAttackMs, 1f),
                    steps(p.compReleaseMs, 1f), steps(p.compMakeupDb, 10f), steps(p.pro?.kneeDb ?: ProRack.KNEE_DB, 10f),
                ),
                cell("谐波激励", air != null && air.mix > 0f, *listOf(air?.hz, air?.drive, air?.mix).map { steps(it ?: 0f, 1f) }.toTypedArray()),
                cell("混响", p.reverbOn && wet != 0, wet, say = "$wet%"),
            )
        }

        private fun bands(p: EchidnaRack.Params): List<EqBand> {
            var under = 0
            return EQ_HZ.indices.map { i ->
                val name = "均衡第 ${i + 1} 段"
                var hz = step(p.eqHz[i], 1f, EQ_HZ[i], name)
                // 拖到贴着左边那一段时频率带小数，取整以后可能差不到 1 Hz：往上让一格。
                if (under > 0 && !apart(under, hz)) hz++
                if (under > 0 && !apart(under, hz) || hz !in EQ_HZ[i]) throw PostRackUnfit("${name}和旁边的靠得太近，配方里写不下")
                under = hz
                EqBand(hz, step(p.eqGains[i], 10f, GAIN, name), step(p.eqQ[i], 100f, Q, name))
            }
        }

        private fun step(value: Float, scale: Float, range: IntRange, name: String): Int =
            steps(value, scale)?.takeIf { it in range } ?: throw PostRackUnfit("${name}超出了配方能写的范围，先在机架页调回来")

        /** 乘上刻度再取整，正好一半的往远离 0 的那头走；不是数返回 null。 */
        fun steps(value: Float, scale: Float): Int? {
            val v = value.toDouble() * scale
            if (!v.isFinite() || abs(v) > 1e6) return null
            // 0.285 这样的数在 Float 里差一点点，先对齐到万分之一格再取整。
            return (sign(v) * floor(abs(Math.round(v * 1e4) / 1e4) + 0.5)).toInt()
        }
    }
}
