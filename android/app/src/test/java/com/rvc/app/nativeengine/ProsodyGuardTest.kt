/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.AcousticTuning
import java.io.File
import kotlin.math.pow
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 声学 D2：句尾慢降调不平滑、耳语 / 气声保护拉满 + 检索 0、气泡音（< 70Hz 且不规则）判清音。 */
class ProsodyGuardTest {

    private val t = NativeRvcEngine.T

    private fun refiner(on: Boolean = true) = F0Refiner(t).also { it.prosodyGuard = on }

    @Test
    fun irregularVocalFryBecomesUnvoicedButASteadyBassStaysVoiced() {
        val f0 = FloatArray(t) { 120f }
        // 句尾气泡音：50–66Hz 之间乱跳。
        val fry = floatArrayOf(52f, 66f, 49f, 63f, 55f, 41f)
        for (k in fry.indices) f0[70 + k] = fry[k]
        val r = refiner()
        r.refine(f0, 1, 30, 65)
        assertTrue("不规则低频判清音，不会被八度纠错翻成乱跳的 100–130Hz", (70..75).all { f0[it] == 0f || f0[it] >= 100f && f0[it] <= 125f })
        assertTrue(r.fryFrames >= 4)
        val bass = FloatArray(t) { 65f }
        refiner().refine(bass, 1, 30, 65)
        assertTrue("稳定的 65Hz 低音保持浊音", bass.all { it > 60f && it < 70f })
        val legacy = FloatArray(t) { 120f }.also { for (k in fry.indices) it[70 + k] = fry[k] }
        val off = refiner(on = false)
        off.refine(legacy, 1, 30, 65)
        assertEquals("关闭时不判气泡音", 0L, off.fryFrames)
    }

    @Test
    fun aSentenceFinalFallUnderThreeSemitonesPer100msIsNeverSmoothed() {
        // 每帧降 0.28 半音（2.8 半音 / 100ms），步长略有起伏但始终同方向。
        val f0 = FloatArray(t)
        var st = 0f
        for (i in 0 until t) {
            f0[i] = 220f * 2f.pow(st / 12f)
            st -= if (i % 2 == 0) 0.28f else 0.22f
        }
        f0[40] = f0[40] * 2f.pow(6f / 12f)
        val expected = f0.copyOf().also { it[40] = 0f }
        val r = refiner()
        r.refine(f0, 1, 30, 65)
        for (i in 45 until t) assertEquals("慢降调帧 $i 原样保留", expected[i], f0[i], 0f)
        assertTrue("孤立跳变照样被拉回", kotlin.math.abs(f0[40] - expected[39] * 2f.pow(-0.25f / 12f)) < 1f)
    }

    @Test
    fun whisperRunsGetFullProtectionAndZeroIndexWhileShortConsonantsDoNot() {
        val f0 = FloatArray(t) { 150f }
        for (i in 20 until 32) f0[i] = 0f   // 12 帧耳语
        for (i in 50 until 55) f0[i] = 0f   // 5 帧清辅音
        for (i in 70 until 80) f0[i] = 0f   // 10 帧低能量换气
        val low = BooleanArray(t) { it in 70 until 80 }
        val whisper = BooleanArray(t)
        assertEquals(12, FrameWeights.whisperMask(f0, low, t, whisper))
        assertTrue((20 until 32).all { whisper[it] })
        assertFalse("短清辅音不是耳语", (50 until 55).any { whisper[it] })
        assertFalse("低能量换气按 A5 规则另行处理", (70 until 80).any { whisper[it] })
        val w = FloatArray(t)
        FrameWeights.flatWeights(f0, t, 0.33f, w)
        FrameWeights.applyWhisper(whisper, t, w)
        assertEquals(0f, w[25], 0f)
        assertEquals("清辅音仍按用户 protect", 0.33f, w[52], 0f)
        assertEquals(1f, w[10], 0f)
        val flat = FloatArray(4)
        FrameWeights.flatWeights(floatArrayOf(100f, 0f, 0f, 100f), 4, 0.5f, flat)
        assertArrayEquals("protect 0.5 = 关闭保护，与 applyFlat 同口径", floatArrayOf(1f, 1f, 1f, 1f), flat, 0f)
    }

    @Test
    fun engineAppliesProsodyBehindItsSwitchAndKeepsTheLegacyPath() {
        assertTrue("默认开", AcousticTuning.EngineSwitches().prosody)
        val engine = File("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        assertTrue(engine.contains("f0Refiner.prosodyGuard = acoustic.prosody"))
        val feature = engine.substringAfter("fun submitHop(").substringAfter("featExec.execute {").substringBefore("synExec.execute {")
        assertTrue("开启时保留原特征", feature.contains("params.protect < 0.5f || driver != null || prosody"))
        val whisper = feature.indexOf("FrameWeights.applyWhisper(speechMasks.whisper, T, frameProtectWeight)")
        assertTrue("耳语覆盖写在套用权重之前", whisper in 0 until feature.indexOf("NativeProtect.applyWeights(phone, raw, hubertEmb, T, frameProtectWeight)"))
        assertTrue("三个开关都关时仍走旧的 applyFlat", feature.contains("} else {\n                        NativeProtect.applyFlat(phone, raw, hubertEmb, T, f0, params.protect)"))
        assertTrue(File("src/main/java/com/rvc/app/GlassSettingsScreen.kt").readText().contains("AcousticTuning.KEY_PROSODY, on"))
    }
}
