/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.AcousticTuning
import com.rvc.app.audio.TailGate
import com.rvc.app.nativeengine.HotPathSignals.allocatedBytes
import com.rvc.app.nativeengine.HotPathSignals.noise
import com.rvc.app.nativeengine.HotPathSignals.voice
import com.rvc.app.nativeengine.NativeEngineConfig.Tier
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-140 #13：停顿里只剩平稳底噪时不推理；有一点像人声就照常推理。 */
class RoomToneGateTest {
    private val second = 48_000
    private val block = Tier.STANDARD.blockSamples

    /** 风扇声：低频多、高频少，加一点 118 Hz 的叶片音。.03 时约 −41 dBFS。 */
    private fun fan(n: Int, level: Float, seed: Long = 9L): FloatArray {
        val hiss = noise(n, seed, 1f)
        var rumble = 0.0
        return FloatArray(n) { i ->
            rumble += .03 * (hiss[i] - rumble)
            (level * (3 * rumble + .25 * hiss[i] + .12 * sin(2 * PI * 118 * i / second))).toFloat()
        }
    }

    /** 说话：每 260 ms 一个字，200 ms 有声、60 ms 断开，两头各 20 ms 渐变。.3 时约 −24 dBFS。 */
    private fun talk(n: Int, level: Float, seed: Long = 1L): FloatArray {
        val sung = voice(n, 150.0, seed)
        return FloatArray(n) { i ->
            val at = i % 12_480
            sung[i] * level * (minOf(at, 9_600 - at) / 960f).coerceIn(0f, 1f)
        }
    }

    /** s、sh 这类声音：能量集中在高频。 */
    private fun hiss(n: Int, level: Float): FloatArray {
        val raw = noise(n + 1, 21L, 1f)
        return FloatArray(n) { level * (raw[it + 1] - raw[it]) }
    }

    private fun FloatArray.mix(at: Int, what: FloatArray) = apply { for (i in what.indices) if (at + i < size) this[at + i] += what[i] }

    private fun hear(x: FloatArray, tier: Tier = Tier.STANDARD, gate: RoomToneGate = RoomToneGate(tier.block, tier.ahead)): List<Boolean> {
        val n = tier.blockSamples
        return (0 until x.size / n).map { gate.hear(x.copyOfRange(it * n, (it + 1) * n), n) }
    }

    private fun whole(seconds: Int, tier: Tier = Tier.STANDARD) = seconds * second / tier.blockSamples * tier.blockSamples

    @Test fun aLongPauseOverAFanIsNotInferredOnAnyTier() {
        for (tier in Tier.entries) {
            val n = tier.blockSamples
            val spoken = whole(3, tier)
            val pause = whole(10, tier)
            val x = fan(2 * spoken + pause, .03f).mix(0, talk(spoken, .3f)).mix(spoken + pause, talk(spoken, .3f, 5L))
            val skipped = hear(x, tier)
            val quiet = skipped.subList(spoken / n, (spoken + pause) / n)
            assertTrue("$tier 停顿里跳过 ${quiet.count { it }}/${quiet.size}", quiet.count { it } >= quiet.size * .8)
            assertTrue("$tier 说话时一块都不跳", skipped.subList(0, spoken / n).none { it } && skipped.subList((spoken + pause) / n, skipped.size).none { it })
        }
    }

    /** 同一段声音走完整条链：原来的两道门在这种房间里一块都省不下。 */
    @Test fun theOldGatesSaveNothingHereAndThisOneSavesMostOfThePause() {
        val spoken = 10 * block
        val x = fan(43 * block, .03f).mix(0, talk(spoken, .3f))
        val tail = TailGate()
        for (at in x.indices step 960) {
            val part = x.copyOfRange(at, at + 960)
            tail.process(part, 960)
            part.copyInto(x, at)
        }
        val speechGate = NativeSpeechGate(240, NativeRvcEngine.GATE_HOLD)
        val room = RoomToneGate(Tier.STANDARD.block)
        val history = FloatArray(NativeRvcEngine.WIN48)
        var before = 0
        var after = 0
        for (b in 0 until x.size / block) {
            System.arraycopy(history, block, history, 0, history.size - block)
            System.arraycopy(x, b * block, history, history.size - block, block)
            val decision = speechGate.inspect(history, block, -60f)
            val old = decision == NativeSpeechGate.Decision.QUIET ||
                decision == NativeSpeechGate.Decision.TAIL && hasZeroTail(history, block, NativeRvcEngine.XF)
            val now = room.hear(history, block) || old
            if (b < 10) assertFalse("说话的第 $b 块", now) else {
                if (old) before++
                if (now) after++
            }
        }
        HostNativeBuild.note("T-140 停顿省算：33 块风扇底噪，原来跳过 $before 块，现在 $after 块")
        assertEquals("原来", 0, before)
        assertTrue("现在跳过 $after/33", after >= 27)
    }

