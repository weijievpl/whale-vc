/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.EchidnaRack
import com.rvc.app.RoleReferenceStore.Reference
import com.rvc.app.RoleReferenceStore.Source
import com.rvc.app.audio.ComfortZone.Gate
import com.rvc.app.nativeengine.LiveVoiceParams
import com.rvc.app.nativeengine.PitchBy
import com.rvc.app.nativeengine.RoleVoice
import com.rvc.app.nativeengine.RoleVoiceBoard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-219 / R2：什么时候收进音色的音域、什么时候不收，建议多少，和「已生效」凭什么说。 */
class ComfortZoneTest {
    private val me = VoiceProfile(VoiceProfile.Mode.QUICK, 85f, 103f, 130f, 0.6f, -24f, 12f, -9f, null, 1L)
    private val ref = Reference(206f, Source.MEASURED, digest = "m1")
    private val mine = setOf("m1", "m1-fast")

    private fun zone(
        on: Boolean = true, choice: ZoneChoice = ZoneChoice.AUTO, pitched: Boolean = true, kind: ModelVoiceCard.Kind = ModelVoiceCard.Kind.ROLE,
        profile: VoiceProfile? = me, reference: Reference = ref, weights: Set<String> = mine,
    ) = ComfortZone.of(on, choice, pitched, kind, profile, reference, weights)

    @Test fun everyMissingPieceHasItsOwnAnswerInOrder() {
        val ready = zone()
        assertEquals(Gate.READY, ready.gate)
        assertEquals(PitchRangeMapper.Config(85f, 103f, 130f, 206f), ready.config)
        val shut = mapOf(
            Gate.OFF to zone(on = false, choice = ZoneChoice.FOLLOW),
            Gate.DECLINED to zone(choice = ZoneChoice.FREE, pitched = false),
            Gate.NO_PITCH to zone(pitched = false, profile = null),
            Gate.ROAMING to zone(kind = ModelVoiceCard.Kind.FULL_RANGE, profile = null),
            Gate.OPTIONAL to zone(kind = ModelVoiceCard.Kind.GENERIC),
            Gate.NO_PROFILE to zone(profile = null, reference = Reference()),
            Gate.NO_REFERENCE to zone(reference = Reference()),
            Gate.MISMATCH to zone(weights = setOf("m2")),
        )
        for ((gate, zone) in shut) {
            assertEquals(gate, zone.gate)
            assertNull("$gate 不留旧值", zone.config)
        }
        assertEquals("声纹里的数颠倒了，等于没有", Gate.NO_PROFILE, zone(profile = me.copy(f0P10 = 200f)).gate)
    }

    @Test fun anExplicitChoiceBeatsTheTagButOnlyForThisVoice() {
        for (kind in ModelVoiceCard.Kind.entries) {
            assertEquals("$kind 说了跟就跟", Gate.READY, zone(choice = ZoneChoice.FOLLOW, kind = kind).gate)
            assertEquals("$kind 说了不要就不要", Gate.DECLINED, zone(choice = ZoneChoice.FREE, kind = kind).gate)
        }
        assertEquals("两个标签都贴着，算全音域", Gate.ROAMING, zone(kind = ModelVoiceCard.kindOf(setOf(ModelVoiceCard.ROLE_TAG, ModelVoiceCard.FULL_RANGE_TAG))).gate)
        assertEquals(listOf(ZoneChoice.AUTO, ZoneChoice.FOLLOW, ZoneChoice.FREE, ZoneChoice.AUTO), listOf(null, "on", "off", "?").map(ZoneChoice::byId))
    }

    // ---- 建议 ----

    private fun PitchAdvice.both() = pitch to formant

    @Test fun theAdviceCoversBothDirectionsAndStaysHonest() {
        val up = PitchAdvice.of(103f, 206f)!!
        assertEquals("我 103 Hz → 模型 206 Hz · 建议 +12 半音 / 共振峰 +0.60", up.line)
        assertEquals("正好对准", up.note)
        assertEquals(-12 to -0.6f, PitchAdvice.of(206f, 103f)!!.both())
        assertEquals(0 to 0f, PitchAdvice.of(180f, 180f)!!.both())
        val near = PitchAdvice.of(103f, 210f)!!
        assertEquals(12, near.pitch)
        assertEquals("移完还差 33 音分", 33, near.left)
        val far = PitchAdvice.of(80f, 480f)!!
        assertFalse("差得太多，不给一键套用", far.reachable)
        assertEquals(24, far.pitch)
        for ((user, model) in listOf(null to 206f, 103f to null, 0f to 206f)) assertNull(PitchAdvice.of(user, model))
        val now = Tuning(12, 0.5f, 0.33f, 0.4f, 0.6f, EchidnaRack.Params())
        assertTrue(up.inUse(now, auto = false))
        assertFalse(up.inUse(now.copy(formant = 0.55f), auto = false))
        assertFalse(up.inUse(now.copy(pitch = 11), auto = false))
        assertFalse("开着自动补偿，听到的是 +3.60", up.inUse(now, auto = true))
        assertTrue("说好以写的为准，就不再叠加", up.inUse(now.copy(formantExact = true), auto = true))
        val fine = now.copy(pitch = 11, formant = 0f, pro = VoicePro(35, PitchBy.FCPE, Prosody(tailLift = 1f)))
        assertFalse("听到的是 +12.35，不是建议的 +12", up.inUse(now.copy(pro = fine.pro), auto = false))
        val worn = up.on(fine)
        assertEquals("零头不留，别的细处不动", fine.copy(pitch = 12, formant = up.formant, formantExact = true, pro = fine.pro.copy(cents = 0)), worn)
        assertEquals(12f, worn.tone, 0f)
        assertTrue(up.inUse(worn, auto = true))
    }

