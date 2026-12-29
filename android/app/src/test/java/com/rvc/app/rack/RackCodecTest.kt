/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.ClearVoice
import com.rvc.app.EchidnaRack
import com.rvc.app.EchidnaRackPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-205 R01：整台机架存得进、读得回；老的照样读；坏的整份不要。 */
class RackCodecTest {
    /** 每一项都和默认值不一样，漏存一项就会露馅。 */
    private val mine = EchidnaRack.Params(
        masterEnabled = false, gateOn = true, gateThresholdDb = -47.5f, gateReleaseMs = 260f,
        eqOn = true, eqGains = listOf(1.1f, -0.7f, 0.3f, 2.2f, -3.9f),
        compOn = true, compThresholdDb = -19f, compRatio = 4.4f, compMakeupDb = 0.6f,
        highpassOn = false, highpassHz = 133f, reverbOn = true, reverbWetPercent = 21f,
        deesserOn = true, deesserThresholdDb = -36.5f,
        eqHz = listOf(131f, 402f, 1_207f, 2_733f, 9_876f), eqQ = listOf(0.45f, 1.05f, 2.35f, 0.7f, 1.15f),
        deesserHz = 7_150f, deesserMaxCutDb = 6.5f, compAttackMs = 11f, compReleaseMs = 235f, captureHighpassHz = 47f,
    )

    /** v0.9.10 自己写出来的那段文字，一个字都没改。 */
    private val old = "{\"master_enabled\":true,\"gate\":{\"enabled\":true,\"threshold_db\":-47.5,\"release_ms\":260.0}," +
        "\"eq\":{\"enabled\":true,\"bands\":[{\"freq_hz\":120.0,\"gain_db\":1.1,\"q\":0.9},{\"freq_hz\":400.0,\"gain_db\":-0.7,\"q\":0.9}," +
        "{\"freq_hz\":1000.0,\"gain_db\":0.3,\"q\":0.9},{\"freq_hz\":3000.0,\"gain_db\":2.2,\"q\":0.9},{\"freq_hz\":8000.0,\"gain_db\":-3.9,\"q\":0.9}]}," +
        "\"highpass\":{\"enabled\":true,\"frequency_hz\":110.0},\"highpass_hz\":110.0," +
        "\"compressor\":{\"enabled\":true,\"threshold_db\":-19.0,\"ratio\":4.4,\"makeup_gain_db\":0.6}," +
        "\"reverb\":{\"enabled\":true,\"wet_percent\":21.0},\"reverb_wet\":0.21," +
        "\"deesser\":{\"enabled\":true,\"threshold_db\":-36.5,\"frequency_hz\":6500.0,\"max_cut_db\":10.0},\"sample_rate\":48000}"

    @Test fun everythingComesBackExactly() {
        val racks = listOf(mine, mine.copy(captureHighpassHz = null), mine.copy(captureHighpassHz = 0f), EchidnaRack.Params()) +
            EchidnaRackPresets.all.map { it.params } + RackPreset.entries.map { it.on(mine) }
        for (rack in racks) {
            assertEquals(rack, RackCodec.decode(RackCodec.encode(rack)))
            assertEquals("「去闷」打开前记下的那份", rack, ClearVoice.decode(ClearVoice.encode(rack)))
            val prefs = MemoryPrefs()
            save(prefs, rack)
            assertEquals("存进偏好再读", rack, EchidnaRack.fromPreferences(prefs))
        }
    }

    @Test fun theOldFormatStillReadsWithTheOldFixedNumbers() {
        val expected = EchidnaRack.Params(
            masterEnabled = true, gateOn = true, gateThresholdDb = -47.5f, gateReleaseMs = 260f,
            eqOn = true, eqGains = listOf(1.1f, -0.7f, 0.3f, 2.2f, -3.9f),
            compOn = true, compThresholdDb = -19f, compRatio = 4.4f, compMakeupDb = 0.6f,
            highpassOn = true, highpassHz = 110f, reverbOn = true, reverbWetPercent = 21f,
            deesserOn = true, deesserThresholdDb = -36.5f,
        )
        assertEquals(expected, RackCodec.decode(old))
        assertEquals("压缩还是 5 / 100 毫秒，去齿音还是 6.5 kHz、最多 10 dB", listOf(5f, 100f, 6_500f, 10f),
            RackCodec.decode(old)!!.run { listOf(compAttackMs, compReleaseMs, deesserHz, deesserMaxCutDb) })
        assertEquals("空的一份就是默认机架", EchidnaRack.Params(), RackCodec.decode("{}"))
        assertEquals("读回来再写，两代意思一样", expected, RackCodec.decode(RackCodec.encode(expected)))
    }