    @Test fun wordsAfterAPauseAreInferredFromTheirFirstBlock() {
        val words = mapOf(
            "正常说话" to FloatArray(9_600).also { voice(9_600, 150.0, 3L).forEachIndexed { i, v -> it[i] = v * .3f } },
            "和底噪差不多响的轻声" to FloatArray(9_600).also { voice(9_600, 180.0, 3L).forEachIndexed { i, v -> it[i] = v * .05f } },
            "s 开头" to hiss(9_600, .012f),
        )
        for ((what, word) in words) for (offset in 0 until block step 1_440) {
            val at = 20 * block + offset
            val skipped = hear(fan(30 * block, .03f).mix(0, talk(10 * block, .3f)).mix(at, word))
            assertTrue("$what：开口前在省", skipped[19])
            // 字头落在块尾不足 20 ms 时，从下一块算起。
            val first = if (block - offset >= 960) 20 else 21
            val last = (at + word.size - 960) / block
            for (b in first..last) assertFalse("$what 从块内 $offset 开口，第 $b 块", skipped[b])
        }
    }

    /** 省电档一块 500 ms，按 60 ms 一段排不满：块尾 40 ms 才开始、没比底噪响多少的轻哼也要听到。 */
    @Test fun aSoftHumInTheLastMomentOfABlockIsHeard() {
        val n = Tier.POWER_SAVE.blockSamples
        val b = 6 * second / n + 2
        val lead = 40 * 48
        val hum = FloatArray(lead + n) { i ->
            val p = 2 * PI * 180 * i / second
            (.009 * (sin(p) + .5 * sin(2 * p)) * minOf(i / 480.0, 1.0)).toFloat()
        }
        val skipped = hear(fan((b + 2) * n, .03f).mix(0, talk(3 * second, .3f)).mix((b + 1) * n - lead, hum), Tier.POWER_SAVE)
        assertEquals(listOf(true, false, false), skipped.subList(b - 1, b + 2))
    }

    @Test fun heldNotesHumsHushesAndWhispersAreNeverTakenForTheRoom() {
        val intro = whole(5)
        fun after(what: String, sound: FloatArray) {
            val x = fan(intro + sound.size + 2 * second, .03f).mix(0, talk(whole(3), .3f)).mix(intro, sound)
            assertTrue("$what 之前在省", hear(x)[intro / block - 1])
            assertTrue(what, hear(x).subList(intro / block, (intro + sound.size) / block).none { it })
        }
        fun note(level: Float) = FloatArray(whole(5)) {
            val p = 2 * PI * 180 * it / second
            (level * (sin(p) + .5 * sin(2 * p) + .3 * sin(8 * p))).toFloat()
        }
        after("五秒的长音", note(.05f))
        after("比底噪还轻一点的哼唱", note(.008f))
        after("拖长的嘘", hiss(whole(3) - 2 * block, .03f))
        after("耳语", hiss(whole(6), .02f).also { for (i in it.indices) it[i] *= .3f + .7f * sin(2 * PI * 4 * i / second).coerceAtLeast(0.0).toFloat() })
    }

    @Test fun aLouderFanIsLearnedAfterAFewSecondsAndAQuieterRoomStartsOver() {
        val intro = whole(5)
        val louder = hear(fan(intro + whole(6), .03f).mix(0, talk(whole(3), .3f)).mix(intro, fan(whole(6), .15f, 4L))).drop(intro / block)
        assertTrue("刚变响时照常推理", louder.take(9).none { it })
        assertTrue("一直这么响就认得了", louder.last())
        // 风扇关掉，再用比原来的风扇还轻的声音说话：旧底噪作废，不会把它当成风扇。
        val loud = whole(6)
        val x = (fan(loud, .06f) + fan(loud, .006f, 11L)).mix(0, talk(whole(3), .3f))
        val start = loud + 2 * block
        x.mix(start, talk(x.size - start, .012f, 3L))
        val skipped = hear(x)
        assertTrue(skipped[loud / block - 1])
        assertTrue("轻声一块都不丢", skipped.drop(start / block).none { it })
    }

