/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import kotlin.math.abs

/** 一段均衡管的是一个峰，还是往低处、往高处整片抬压。次序与 whale_dsp_rack.hpp 的 BandShape 一致。 */
enum class BandShape(val key: String) {
    PEAK("peak"),
    LOW_SHELF("lowshelf"),
    HIGH_SHELF("highshelf"),
}

/** 均衡里的一段。 */
data class Band(val hz: Float, val gainDb: Float, val q: Float, val shape: BandShape = BandShape.PEAK)

/** 谐波激励：把 [hz] 以上那一截轻轻推出几次谐波，再混一点回去。[drive] 和 [mix] 都是百分数。 */
data class Exciter(val hz: Float = 6_000f, val drive: Float = 30f, val mix: Float = 20f)

/**
 * T-236：机架页上没有的那几样，只有「AI 连接」会写。没有它的机架和以前一个数都不差。
 *
 * @param bands 空 = 用机架页上那五段；不空就整个换成这几段，最多十段，不分先后。
 * @param exciter null = 关。
 * @param kneeDb 压缩的拐弯有多软。
 */
data class ProRack(val bands: List<Band> = emptyList(), val exciter: Exciter? = null, val kneeDb: Float = KNEE_DB) {
    fun toJson(): String = buildString {
        append("{\"bands\":[")
        bands.joinTo(this, ",") { "{\"freq_hz\":${it.hz},\"gain_db\":${it.gainDb},\"q\":${it.q},\"type\":\"${it.shape.key}\"}" }
        append("],")
        exciter?.let { append("\"exciter\":{\"enabled\":true,\"freq_hz\":${it.hz},\"drive\":${it.drive},\"mix\":${it.mix}},") }
        append("\"knee_db\":$kneeDb}")
    }

    /** 有哪几样，写给用户看。 */
    internal fun say(): String = listOfNotNull(
        " ${bands.size} 段均衡".takeIf { bands.isNotEmpty() }, "谐波激励".takeIf { exciter != null }, "压缩软拐弯".takeIf { kneeDb != KNEE_DB },
    ).joinToString("、")

    companion object {
        /** 压缩原来写死的软拐弯。 */
        const val KNEE_DB = 6f
    }
}

/** 专业的那几样能调到哪里。 */
internal object ProLimits {
    const val BANDS = 10
    val HZ = 40f..16_000f
    val GAIN_DB = -12f..12f
    val Q = 0.4f..10f
    val AIR_HZ = 2_000f..10_000f
    val DRIVE = 0f..100f
    val MIX = 0f..50f
    val KNEE_DB = 0f..12f
}

/** 现在管用的是哪几段。 */
internal fun EchidnaRack.Params.bands(): List<Band> = proBands ?: eqHz.indices.map { Band(eqHz[it], eqGains[it], eqQ[it]) }

/** 改专业的那几样；改完和没有一样，就是没有。 */
internal fun EchidnaRack.Params.withPro(change: (ProRack) -> ProRack): EchidnaRack.Params =
    copy(pro = change(pro ?: ProRack()).takeIf { it != ProRack() })

/** 回到机架页上的五段；那五段还是换掉之前的数。 */
internal fun EchidnaRack.Params.fiveBands(): EchidnaRack.Params = if (proBands == null) this else withPro { it.copy(bands = emptyList()) }

/**
 * 均衡整个换成 [bands]。机架页那五个圆点摆得下的就记成五段，手上照样拖得动；摆不下的才归 [ProRack]。
 * 旧的五段里本来就超出范围的那一段，没动它就不算摆不下。
 */
internal fun EchidnaRack.Params.withBands(bands: List<Band>): EchidnaRack.Params {
    val was = if (proBands == null) bands() else null
    val five = bands.size == EqLimits.HZ.size &&
        bands.indices.all { EqLimits.holds(it, bands[it]) || bands[it] == was?.get(it) } &&
        bands.zipWithNext().all { (low, high) -> high.hz >= low.hz * EqLimits.APART }
    if (!five) return withPro { it.copy(bands = bands) }
    return fiveBands().copy(eqHz = bands.map { it.hz }, eqGains = bands.map { it.gainDb }, eqQ = bands.map { it.q })
}

/** 第 [band] 段能不能就这样摆在机架页上。 */
private fun EqLimits.holds(band: Int, one: Band): Boolean =
    one.shape == BandShape.PEAK && one.hz in HZ[band] && abs(one.gainDb) <= GAIN_DB && one.q in Q_MIN..Q_MAX
