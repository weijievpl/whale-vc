/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.EchidnaRack
import com.rvc.app.EchidnaRackPresets
import com.rvc.app.audio.TuningAdvisor.Flavor
import com.rvc.app.audio.TuningAdvisor.Hearing
import com.rvc.app.audio.TuningAdvisor.Verdict
import com.rvc.app.nativeengine.HostNativeBuild
import com.rvc.app.nativeengine.VoiceParamDefaults
import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-135：3 秒调参建议。门限用出货的那份 C++ 噪声门验证，不只验证公式。 */
class TuningAdvisorTest {
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private fun amp(db: Float) = 10.0.pow(db / 20.0)

    /**
     * 1.2 秒房间 + 3 秒「半秒说、半秒停」。底噪是高斯噪声；[knocks] = 每 0.3 秒敲一下，比底噪高 30 dB；
     * [start] 提前就是还没轮到就开口。
     */
    private fun take(noiseDb: Float, speechDb: Float = -26f, knocks: Boolean = false, start: Int = QUIET): FloatArray {
        val random = Random(7)
        val gain = amp(speechDb) / 0.24
        return FloatArray(QUIET + 3 * RATE) { i ->
            val hiss = random.nextGaussian()
            var v = hiss * amp(noiseDb)
            val k = i % 14_400
            if (knocks && k < 4_800) v += hiss * exp(-k / 960.0) * amp(noiseDb + 30f)
            if (i >= start) {
                val p = (i - start) % RATE
                val phase = 2 * PI * 150.0 * i / RATE
                if (p < RATE / 2) v += min(1.0, min(p, RATE / 2 - p) / 480.0) * gain * (0.30 * sin(phase) + 0.15 * sin(2 * phase + 0.4) + 0.08 * sin(5 * phase + 1.1))
            }
            v.toFloat()
        }
    }

    private fun heard(noiseDb: Float, knocks: Boolean = false, start: Int = QUIET): Hearing =
        checkNotNull(TuningAdvisor.listen(take(noiseDb, knocks = knocks, start = start), QUIET))

    // ---------- 听房间，定门限 ----------

    /** 把建议的门限装进出货的机架：房间里门是关的，说话一点不掉，停顿收得住。 */
    @Test fun theShippedGateHonoursTheSuggestedThreshold() {
        HostNativeBuild.load()
        for (noiseDb in listOf(-54f, -50f)) {
            val take = take(noiseDb)
            val hearing = checkNotNull(TuningAdvisor.listen(take, QUIET))
            assertEquals("底噪量得准", noiseDb, hearing.noiseDb, 1f)
            assertEquals("说话声量得准", -27f, hearing.speechDb, 2f)
            val gate = TuningAdvisor.gate(hearing, tailsCut = false)
            assertEquals("$hearing", Verdict.OPEN, gate.verdict)
            val rack = EchidnaRack.Params(gateOn = true, gateThresholdDb = gate.thresholdDb)
            val before = levels(front(take, rack.copy(gateOn = false)))
            val after = levels(front(take, rack))
            for (f in before.indices) {
                val at = f * FRAME
                val cut = after[f] - before[f]
                val p = (at - QUIET) % RATE
                when {
                    at in RATE until QUIET - FRAME -> assertTrue("没人说话时门是关的：第 $f 帧 $cut dB", cut < -40)
                    at >= QUIET && p in 1_920 until RATE / 2 - 1_920 -> assertTrue("说话不掉：第 $f 帧 $cut dB", abs(cut) < 0.3)
                    at >= QUIET && p >= RATE - 4_800 -> assertTrue("停顿收得住：第 $f 帧 $cut dB", cut < -18)
                }
            }
        }
    }