    @Test fun badSamplesZerosAndResetAreSafe() {
        val gate = RoomToneGate(Tier.STANDARD.block)
        val x = fan(40 * block, .03f).mix(0, talk(8 * block, .3f))
        assertTrue(hear(x.copyOfRange(0, 20 * block), gate = gate).last())
        assertFalse("坏样本那一块照常推理", hear(FloatArray(block).also { it[77] = Float.NaN }, gate = gate).single())
        assertFalse(gate.known)
        assertTrue("之后重新认得", hear(x.copyOfRange(20 * block, 40 * block), gate = gate).last())
        assertTrue("尾音收口清成零的块也算底噪，学到的不丢", hear(FloatArray(4 * block), gate = gate).last() && gate.known)
        gate.reset()
        assertFalse("上一次的房间不带到下一次", gate.known || hear(x.copyOfRange(30 * block, 31 * block), gate = gate).single())
    }

    @Test fun theHotPathDoesNotAllocateAndCostsFarLessThanABlock() {
        val gate = RoomToneGate(Tier.STANDARD.block)
        val x = fan(60 * block, .03f)
        val window = x.copyOfRange(0, block)
        fun pass(times: Int) = repeat(times) { b ->
            System.arraycopy(x, b % 60 * block, window, 0, block)
            gate.hear(window, block)
        }
        pass(600)
        val bytes = allocatedBytes()
        val start = System.nanoTime()
        pass(300)
        val ms = (System.nanoTime() - start) / 300 / 1e6
        assertTrue("每块零分配", (allocatedBytes() - bytes) / 300 < 16)
        HostNativeBuild.note("T-140 认底噪：每 300 ms 一块用 ${"%.3f".format(ms)} ms（CI 机器，一直在省的最贵情形）")
        assertTrue("$ms ms", ms < 15)
    }

    @Test fun enteringAndLeavingTheSkippedPartHasNoStep() {
        val hum = FloatArray(4 * block) { (.01 * sin(2 * PI * 200 * it / second)).toFloat() }
        fun steepest(x: FloatArray) = (1 until x.size).maxOf { abs(x[it] - x[it - 1]) }
        val played = hum.copyOfRange(0, block)
        val left = NativeSola.fadeOutToSilence(hum.copyOfRange(block, block + NativeRvcEngine.XF), block, NativeRvcEngine.XF)
        val woken = hum.copyOfRange(2 * block + 60, 3 * block + 60).also { NativeSola.fadeInFromSilence(it, NativeSola.SILENCE_FADE_SAMPLES) }
        assertTrue("进出都没有台阶", steepest(played + left + woken) <= steepest(hum) * 1.05f)
        assertEquals("收到真正的零", 0f, left.last(), 0f)
        for (i in NativeSola.SILENCE_FADE_SAMPLES until block) assertEquals(hum[2 * block + 60 + i], woken[i], 0f)
        val short = FloatArray(10) { 1f }
        NativeSola.fadeInFromSilence(short, 240)
        assertTrue(short.first() < .01f && short.last() > .99f)
    }

    private fun source(rel: String) = HostNativeBuild.appFile("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test fun theLiveEngineListensToEveryBlockAndSkipsAllThreeModels() {
        val engine = source("nativeengine/NativeRvcEngine.kt")
        assertTrue("只用在实时变声，转换文件不用",
            engine.contains("private val roomGate = if (config.purpose == GeneratorPurpose.LIVE) RoomToneGate(config.tier.block, config.tier.ahead) else null\n"))
        val feature = engine.substringAfter("val decision = speechGate.inspect(win48, adv, config.gateDb)").substringBefore("synExec.execute {")
        val heard = feature.indexOf("val roomOnly = acoustic.roomGate && roomGate?.hear(win48, adv) == true")
        assertTrue("安静块也要听", heard in 0 until feature.indexOf("if (decision == NativeSpeechGate.Decision.QUIET || zeroTail) {"))
        val skip = feature.substringAfter("if (roomOnly) {").substringBefore("return@execute")
        for (part in listOf("gated++\n", "gatedRoom++\n", "f0Refiner.invalidate()\n", "AudioTimelineTelemetry.GATE_ROOM, heardTo)\n")) assertTrue(part, skip.contains(part))
        for (model in listOf("decimator.process(", "acquireActiveGeneratorLease()", "runF0(", "runHubert(")) {
            val at = feature.indexOf(model)
            assertTrue("$model 在跳过之后", at > feature.indexOf("if (roomOnly) {"))
        }
        assertTrue(engine.contains("            speechGate.reset()\n            roomGate?.reset()\n"))
        val silence = engine.substringAfter("    private fun emitSilence(").substringBefore("telemetry?.recordBlock(")
        assertTrue(silence.contains("fadeSamples = if (room) XF else NativeSola.SILENCE_FADE_SAMPLES,") && silence.contains("if (room) wakingFromRoom = true\n"))
        val emit = engine.substringAfter("    private fun emit(").substringBefore("\n    }\n")
        val fade = emit.indexOf("if (tail == null) NativeSola.fadeInFromSilence(output, NativeSola.SILENCE_FADE_SAMPLES)")
        assertTrue("淡入在换真声之后、其余后级之前", fade > emit.indexOf("uvbBlend.blend(") && fade < emit.indexOf("smoothedGain.applyBlock("))
    }

