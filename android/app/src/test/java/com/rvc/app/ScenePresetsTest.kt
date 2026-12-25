/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.EchidnaRackPresets.Id
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 声学 B3：「音色搭子」场景预设 v2（男变女 / 女变男 / 降电音 / 播音 / 老人 / 童声），文案诚实，推荐参数不静默覆盖。 */
class ScenePresetsTest {

    private fun preset(id: Id) = EchidnaRackPresets.all.first { it.id == id }
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun sixScenesCarryValidVoiceHintsWithinTheTwoXGainCap() {
        val scenes = EchidnaRackPresets.scenes.map { it.id }
        assertEquals(listOf(Id.M2F, Id.F2M, Id.CLEAN, Id.ANCHOR, Id.ELDER, Id.CHILD), scenes)
        for (p in EchidnaRackPresets.all) {
            assertTrue("${p.id} 校验通过（总增益 ≤ 2 倍、推荐参数在合法范围）", EchidnaRackPresets.validate(p))
            assertTrue("${p.id} 有一句人话副标题", p.subtitle.isNotBlank())
        }
        assertNull("纯机架预设没有推荐音色参数", preset(Id.GAME_NOISE).voice)
    }

    @Test
    fun eachSceneShapesTheConvertedVoiceInTheRightDirection() {
        val m2f = preset(Id.M2F)
        val m2fVoice = m2f.voice!!
        assertTrue("男变女：向上移调", m2fVoice.pitchMin > 0)
        assertTrue("去闷：120 / 400Hz 下压、3kHz 提亮", m2f.params.eqGains[1] < 0f && m2f.params.eqGains[3] > 0f)
        assertTrue("提亮后去齿音", m2f.params.deesserOn)
        val f2m = preset(Id.F2M)
        assertTrue("女变男：向下移调、加厚低频、收高频", f2m.voice!!.pitchMax < 0 && f2m.params.eqGains[0] > 0f && f2m.params.eqGains[4] < 0f)
        val clean = preset(Id.CLEAN)
        assertTrue("降电音：门限清底噪、收 8kHz、去齿音", clean.params.gateOn && clean.params.eqGains[4] < 0f && clean.params.deesserOn)
        assertEquals("降电音的检索比例在场景里最低", clean.voice!!.indexRate, EchidnaRackPresets.scenes.minOf { it.voice!!.indexRate }, 0f)
        assertTrue("播音磁性带轻混响", preset(Id.ANCHOR).params.reverbOn && preset(Id.ANCHOR).params.reverbWetPercent <= 10f)
        assertTrue("老人向下、童声向上", preset(Id.ELDER).voice!!.pitchMax < 0 && preset(Id.CHILD).voice!!.pitchMin > 0)
    }

    @Test
    fun copyIsHonestAboutWhatTheRackCanDo() {
        for (id in listOf(Id.ELDER, Id.CHILD)) {
            assertTrue("$id 写明年龄感主要靠音色本身", preset(id).subtitle.contains("年龄感主要靠音色本身"))
        }
        for (p in EchidnaRackPresets.all) {
            assertTrue("${p.id} 说人话，不写频率和比例：${p.title} ${p.subtitle}", PlainWords.isPlain(p.title) && PlainWords.isPlain(p.subtitle) && p.subtitle.none { it.isDigit() })
            assertTrue("${p.id} 一行写得下", p.subtitle.length <= 20)
        }
        for (p in EchidnaRackPresets.scenes) assertTrue("${p.id} 写明作用在变声前 / 后", p.subtitle.contains("变声"))
        assertEquals("建议：移调 +8~+16 半音 · 检索 0.50 · 保护 0.40 · 包络 0.30", preset(Id.M2F).voice!!.summary())
        assertEquals("建议：不移调 · 检索 0.15 · 保护 0.20 · 包络 1.00", preset(Id.CLEAN).voice!!.summary())
    }

    @Test
    fun matchingIncludesReverbAndDeesserSoHandEditsClearTheHighlight() {
        val anchor = preset(Id.ANCHOR).params
        assertEquals(Id.ANCHOR, EchidnaRackPresets.activeId(anchor))
        assertFalse("关掉混响即不再命中", EchidnaRackPresets.matches(preset(Id.ANCHOR), anchor.copy(reverbOn = false)))
        assertFalse("关掉去齿音即不再命中", EchidnaRackPresets.matches(preset(Id.M2F), preset(Id.M2F).params.copy(deesserOn = false)))
    }

    @Test
    fun presetsApplyInOneShotAndVoiceHintsNeedAnExplicitTap() {
        val vm = src("RvcViewModel.kt")
        val preset = vm.substringAfter("fun applyRackPreset(preset: EchidnaRackPresets.Preset) {").substringBefore("\n    }\n")
        assertTrue("预设经校验后整台写入，「不加效果」关掉总开关",
            preset.contains("writeRack(EchidnaRackPresets.safeParams(preset).copy(masterEnabled = preset.id != EchidnaRackPresets.Id.BYPASS))"))
        assertFalse("套用机架预设不碰音色参数", preset.contains("setDebug"))
        val apply = vm.substringAfter("private fun writeRack(p: EchidnaRack.Params) {").substringBefore("\n    }\n")
        assertTrue(apply.contains("_reverbOn.value = p.reverbOn") && apply.contains("_deesserThresholdDb.value = p.deesserThresholdDb"))
        assertEquals("只发布一次配置", 1, Regex(Regex.escape("publishRackConfiguration()")).findAll(apply).count())
        assertFalse("套用机架预设不碰音色参数", apply.contains("setDebug"))
        val hint = vm.substringAfter("fun applyVoiceHint(hint: EchidnaRackPresets.VoiceHint) {").substringBefore("\n    }\n")
        assertTrue(hint.contains("setDebugIdx(") && hint.contains("setDebugProt(") && hint.contains("setDebugRms("))
        assertFalse("移调交给校准，推荐参数不改移调", hint.contains("setDebugKey("))
        val screen = src("GlassRackScreen.kt")
        assertTrue("推荐参数只在用户点选场景预设时写入", screen.contains("ScenePresetCard(activePreset = activePreset, onPick = { vm.applyScenePreset(it) })"))
        assertFalse("不再需要第二步「套用推荐参数」", screen.contains("套用推荐参数"))
    }
}