    private fun front(take: FloatArray, params: EchidnaRack.Params): FloatArray {
        val int = Int::class.java
        val create = EchidnaRack::class.java.getDeclaredMethod("nativeCreate", int, int, int, int, String::class.java).apply { isAccessible = true }
        val handle = create.invoke(EchidnaRack, RATE, 1, 0, FRAME, params.toPreJson()) as Long
        assertTrue("机架建不出来", handle != 0L)
        val out = FloatArray(take.size / FRAME * FRAME)
        EchidnaRack.Detached(handle, FRAME).use { rack ->
            val block = FloatArray(FRAME)
            for (from in out.indices step FRAME) {
                take.copyInto(block, 0, from, from + FRAME)
                assertTrue(rack.processInPlace(block, FRAME))
                block.copyInto(out, from)
            }
        }
        return out
    }

    private fun levels(x: FloatArray) = DoubleArray(x.size / FRAME) { f ->
        var sum = 0.0
        for (i in f * FRAME until (f + 1) * FRAME) sum += x[i].toDouble() * x[i]
        20 * log10(sqrt(sum / FRAME) + 1e-9)
    }

    @Test fun quietRoomsAndTrimmedPausesNeedNoGate() {
        val quiet = TuningAdvisor.gate(heard(-72f), tailsCut = false)
        assertEquals(Verdict.QUIET, quiet.verdict)
        assertFalse(quiet.open)
        assertEquals("不用开", quiet.value())
        assertEquals("以后自己打开时，起点也是对的", -54f, quiet.thresholdDb, 1f)
        val steady = heard(-58f)
        assertEquals("尾音收口开着，停顿已经是静音", Verdict.TAILS_CUT, TuningAdvisor.gate(steady, tailsCut = true).verdict)
        assertEquals("关掉尾音收口，就要靠门", Verdict.OPEN, TuningAdvisor.gate(steady, tailsCut = false).verdict)
        assertEquals("底噪高一些，尾音收口也管不住", Verdict.OPEN, TuningAdvisor.gate(heard(-50f), tailsCut = true).verdict)
    }

    /** 门压不住的时候直说，不给一个会切掉轻声的数。 */
    @Test fun loudRoomsAndKnocksAreToldTheTruth() {
        val loud = TuningAdvisor.gate(heard(-42f), tailsCut = true, aiDenoise = false)
        assertEquals(Verdict.TOO_LOUD, loud.verdict)
        assertEquals("不建议开", loud.value())
        assertTrue(loud.reason(), loud.reason().contains("降噪调到 AI"))
        val alreadyAi = TuningAdvisor.gate(heard(-42f), tailsCut = true, aiDenoise = true)
        assertFalse("已经是 AI 降噪，就不再叫人去开", alreadyAi.reason().contains("AI"))
        val typing = heard(-66f, knocks = true)
        assertTrue("一下一下的声音听得出来", typing.bursty)
        assertFalse(heard(-50f).bursty)
        assertEquals("敲键盘的峰值顶到说话声，门分不开", Verdict.TOO_LOUD, TuningAdvisor.gate(typing, tailsCut = true).verdict)
        val farTyping = TuningAdvisor.gate(heard(-74f, knocks = true), tailsCut = true)
        assertEquals("远处的敲击声在门限以下，尾音收口却会被它顶开", Verdict.OPEN, farTyping.verdict)
        assertEquals("敲击声也在门限以下", farTyping.reason())
    }

    @Test fun talkingTooEarlyFallsBackToThePauses() {
        val early = heard(-52f, start = QUIET - 30_000)
        assertEquals("说话占掉的那一秒不算房间", -52f, early.noiseDb, 1f)
        assertEquals(-33f, early.openDb, 1f)
    }

    @Test fun nothingHeardMeansNoReading() {
        assertNull("麦克风是静音的", TuningAdvisor.listen(FloatArray(QUIET + 3 * RATE), QUIET))
        assertNull(TuningAdvisor.listen(FloatArray(0), 0))
        val gate = TuningAdvisor.gate(null, tailsCut = true)
        assertEquals(Verdict.UNKNOWN, gate.verdict)
        assertFalse(gate.open)
        assertNotNull("没录到房间也听得出说话，退回用停顿", TuningAdvisor.listen(take(-52f).copyOfRange(QUIET, QUIET + 3 * RATE), 0))
        val shouting = TuningAdvisor.gate(Hearing(-34f, -8f, -15f, bursty = false), tailsCut = false)
        assertEquals("要开到 −20 以上才压得住，已经不是噪声门该管的", Verdict.TOO_LOUD, shouting.verdict)
        assertEquals(-20f, shouting.thresholdDb, 0f)
    }

