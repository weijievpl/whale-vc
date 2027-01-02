/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.rack.RackCodec
import org.json.JSONArray
import org.json.JSONObject

/** 一整台机架写成一行字、再读回来（纯 JVM）。[KEPT_KEY] 是「自然清亮（去闷）」打开之前的样子。 */
internal object ClearVoice {
    const val KEPT_KEY = "rack_before_clear"

    fun encode(p: EchidnaRack.Params): String = JSONObject()
        .put("on", p.masterEnabled)
        .put("gate", p.gateOn).put("gateDb", p.gateThresholdDb.toDouble()).put("gateMs", p.gateReleaseMs.toDouble())
        .put("eq", p.eqOn).put("eqDb", numbers(p.eqGains))
        .put("comp", p.compOn).put("compDb", p.compThresholdDb.toDouble()).put("compRatio", p.compRatio.toDouble()).put("makeupDb", p.compMakeupDb.toDouble())
        .put("hpf", p.highpassOn).put("hpfHz", p.highpassHz.toDouble())
        .put("reverb", p.reverbOn).put("wet", p.reverbWetPercent.toDouble())
        .put("deess", p.deesserOn).put("deessDb", p.deesserThresholdDb.toDouble())
        // T-205 多出来的几项。上一版记下的没有它们，读的时候就按原来写死的数。
        .put("v", EchidnaRack.SCHEMA)
        .put("eqHz", numbers(p.eqHz)).put("eqQ", numbers(p.eqQ))
        .put("deessHz", p.deesserHz.toDouble()).put("deessCut", p.deesserMaxCutDb.toDouble())
        .put("attackMs", p.compAttackMs.toDouble()).put("releaseMs", p.compReleaseMs.toDouble())
        .also { o -> p.captureHighpassHz?.let { o.put("capHz", it.toDouble()) } }
        .also { o -> p.pro?.let { o.put("pro", it.toJson()) } }
        .toString()

    private fun numbers(values: List<Float>) = JSONArray().also { a -> values.forEach { a.put(it.toDouble()) } }

    /** 缺一项、坏一项都当没有，不拼一台半新半旧的机架出来。 */
    fun decode(text: String?): EchidnaRack.Params? = runCatching {
        val o = JSONObject(text ?: return null)
        fun number(key: String): Float = o.getDouble(key).toFloat().also { require(it.isFinite()) }
        fun five(key: String): List<Float> = o.getJSONArray(key).let { a -> List(a.length()) { a.getDouble(it).toFloat() } }
            .also { list -> require(list.size == 5 && list.all { it.isFinite() }) }
        val gains = five("eqDb")
        val old = EchidnaRack.Params(
            masterEnabled = o.getBoolean("on"),
            gateOn = o.getBoolean("gate"), gateThresholdDb = number("gateDb"), gateReleaseMs = number("gateMs"),
            eqOn = o.getBoolean("eq"), eqGains = gains,
            compOn = o.getBoolean("comp"), compThresholdDb = number("compDb"), compRatio = number("compRatio"), compMakeupDb = number("makeupDb"),
            highpassOn = o.getBoolean("hpf"), highpassHz = number("hpfHz"),
            reverbOn = o.getBoolean("reverb"), reverbWetPercent = number("wet"),
            deesserOn = o.getBoolean("deess"), deesserThresholdDb = number("deessDb"),
        )
        if (!o.has("v")) old else old.copy(
            eqHz = five("eqHz"), eqQ = five("eqQ"),
            deesserHz = number("deessHz"), deesserMaxCutDb = number("deessCut"),
            compAttackMs = number("attackMs"), compReleaseMs = number("releaseMs"),
            captureHighpassHz = if (o.has("capHz")) number("capHz") else null,
            pro = if (o.has("pro")) requireNotNull(RackCodec.decodePro(o.getString("pro"))) else null,
        )
    }.getOrNull()
}
