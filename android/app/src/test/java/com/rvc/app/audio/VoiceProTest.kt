/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.EchidnaRack
import com.rvc.app.nativeengine.LiveVoiceParams
import com.rvc.app.nativeengine.NativeEngineConfig
import com.rvc.app.nativeengine.PitchBy
import com.rvc.app.rack.Band
import com.rvc.app.rack.BandShape
import com.rvc.app.rack.Exciter
import com.rvc.app.rack.MemoryPrefs
import com.rvc.app.rack.ProRack
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-236：音调的零头、音高算法和韵律，按音色记得住，读回来一个数不差；写坏的整份不要。 */
class VoiceProTest {
    private val pro = VoicePro(-35, PitchBy.ASTRAF0, Prosody(1.35f, -0.75f, 222.5f, 0.3f))
    private val plain = Tuning(7, 0.3f, 0.33f, 1f, 0.4f, EchidnaRack.Params(), formantExact = true, vitality = 50)

    /** 整个量程一格一格走一遍：拆开再合上还是那个数，零头都在半个半音以内。 */
    @Test fun everyStepOfFivePercentSplitsAndJoins() {
        for (step in -480..480) {
            val asked = step / 20f
            val (whole, cents) = VoicePro.split(asked)
            assertTrue("$asked → $whole 又 $cents", whole in -24..24 && cents in -50..45 && cents % 5 == 0)
            assertEquals(asked, plain.copy(pitch = whole, pro = VoicePro(cents)).tone, 1e-5f)
            assertEquals("存下来读回来", VoicePro(cents), VoicePro.decode(VoicePro(cents).toJson().toString()))
        }
        assertEquals("不在格上的就近", 11 to 35, VoicePro.split(11.34f))
        assertEquals("出了量程收回来", 24 to 0, VoicePro.split(99f))
        assertEquals("没有音高的模型也算得出来", 0.2f, plain.copy(pitch = null, pro = VoicePro(20)).tone, 1e-6f)
    }

    @Test fun whatIsStoredComesBackOrIsRefusedWhole() {
        assertEquals(pro, VoicePro.decode(pro.toJson().toString()))
        for (by in PitchBy.entries) assertEquals(by, VoicePro.decode(VoicePro(pitchBy = by).toJson().toString())?.pitchBy)
        val good = pro.toJson()
        for ((key, bad) in listOf("cents" to 52, "cents" to 50, "cents" to 7, "f0" to "crepe", "range" to 2.5, "range" to 0, "tail" to 3, "target" to 30, "compress" to -0.1, "compress" to "多一点")) {
            assertNull("$key = $bad", VoicePro.decode(org.json.JSONObject(good.toString()).put(key, bad).toString()))
        }
        for (key in listOf("cents", "f0", "range", "tail", "target", "compress")) assertNull("少了 $key", VoicePro.decode(org.json.JSONObject(good.toString()).also { it.remove(key) }.toString()))
        for (odd in listOf(null, "", "不是", "[]")) assertNull(VoicePro.decode(odd))
    }

    @Test fun outOfRangeIsBroughtInBeforeTheEngineSeesIt() {
        fun clamp(p: Prosody) = LiveVoiceParams.clamped(0f, 0f, 1f, 0.5f, prosody = p).prosody
        assertEquals(Prosody(2f, 2.5f, 450f, 1f), clamp(Prosody(9f, 9f, 9_000f, 9f)))
        assertEquals(Prosody(0.5f, -1.5f, 70f, 0f), clamp(Prosody(0f, -9f, 1f, -1f)))
        assertEquals("0 是不要目标，不收成 70", 0f, clamp(Prosody(targetHz = 0f)).targetHz, 0f)
        assertEquals(Prosody.PLAIN, clamp(Prosody(Float.NaN, Float.POSITIVE_INFINITY, Float.NaN, Float.NaN)))
        val voice = LiveVoiceParams.clamped(3.5f, 0.3f, 1f, 0.33f, prosody = pro.prosody, pitchBy = pro.pitchBy)
        assertEquals("换引擎的时候原样带过去", voice, LiveVoiceParams.from(NativeEngineConfig(File("role")).with(voice)))
    }