    // ---------- 移调、共振峰、三种风味 ----------

    private fun advise(userHz: Float, targetHz: Float, kind: ModelVoiceCard.Kind = ModelVoiceCard.Kind.GENERIC, pitched: Boolean = true) =
        TuningAdvisor.advise(Hearing(-50f, -26f, -32f, bursty = false), userHz, targetHz, kind, pitched, tailsCut = false, aiDenoise = false)

    @Test fun theVocalTractFollowsBigShiftsOnly() {
        assertEquals(0f, TuningAdvisor.formantFor(null), 0f)
        for (near in -4..4) assertEquals("$near", 0f, TuningAdvisor.formantFor(near), 0f)
        assertEquals(0.6f, TuningAdvisor.formantFor(12), 1e-6f)
        assertEquals(-0.6f, TuningAdvisor.formantFor(-12), 1e-6f)
        assertEquals("封顶，不越推越尖", 0.6f, TuningAdvisor.formantFor(24), 1e-6f)
        var last = -1f
        for (pitch in -24..24) TuningAdvisor.formantFor(pitch).let { assertTrue("$pitch", it >= last); last = it }
    }

    @Test fun singingMovesWholeOctavesOnly() {
        assertNull(TuningAdvisor.singingPitch(null))
        assertEquals(listOf(-12, -12, 0, 0, 0, 12, 12, 12), listOf(-24, -6, -5, 0, 5, 6, 13, 24).map { TuningAdvisor.singingPitch(it) })
    }

    @Test fun flavorsForABassReachingForAFemaleVoice() {
        val advice = advise(98f, 210f)
        val lively = advice.tunings.getValue(Flavor.LIVELY)
        assertEquals("98 Hz 到 210 Hz", 13, lively.pitch)
        assertEquals("移调 +13 · 共振峰 +0.60 · 噪声门 -32 dB", lively.line())
        assertEquals("从跨性别甜点出发", ModelVoiceCard.CROSS_GENDER.indexRate * 0.6f, lively.index, 1e-6f)
        assertFalse("不压缩，轻重都留着", lively.rack.compOn || lively.rack.eqOn)
        val bright = advice.tunings.getValue(Flavor.BRIGHT)
        assertTrue(bright.formant > lively.formant && bright.rack.eqOn && bright.rack.deesserOn)
        assertEquals("目标是女声，低频可以收高一点", 110f, bright.rack.highpassHz, 0f)
        assertEquals("低音目标不切自己的基频", 80f, advise(210f, 115f).tunings.getValue(Flavor.BRIGHT).rack.highpassHz, 0f)
        val singing = advice.tunings.getValue(Flavor.SINGING)
        assertEquals("移调 +12 · 共振峰 +0.60 · 噪声门关", singing.line())
        assertTrue(singing.rack.reverbOn && !singing.rack.gateOn)
        assertEquals("门关着也记下算好的门限", -32f, singing.rack.gateThresholdDb, 0f)
    }

    /** 「通用推荐」只贴在一个上，而且它绝不顺手打开活力。 */
    @Test fun oneFlavorIsTheOneToPickWhenUnsure() {
        val badged = Flavor.entries.filter { it.badge != null }
        assertEquals(listOf(Flavor.LIVELY to "通用推荐"), badged.map { it to it.badge })
        assertNull(advise(98f, 210f).tunings.getValue(Flavor.LIVELY).vitality)
    }

