/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.AcousticReport
import com.rvc.app.audio.AcousticTuning
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 声学 D3：爆破音 / 清辅音瞬态保护（能量突增 + 高频比），以及 A–D 全套开关与每分钟修正计数遥测。 */
class TransientGuardTest {

    private val t = NativeRvcEngine.T
    private val upp = NativeRvcEngine.UPP

    /** 0–39 帧轻声元音，40–44 帧白噪声爆破，45–59 帧轻声元音，60 帧起大声元音起音。 */
    private fun window(): FloatArray {
        var x = 11L
        return FloatArray(NativeRvcEngine.WIN48) { i ->
            val frame = i / upp
            when {
                frame in 40..44 -> {
                    x = (1103515245L * x + 12345L) and 0x7fffffffL
                    (0.3 * ((x.toDouble() / 2147483648.0) * 2.0 - 1.0)).toFloat()
                }
                frame >= 60 -> (0.3 * sin(2 * PI * 150 * i / 48_000)).toFloat()
                else -> (0.05 * sin(2 * PI * 150 * i / 48_000)).toFloat()
            }
        }
    }

    @Test
    fun aPlosiveBurstIsProtectedForThirtyMsButAVowelOnsetIsNot() {
        val win = window()
        val energy = FloatArray(t)
        FrameWeights.frameEnergies(win, t, upp, energy)
        val low = BooleanArray(t)
        FrameWeights.lowEnergyMask(energy, t, FloatArray(t), low)
        val mask = BooleanArray(t)
        assertEquals("只有爆破音命中一次", 1, FrameWeights.transientMask(win, energy, low, t, upp, mask))
        assertTrue("命中帧及其后共 3 帧（30ms）", (40..42).all { mask[it] })
        assertFalse(mask[43] || mask[39])
        assertFalse("元音起音能量也跳升，但集中在低频，不算瞬态", mask[60] || mask[61])
        val w = FloatArray(t) { 0.33f }
        FrameWeights.applyTransient(mask, t, w)
        assertEquals("保护拉满、检索为 0", 0f, w[41], 0f)
        assertEquals(0.33f, w[50], 0f)
    }

    @Test
    fun theSwitchLineListsEveryAcousticToggle() {
        val line = AcousticReport.switchLine(AcousticTuning.EngineSwitches(), limiterOn = true)
        assertEquals(
            "A1 限幅=开 · A2 F0 后处理=开 · A3 自适应淡化=开 · A4 包络对齐=开 · A5 按帧检索=开 · B1 后级机架=开 · " +
                "C2 音域映射=开 · C3 共振峰自动补偿=关 · D1 动态磨合=关 · D2 语气保留=开 · D3 瞬态保护=开 · FCPE 阈值=0.006",
            line,
        )
    }

    @Test
    fun ratesArePerMinuteAndShortSessionsSaySo() {
        val line = AcousticReport.ratesLine(AcousticReport.Counts(octaveFixes = 30, transients = 12, whisperFrames = 9), 2.0)
        assertTrue(line, line.contains("八度纠错 15.0") && line.contains("瞬态保护 6.0") && line.contains("耳语气声帧 4.5"))
        assertTrue(line.endsWith("（共 2.0 分钟）"))
        assertEquals("采样不足（变声不到 3 秒）", AcousticReport.ratesLine(AcousticReport.Counts(octaveFixes = 3), 0.01))
        val telemetry = AudioTimelineTelemetry(capacity = 4)
        telemetry.beginSession(AudioTimelineTelemetry.SessionMeta(tierName = "STANDARD", blockMs = 300), startNanoTime = 1_000_000L)
        telemetry.updateAcousticDetail(switches = { "开关行" }, rates = { "计数行" })
        val report = telemetry.formatMarkdownReport()
        assertTrue(report.contains("- 声学开关: 开关行") && report.contains("- 声学修正（每分钟）: 计数行"))
    }

    @Test
    fun engineOverridesTransientsBeforeApplyingWeightsAndKeepsRaw() {
        assertTrue("默认开", AcousticTuning.EngineSwitches().transientGuard)
        val engine = File("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        val feature = engine.substringAfter("fun submitHop(").substringAfter("featExec.execute {").substringBefore("synExec.execute {")
        assertTrue(feature.contains("params.protect < 0.5f || driver != null || prosody || transientGuard"))
        val transient = feature.indexOf("FrameWeights.applyTransient(speechMasks.transient, T, frameProtectWeight)")
        assertTrue("耳语之后、套用权重之前", transient > feature.indexOf("FrameWeights.applyWhisper(speechMasks.whisper, T, frameProtectWeight)") &&
            transient < feature.indexOf("NativeProtect.applyWeights(phone, raw, hubertEmb, T, frameProtectWeight)"))
        assertTrue("报告时才拼字符串", engine.contains("telemetry?.updateAcousticDetail("))
        assertTrue(File("src/main/java/com/rvc/app/GlassSettingsScreen.kt").readText().contains("AcousticTuning.KEY_TRANSIENT, on"))
    }
}