    // ---- 「已生效」 ----

    private val params = LiveVoiceParams(pitchShift = 12f, indexRate = 0.5f, rmsMix = 0.4f, protect = 0.33f)
    private fun range(key: String, rev: Long, hz: Float?, digest: String? = "m1") =
        RoleRange(key, hz?.let { PitchRangeMapper.Config(85f, 103f, 130f, it) }, hz, "p", rev, 103f, digest)

    private fun receipt(voice: RoleVoice?, on: Boolean = true) = voice?.let { ZoneReceipt(it.roleKey, it.rangeRev, if (on) it.range?.roleCenterHz else null, on) }
    private fun line(sent: RoleRange?, got: ZoneReceipt?, live: Boolean = true) = ZoneLine.of(zone(), live, sent, got).text

    /** 回执从真的快照板上取：只有特征线程拿走的那一份就是最近发的那一份，才说「已生效」。 */
    @Test fun inUseIsSaidOnlyWithTheEnginesReceipt() {
        val board = RoleVoiceBoard { _, _ -> null }
        val first = range("a", 1, 200f)
        board.start("a", params, first, 200f, mine)
        val taken = board.activeVoice
        val sent = range("a", 2, 206f)
        assertEquals("还没开始变声", "206 Hz · 自动估计，开始变声后生效", line(sent, null, live = false))
        assertEquals("引擎还没拿", "206 Hz · 自动估计，正在换上", line(sent, null))
        assertTrue(board.updateRange(sent))
        assertEquals("排上了，可手里那块还是旧的", "206 Hz · 自动估计，正在换上", line(sent, receipt(taken)))
        assertEquals("已生效 · 206 Hz · 自动估计", line(sent, receipt(board.activeVoice)))
        assertEquals("开关是开始变声时定的", "206 Hz · 自动估计，下次开启生效", line(sent, receipt(board.activeVoice, on = false)))
        assertEquals("别的音色的回执不算", "206 Hz · 自动估计，正在换上", line(sent, receipt(board.activeVoice)!!.copy(roleKey = "b")))
        // 声纹删了：发一份空的，引擎也跟着清掉。
        assertTrue(board.updateRange(range("a", 3, null)))
        assertNull(board.activeVoice?.range)
        assertFalse("迟到的旧值盖不回来", board.updateRange(sent))
    }

    /** 参考音高是给别的模型定的：启动、热切、更新三条路都不收。 */
    @Test fun aRangeForAnotherModelNeverReachesTheEngine() {
        val board = RoleVoiceBoard { _, _ -> null }
        assertNull(board.start("a", params, range("a", 1, 206f, "old"), null, mine).value.range)
        assertFalse(board.updateRange(range("a", 2, 206f, "old")))
        assertNull(board.activeVoice?.range)
        assertNull(board.request("b", params, range("b", 3, 206f, "old"), setOf("m2")).value.range)
        assertNull("目录对不上也不收", board.request("b", params, range("a", 3, 206f, "m2"), setOf("m2")).value.range)
        assertNotNull("补了快速声码器，还是它", board.start("a", params, range("a", 4, 206f, "m1"), null, mine).value.range)
        assertNotNull("清单里没有摘要就不拦", board.start("a", params, range("a", 5, 206f, "m1"), null).value.range)
    }

    @Test fun theLineOffersOneFittingAction() {
        val actions = mapOf(
            zone() to ZoneLine.Action.RELEASE, zone(choice = ZoneChoice.FREE) to ZoneLine.Action.FOLLOW,
            zone(kind = ModelVoiceCard.Kind.FULL_RANGE) to ZoneLine.Action.FOLLOW, zone(kind = ModelVoiceCard.Kind.GENERIC) to ZoneLine.Action.FOLLOW,
            zone(weights = setOf("m2")) to ZoneLine.Action.MEASURE, zone(profile = null) to null, zone(reference = Reference()) to null, zone(on = false) to null,
        )
        for ((zone, action) in actions) {
            val line = ZoneLine.of(zone, true, null, null)
            assertEquals("${zone.gate}", action, line.action)
            assertFalse("没有回执不说已生效", "已生效" in line.text)
        }
    }
}
