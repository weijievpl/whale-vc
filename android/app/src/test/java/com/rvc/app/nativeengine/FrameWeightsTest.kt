/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.VoiceAutoCalibrator
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 声学 A5：按帧检索比例 / 保护权重，以及校准的三个 bug（protect 方向、四舍五入、童声误折半）。 */
class FrameWeightsTest {

    private val t = NativeRvcEngine.T
    private val upp = NativeRvcEngine.UPP

    private fun window(lowFrames: Set<Int>): FloatArray = FloatArray(NativeRvcEngine.WIN48) { i ->
        val amp = if (i / upp in lowFrames) 0.003f else 0.3f
        if (i % 2 == 0) amp else -amp
    }

    @Test
    fun quietFramesAreFlaggedRelativeToTheWindowsSpeechLevel() {
        val energies = FloatArray(t)
        FrameWeights.frameEnergies(window(setOf(10, 11, 50)), t, upp, energies)
        val low = BooleanArray(t)
        FrameWeights.lowEnergyMask(energies, t, FloatArray(t), low)
        assertTrue("−40dB 的帧判低能量", low[10] && low[11] && low[50])
        assertEquals("其余说话帧不动", 3, low.count { it })
        val factors = FloatArray(t)
        FrameWeights.indexFactors(low, t, factors)
        assertEquals(FrameWeights.LOW_ENERGY_INDEX_FACTOR, factors[10], 0f)
        assertEquals(1f, factors[12], 0f)
        val quietWindow = FloatArray(t) { 1e-9f }
        FrameWeights.lowEnergyMask(quietWindow, t, FloatArray(t), low)
        assertTrue("整窗近乎静音也按低能量处理", low.all { it })
    }

    @Test
    fun hubertRowsTakeTheirFramesFactorWithThePhoneMapping() {
        val factors = FloatArray(t) { 1f }
        factors[20] = 0.3f; factors[21] = 0.3f
        factors[30] = 0.3f
        assertEquals("50 行：第 10 行 = 帧 20、21", 0.3f, FrameWeights.rowFactor(factors, t, 50, 10), 0f)
        assertEquals("一半低能量时按不低的那帧", 1f, FrameWeights.rowFactor(factors, t, 50, 15), 0f)
        assertEquals("51 行：起点偏 2 帧，第 0 行不对应任何帧", 1f, FrameWeights.rowFactor(factors, t, 51, 0), 0f)
        assertEquals("51 行：第 11 行 = 帧 20、21", 0.3f, FrameWeights.rowFactor(factors, t, 51, 11), 0f)
    }

    @Test
    fun protectWeightsFollowVoicingEnergyAndTheUsersOffSwitch() {
        val f0 = FloatArray(4) { if (it == 0) 200f else 0f }
        val low = booleanArrayOf(true, false, true, false)
        val w = FloatArray(4)
        FrameWeights.protectWeights(f0, low, 4, 0.33f, w)
        assertArrayEquals("浊音 1｜清音 protect｜清音低能量 0", floatArrayOf(1f, 0.33f, 0f, 0.33f), w, 0f)
        FrameWeights.protectWeights(f0, low, 4, 0.5f, w)
        assertArrayEquals("protect = 0.5 = 用户关闭保护", floatArrayOf(1f, 1f, 1f, 1f), w, 0f)
        val phone = floatArrayOf(1f, 1f, 1f, 1f)
        val raw = floatArrayOf(0f, 0f, 0f, 0f)
        assertEquals("w = 1 的帧不动，只改 1 帧", 1, NativeProtect.applyWeights(phone, raw, 2, 2, floatArrayOf(1f, 0.25f)))
        assertArrayEquals("phone = raw + (phone − raw)·w", floatArrayOf(1f, 1f, 0.25f, 0.25f), phone, 0f)
    }