    @Test fun itIsOnByDefaultWithASwitchForComparison() {
        assertTrue(AcousticTuning.EngineSwitches().roomGate)
        assertTrue(AcousticTuning.engineSummary(AcousticTuning.EngineSwitches(), 0, 0, 0, 0).contains(" | 底噪停算=开"))
        assertTrue(AcousticTuning.engineSummary(AcousticTuning.EngineSwitches(roomGate = false), 0, 0, 0, 0).contains(" | 底噪停算=关（对照）"))
        assertTrue(source("nativeengine/NativeRvcEngine.kt").contains("roomGate = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_ROOM_GATE, true),"))
        val row = source("GlassSettingsScreen.kt").substringAfter("private fun AcousticTuningSwitches() {").substringAfter("title = \"停顿时停算\"").substringBefore("\n    )\n")
        assertTrue(row.contains("putBoolean(com.rvc.app.audio.AcousticTuning.KEY_ROOM_GATE, on).apply()") && row.contains("下次开启变声生效"))
    }

    @Test fun theReportSaysHowMuchWasSavedAndHowFastItWakes() {
        val telemetry = AudioTimelineTelemetry(capacity = 32)
        telemetry.beginSession(AudioTimelineTelemetry.SessionMeta(tierName = "STANDARD", blockMs = 300), startNanoTime = 1_000_000L)
        var seq = 0L
        fun record(gate: Int, work: Int, lag: Int) {
            seq++
            telemetry.recordBlock(
                seq = seq, nowNanoTime = seq * 1_000_000L, gateCode = gate, decimUs = 0, hubertUs = 0, indexUs = 0, f0Us = 0, featUs = 0,
                queueWaitUs = 0, synUs = 0, emitUs = 0, workMs = work, blockBudgetMs = 300, monotonicLagMs = lag, legacyLagMs = lag, clockSkewMs = 0,
                inFlight = 0, inRingMs = 0, outRingMs = 50, outUnderrunsCum = 0L, inOverrunsCum = 0L, inDropsCum = 0L, engineDropsCum = 0L, overBudget = false,
            )
        }
        repeat(3) { record(AudioTimelineTelemetry.GATE_ACTIVE, 150, 170) }
        repeat(2) { record(AudioTimelineTelemetry.GATE_QUIET, 0, 2) }
        repeat(4) { record(AudioTimelineTelemetry.GATE_ROOM, 0, 2) }
        record(AudioTimelineTelemetry.GATE_ACTIVE, 150, 240)
        val s = telemetry.summary()
        assertEquals(6L, s.quietBlocksRecorded)
        assertEquals(4L, s.roomBlocksRecorded)
        assertEquals(4L, s.speechBlocksRecorded)
        assertEquals("跳过的块不拉低推理用时", 150.0, s.workMs!!.p50, 0.0)
        val report = telemetry.formatMarkdownReport()
        val line = report.lines().single { it.startsWith("- 停顿省算: ") }
        assertEquals(
            "- 停顿省算: 跳过 6/10 块（60.0%），其中只剩平稳底噪的 4 块 | 按每块 150.0ms 估算少算 0.9 秒 | " +
                "停顿后第一块 lag p50/p95=240.0/240.0ms（1 次，全部语音块 170.0/170.0ms）",
            line,
        )
        assertTrue(report.contains(" | ROOM | "))
    }
}