    /** 随便什么人配什么模型，给出来的数都落在滑杆里、机架不会过载。 */
    @Test fun everySuggestionStaysInsideTheSliders() {
        for (kind in ModelVoiceCard.Kind.entries) for (user in listOf(70f, 98f, 140f, 220f, 400f)) for (target in listOf(100f, 160f, 210f, 300f)) {
            for ((flavor, t) in advise(user, target, kind).tunings) {
                val what = "$kind $user→$target $flavor $t"
                assertTrue(what, t.pitch in -24..24 && t.index in 0f..1f && t.protect in 0f..0.45f && t.rms in 0f..1f)
                assertTrue(what, abs(t.formant) <= VoiceParamDefaults.FORMANT_LIMIT)
                assertTrue("推荐的共振峰已经按移调算过：$what", t.formantExact && t.vitality == null)
                assertTrue(what, t.rack.gateThresholdDb in -60f..-20f && t.rack.masterEnabled)
                assertTrue(what, EchidnaRackPresets.validate(EchidnaRackPresets.Preset(EchidnaRackPresets.Id.CLEAN, flavor.title, t.rack, 2f)))
            }
        }
    }

    @Test fun modelsWithoutPitchGetEverythingButTheShift() {
        for (t in advise(98f, 210f, pitched = false).tunings.values) {
            assertNull(t.pitch)
            assertFalse(t.line(), t.line().contains("移调"))
        }
    }

    // ---------- 接到界面上 ----------

    @Test fun theThreeSecondModeNeverTouchesTheSavedVoiceprint() {
        val sheet = src("CalibrationRecorderSheet.kt")
        assertTrue(sheet.contains("segment(CalibrationPrompter.tune(CalibrationPrompter.Phase.RECORDING), TuningAdvisor.TALK_SECONDS)"))
        assertTrue("只算参数", sheet.contains("profile = if (tuneOnly) null"))
        assertTrue(sheet.contains("profile?.let { vm?.saveVoiceProfile(it) }"))
        val segment = sheet.substringAfter("suspend fun segment(").substringBefore("\n                }\n")
        assertTrue("第一段的准备时间用来听房间，后面几段照旧等着",
            segment.contains("if (room != null) delay(CalibrationPrompter.PREPARE_MS)\n                    else room = VoiceCalibrationCapture.recordRoom("))
        val start = sheet.substringAfter("fun startRecording() {").substringBefore("\n    }\n")
        assertTrue("「重录」先等上一次停住，不会两边一起录", start.indexOf("last?.join()") in 0 until start.indexOf("cancelled.set(false)"))
        assertEquals("3 秒建议 · 用平时的声音", CalibrationPrompter.tune(CalibrationPrompter.Phase.IDLE).title)
        assertEquals("建议 · 3 秒", CalibrationPrompter.segmentTag(CalibrationPrompter.tune(CalibrationPrompter.Phase.RECORDING)))
    }

    @Test fun oneTapWritesEverythingOnceAndCanBeTakenBack() {
        val vm = src("RvcViewModel.kt")
        val apply = vm.substringAfter("internal fun applyTuning(").substringBefore("\n    }\n")
        for (once in listOf("persistParams()", "onVoiceParamsChanged()", "rack.edit { t.rack }")) assertEquals(once, 1, apply.split(once).size - 1)
        assertFalse("不逐项发布", apply.contains("setDebug"))
        val advice = vm.substringAfter("internal fun tuningAdvice(").substringBefore("\n    }\n")
        assertTrue("先过实时变声的那一档降噪，再量", advice.indexOf("TakeDenoiser.clean(level, model, quiet + talk)") in 0 until advice.indexOf("TuningAdvisor.listen(heard, quiet.size)"))
        val sheet = src("CalibrationRecorderSheet.kt")
        val pick = sheet.substringAfter("fun applyFlavor(").substringBefore("\n    }\n")
        assertTrue("连试几种也只记最早那份", pick.indexOf("if (before == null) before = vm.currentTuning()") in 0 until pick.indexOf("vm.applyTuning(tuning)"))
        for (action in listOf(pick, sheet.substringAfter("fun undoFlavor() {").substringBefore("\n    }\n"))) {
            assertTrue("换了音色就不能再写", action.contains("vm.currentRoleId.value != advisedRole"))
        }
        assertTrue(sheet.contains("if (canUndo) GlassMicroCapsule(text = \"撤回\", onClick = onUndo"))
    }

    private companion object {
        const val RATE = 48_000
        const val FRAME = 960
        const val QUIET = 57_600
    }
}