    /** 老用户升级：偏好里没有新键，读出来的每个数都和以前一样，交给 C++ 的也一样。 */
    @Test fun upgradingChangesNothingForAnExistingRack() {
        val prefs = MemoryPrefs(hashMapOf("rack_enabled" to true, "rack_hpf_on" to true, "rack_hpf_hz" to 110f, "rack_eq_on" to true, "rack_eq2" to -4.5f))
        val rack = EchidnaRack.fromPreferences(prefs)
        assertEquals(EchidnaRack.EQ_HZ to EchidnaRack.EQ_Q, rack.eqHz to rack.eqQ)
        assertNull("高通还是按老规矩两头分", rack.captureHighpassHz)
        assertEquals("麦克风那头 60，变声后 110", 60f to 110f, rack.captureHz to rack.postHz)
        val quiet = rack.copy(highpassHz = 50f)
        assertEquals("不高于 60 的只在麦克风那头", 50f to 0f, quiet.captureHz to quiet.postHz)
        val off = rack.copy(highpassOn = false)
        assertEquals("关着两头都没有", 0f to 0f, off.captureHz to off.postHz)
    }

    @Test fun anythingWrongRefusesTheWholeSet() {
        val good = RackCodec.encode(mine)
        val bands = good.substringAfter("\"bands\":").substringBefore("]") + "]"
        val broken = mapOf(
            "没有" to null, "空的" to "", "不是 JSON" to "机架", "少了半截" to good.dropLast(9), "后面还有东西" to "$good{}",
            "一段均衡都没有" to good.replace(bands, "[]"),
            "只有四段" to good.replace(bands, bands.substringBeforeLast(",{") + "]"),
            "频率次序反了" to good.replace("\"freq_hz\":402.0", "\"freq_hz\":1300.0"),
            "两段同一个频率" to good.replace("\"freq_hz\":402.0", "\"freq_hz\":1207.0"),
            "不是数" to good.replace("\"ratio\":4.4", "\"ratio\":NaN"),
            "写成了文字" to good.replace("\"ratio\":4.4", "\"ratio\":\"4.4\""),
            "写成了空" to good.replace("\"ratio\":4.4", "\"ratio\":null"),
            "超出范围" to good.replace("\"ratio\":4.4", "\"ratio\":0.4"),
            "启动时间太短" to good.replace("\"attack_ms\":11.0", "\"attack_ms\":0.0"),
            "混响两处对不上" to good.replace("\"reverb_wet\":0.21", "\"reverb_wet\":0.12"),
            "高通两处对不上" to good.replace("\"highpass_hz\":133.0", "\"highpass_hz\":80.0"),
            "麦克风那头的高通切到人声了" to good.replace("\"capture_highpass_hz\":47.0", "\"capture_highpass_hz\":90.0"),
            "以后的格式" to good.replace("\"schema\":2", "\"schema\":3"),
            "开关不是开关" to good.replace("\"master_enabled\":false", "\"master_enabled\":0"),
        )
        for ((what, text) in broken) {
            assertTrue("这一条根本没改到：$what", text == null || text != good)
            assertNull(what, RackCodec.decode(text))
        }
    }

    companion object {
        /** 和界面存的是同一组键。 */
        internal fun save(prefs: MemoryPrefs, p: EchidnaRack.Params) {
            val edit = prefs.edit()
                .putBoolean("rack_enabled", p.masterEnabled)
                .putBoolean("rack_hpf_on", p.highpassOn).putFloat("rack_hpf_hz", p.highpassHz)
                .putBoolean("rack_gate_on", p.gateOn).putFloat("rack_gate_th", p.gateThresholdDb).putFloat("rack_gate_rel", p.gateReleaseMs)
                .putBoolean("rack_eq_on", p.eqOn)
                .putBoolean("rack_comp_on", p.compOn).putFloat("rack_comp_th", p.compThresholdDb)
                .putFloat("rack_comp_ratio", p.compRatio).putFloat("rack_comp_makeup", p.compMakeupDb)
                .putBoolean("rack_reverb_on", p.reverbOn).putFloat("rack_reverb_wet", p.reverbWetPercent)
                .putBoolean("rack_deess_on", p.deesserOn).putFloat("rack_deess_th", p.deesserThresholdDb)
            p.eqGains.forEachIndexed { i, g -> edit.putFloat("rack_eq$i", g) }
            EchidnaRack.writeShape(edit, p)
            edit.apply()
        }
    }
}
