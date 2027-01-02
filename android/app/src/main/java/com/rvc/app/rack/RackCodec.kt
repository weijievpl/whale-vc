/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import com.rvc.app.StrictJson
import kotlin.math.abs

/**
 * T-205：整台机架存成一段文字，再读回来（纯 JVM）。写的就是送给 C++ 的那份格式（schema 2）。
 *
 * 上一版写的没有 schema，缺的几项按当时写死的数补上。有一处不对就整份不要：数字坏了、超出范围、频率次序乱了、
 * 同一个意思写了两遍却对不上，都不猜，调用方继续用原来的。
 */
internal object RackCodec {
    fun encode(p: EchidnaRack.Params): String = p.toJson()

    fun decode(text: String?): EchidnaRack.Params? = runCatching {
        val json = StrictJson(text ?: return null)
        val root = Table(json.read() as Map<*, *>)
        require(text.substring(json.end).isBlank())
        require(root.map["schema"].let { it == null || it == 1L || it == EchidnaRack.SCHEMA.toLong() })
        val plain = EchidnaRack.Params()
        val gate = root.table("gate")
        val eq = root.table("eq")
        val highpass = root.table("highpass")
        val comp = root.table("compressor")
        val deesser = root.table("deesser")
        val reverb = root.table("reverb")

        val bands = if ("bands" in eq.map) (eq.map["bands"] as List<*>).map { Table(it as Map<*, *>) } else null
        require(bands == null || bands.size == EchidnaRack.EQ_HZ.size)
        val hz = EchidnaRack.EQ_HZ.indices.map { bands?.get(it)?.number("freq_hz", EchidnaRack.EQ_HZ[it], 10f..21_600f) ?: EchidnaRack.EQ_HZ[it] }
        require(hz.zipWithNext().all { (low, high) -> low < high })

        val highpassHz = highpass.number("frequency_hz", plain.highpassHz, 10f..2_000f)
        require(root.number("highpass_hz", highpassHz, 10f..2_000f) == highpassHz)
        val wet = reverb.number("wet_percent", plain.reverbWetPercent, 0f..50f)
        require(abs(root.number("reverb_wet", wet / 100f, 0f..0.5f) - wet / 100f) < 1e-4f)

        EchidnaRack.Params(
            masterEnabled = root.flag("master_enabled", plain.masterEnabled),
            gateOn = gate.flag("enabled", plain.gateOn),
            gateThresholdDb = gate.number("threshold_db", plain.gateThresholdDb, -90f..0f),
            gateReleaseMs = gate.number("release_ms", plain.gateReleaseMs, EchidnaRack.GATE_RELEASE_MIN_MS..EchidnaRack.GATE_RELEASE_MAX_MS),
            eqOn = eq.flag("enabled", plain.eqOn),
            eqGains = EchidnaRack.EQ_HZ.indices.map { bands?.get(it)?.number("gain_db", 0f, -24f..24f) ?: 0f },
            compOn = comp.flag("enabled", plain.compOn),
            compThresholdDb = comp.number("threshold_db", plain.compThresholdDb, -60f..0f),
            compRatio = comp.number("ratio", plain.compRatio, 1f..20f),
            compMakeupDb = comp.number("makeup_gain_db", plain.compMakeupDb, -24f..24f),
            highpassOn = highpass.flag("enabled", plain.highpassOn),
            highpassHz = highpassHz,
            reverbOn = reverb.flag("enabled", plain.reverbOn),
            reverbWetPercent = wet,
            deesserOn = deesser.flag("enabled", plain.deesserOn),
            deesserThresholdDb = deesser.number("threshold_db", plain.deesserThresholdDb, -60f..0f),
            eqHz = hz,
            eqQ = EchidnaRack.EQ_Q.indices.map { bands?.get(it)?.number("q", EchidnaRack.EQ_Q[it], 0.1f..10f) ?: EchidnaRack.EQ_Q[it] },
            deesserHz = deesser.number("frequency_hz", plain.deesserHz, 2_000f..12_000f),
            deesserMaxCutDb = deesser.number("max_cut_db", plain.deesserMaxCutDb, 0f..24f),
            compAttackMs = comp.number("attack_ms", plain.compAttackMs, 1f..500f),
            compReleaseMs = comp.number("release_ms", plain.compReleaseMs, 1f..5_000f),
            captureHighpassHz = if ("capture_highpass_hz" in root.map) root.number("capture_highpass_hz", 0f, 0f..EchidnaRack.PRE_HIGHPASS_MAX_HZ) else null,
            pro = if ("pro" in root.map) proOf(root.table("pro")) else null,
        )
    }.getOrNull()

    /** 只有专业的那几样；偏好里单独存着一份。 */
    fun decodePro(text: String?): ProRack? = runCatching {
        val json = StrictJson(text ?: return null)
        val root = Table(json.read() as Map<*, *>)
        require(text.substring(json.end).isBlank())
        proOf(root)
    }.getOrNull()

    private fun proOf(root: Table): ProRack {
        val bands = (root.map["bands"] as List<*>).map { Table(it as Map<*, *>) }
        require(bands.size <= ProLimits.BANDS)
        val exciter = if ("exciter" in root.map) root.table("exciter") else null
        return ProRack(
            bands = bands.map { band ->
                Band(
                    band.must("freq_hz", ProLimits.HZ), band.must("gain_db", ProLimits.GAIN_DB), band.must("q", ProLimits.Q),
                    BandShape.entries.first { it.key == band.map["type"] },
                )
            },
            exciter = exciter?.let {
                require(it.map["enabled"] == true)
                Exciter(it.must("freq_hz", ProLimits.AIR_HZ), it.must("drive", ProLimits.DRIVE), it.must("mix", ProLimits.MIX))
            },
            kneeDb = root.must("knee_db", ProLimits.KNEE_DB),
        )
    }

    /** 没写 = 用默认的；写了就得是对的。 */
    private class Table(val map: Map<*, *>) {
        fun table(key: String): Table = Table(if (key in map) map[key] as Map<*, *> else emptyMap<String, Any?>())

        fun flag(key: String, otherwise: Boolean): Boolean = if (key in map) map[key] as Boolean else otherwise

        fun number(key: String, otherwise: Float, range: ClosedFloatingPointRange<Float>): Float {
            if (key !in map) return otherwise
            return must(key, range)
        }

        fun must(key: String, range: ClosedFloatingPointRange<Float>): Float = (map[key] as Number).toFloat().also { require(it in range) }
    }
}