    /** 每个音色各记各的；没有就不留痕迹，老版本存的照读。 */
    @Test fun eachVoiceKeepsItsOwn() {
        val prefs = MemoryPrefs()
        fun save(id: String, t: Tuning) = prefs.edit().also { TuningLedger(prefs).save(it, id, t) }.apply()
        save("a", plain.copy(pro = pro))
        save("b", plain)
        assertEquals(pro, TuningLedger(prefs).load("a", null).pro)
        assertEquals(VoicePro.NONE, TuningLedger(prefs).load("b", null).pro)
        assertEquals("从来没存过的", VoicePro.NONE, TuningLedger(prefs).load("c", null).pro)
        assertTrue("没动过就不多写一项", TuningLedger.key("b", "pro") !in prefs.all)
        save("a", plain)
        assertTrue("去掉了也不留", TuningLedger.key("a", "pro") !in prefs.all)
        save("a", plain.copy(pro = pro))
        prefs.edit().putString(TuningLedger.key("a", "pro"), "{坏的").apply()
        assertEquals("存坏了就当没有，别的照用", VoicePro.NONE to 50, TuningLedger(prefs).load("a", null).let { it.pro to it.vitality })
        save("a", plain.copy(pro = pro))
        TuningLedger(prefs).forget("a")
        assertTrue("音色删了一起删", TuningLedger.key("a", "pro") !in prefs.all)
    }

    /** 套着一整套时各样分开还：自己后来动过的留着，音调的零头跟着整半音走。 */
    @Test fun takingASetOffGivesEachPartBackOnItsOwn() {
        val base = plain.copy(pro = VoicePro(15, PitchBy.FCPE))
        val worn = plain.copy(pitch = 12, pro = pro)
        val set = TuningWorn("配方", setOf("a0"), 1, base, null, worn)
        assertEquals(base.pitch to base.pro, set.without(worn, null).tuning.let { it.pitch to it.pro })
        val sung = worn.copy(pitch = 10, pro = pro.copy(cents = 0))
        assertEquals("音调亲手动过：零头也不还", 10 to base.pro.copy(cents = 0), set.without(sung, null).tuning.let { it.pitch to it.pro })
        val mine = Prosody(tailLift = 1f)
        assertEquals(base.pro.copy(prosody = mine), set.without(worn.copy(pro = pro.copy(prosody = mine)), null).tuning.pro)
    }

    /** 配方码写不下的另外带着走：合起来和原来一样。 */
    @Test fun aRecipeAndItsExtraMakeTheWholeTuning() {
        val rack = EchidnaRack.Params(masterEnabled = true).copy(eqOn = true, pro = ProRack(listOf(Band(14_000f, -7.5f, 2f, BandShape.HIGH_SHELF)), Exciter(drive = 55f), 9f))
        for (t in listOf(plain.copy(pro = pro, rack = rack), plain.copy(pro = pro), plain.copy(rack = rack))) {
            val why = (runCatching { Recipe.of(t, t.formant) }.exceptionOrNull() as com.rvc.app.rack.PostRackUnfit).why
            assertTrue("单靠配方码会丢东西，要说出来：$why", "写不下" in why)
            val extra = checkNotNull(TuningExtra.of(t))
            assertEquals(extra, TuningExtra.decode(extra.encode()))
            Recipe.of(TuningExtra.bare(t), t.formant)
            assertEquals(t, extra.on(TuningExtra.bare(t)))
        }
        assertNull(TuningExtra.of(plain))
        for (bad in listOf("", "{}", "{\"voice\":{}}", TuningExtra.of(plain.copy(rack = rack))!!.encode().replace("highshelf", "notch"), TuningExtra.of(plain.copy(pro = pro))!!.encode().dropLast(1) + ",\"x\":1}")) {
            assertNull(bad, TuningExtra.decode(bad))
        }
    }

    @Test fun theLineNamesOnlyWhatWasTouched() {
        assertEquals("", VoicePro.NONE.say())
        assertEquals("音调微调 -0.35、用AstraF0听音高、起伏 ×1.35、句尾 -0.75 半音、往 222 Hz 收拢 30%", pro.say())
        assertEquals("往中间收拢 50%", VoicePro(prosody = Prosody(compress = 0.5f)).say())
        fun note(verdict: VitalityPlan.Verdict, pitched: Boolean = true, p: VoicePro = pro) = VitalityLook(pitched = pitched, pro = p, proVerdict = verdict).proNote
        assertEquals(pro.say(), note(VitalityPlan.Verdict.READY))
        assertTrue("快标" in note(VitalityPlan.Verdict.NO_PROFILE) && "太远" in note(VitalityPlan.Verdict.MISALIGNED) && "不能移调" in note(VitalityPlan.Verdict.READY, pitched = false))
        assertEquals("没动过就没有这一行", "", note(VitalityPlan.Verdict.NO_PROFILE, pitched = false, p = VoicePro.NONE))
    }
}