    @Test
    fun perFrameMixSkipsZeroRateFramesAndMixesEachRowOnItsOwn() {
        val f = File.createTempFile("atriidx-frame", ".bin")
        try {
            val buf = ByteBuffer.allocate(20 + 4 * (2 + 1 + 2 + 2)).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("ATRIIDX1".toByteArray(Charsets.US_ASCII)); buf.putInt(1); buf.putInt(1); buf.putInt(2)
            buf.putInt(0); buf.putInt(2); buf.putFloat(0f); buf.putInt(0); buf.putInt(1); buf.putFloat(0f); buf.putFloat(2f)
            f.writeBytes(buf.array())
            val idx = FaissIvfIndex.load(f)
            val rows = floatArrayOf(0.5f, 0.5f)
            idx.mixRows(rows, 0, 2, floatArrayOf(0f, 0.6f))
            assertEquals("比例 0 的帧原样保留", 0.5f, rows[0], 0f)
            val alone = floatArrayOf(0.5f).also { idx.mixRows(it, 0, 1, floatArrayOf(0.6f)) }
            assertEquals("其余帧与单独算一行相同", alone[0], rows[1], 0f)
            val w1 = 1.0 / (2.25 * 2.25)
            assertEquals("往索引靠 0.6", 0.6 * 2.0 * w1 / (16.0 + w1) + 0.4 * 0.5, rows[1].toDouble(), 1e-6)
        } finally {
            f.delete()
        }
    }

    @Test
    fun calibratorRoundsKeepsChildVoicesAndProtectsUnsteadyVoicesMore() {
        val target = 400f
        val median = target / 2f.pow(11.7f / 12f)
        assertEquals("11.7 半音 → 12（不再截断成 11）", 12, VoiceAutoCalibrator.calibrate(FloatArray(300) { median }, target).plans.first().pitchShift)
        val child = VoiceAutoCalibrator.calibrate(FloatArray(300) { 450f }, 245f)
        assertEquals("童声 450Hz 不再被折成 225Hz", 450f, child.medianF0, 0.5f)
        assertEquals(-11, child.plans.first().pitchShift)
        val withOctaveErrors = VoiceAutoCalibrator.calibrate(FloatArray(300) { if (it % 10 == 0) 400f else 200f })
        assertEquals("偶发倍频误判仍会折回", 200f, withOctaveErrors.medianF0, 0.5f)
        val steady = VoiceAutoCalibrator.calibrate(FloatArray(300) { 180f }).plans.first().protect
        val unsteady = VoiceAutoCalibrator.calibrate(FloatArray(300) { if (it % 2 == 0) 100f else 170f }).plans.first().protect
        assertTrue("不稳的嗓音保护更强（数值更小）：$unsteady < $steady", unsteady < steady)
        for (plans in listOf(VoiceAutoCalibrator.calibrate(FloatArray(300) { 180f }).plans, VoiceAutoCalibrator.calibrate(FloatArray(300)).plans)) {
            assertTrue("所有方案 protect ≤ 0.45，不会被引擎钳成 0.5 而关掉保护", plans.all { it.protect <= VoiceAutoCalibrator.MAX_PROTECT })
            val byId = plans.associateBy { it.id }
            assertTrue("甜美保护更强、强匹配保护更弱", (byId.getValue("warm").protect) <= byId.getValue("natural").protect &&
                byId.getValue("natural").protect <= byId.getValue("match").protect)
        }
    }

    @Test
    fun engineAndLegacyProfilerAreWired() {
        val engine = File("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        val feature = engine.substringAfter("fun submitHop(").substringAfter("featExec.execute {").substringBefore("synExec.execute {")
        val weights = feature.indexOf("FrameWeights.lowEnergyMask(frameEnergy, T, frameEnergySort, frameLowEnergy)")
        assertTrue("能量在 HuBERT 之前算好", weights in 0 until feature.indexOf("ParallelFeature.run("))
        assertTrue(feature.contains("frameIndexFactors = if (frameWeighting) frameIndexFactor else null,"))
        assertTrue(feature.contains("NativeProtect.applyWeights(phone, raw, hubertEmb, T, frameProtectWeight)"))
        assertTrue("开关关闭时保留旧保护", feature.contains("NativeProtect.applyFlat(phone, raw, hubertEmb, T, f0, params.protect)"))
        val hubert = File("src/main/java/com/rvc/app/nativeengine/HubertFeature.kt").readText()
        assertTrue(hubert.contains("ix.mixRows(flat, unused, count, rates)"))
        val profiler = File("src/main/java/com/rvc/app/VoiceProfiler.kt").readText()
        assertFalse("旧离线适配的 protect 不再超过 0.5", Regex("dynamicRangeDb > \\d+f -> 0\\.[5-9]").containsMatchIn(profiler))
        assertTrue(profiler.contains("val key = kotlin.math.round(semis.coerceIn(-12f, 12f)).toInt()"))
        val settings = File("src/main/java/com/rvc/app/GlassSettingsScreen.kt").readText()
        assertTrue(settings.contains("AcousticTuning.KEY_FRAME_WEIGHTS, on"))
    }
}
