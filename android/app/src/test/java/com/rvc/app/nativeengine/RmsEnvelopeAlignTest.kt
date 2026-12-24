/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.AcousticTuning
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 声学 A4：rmsMix 的输入包络与本块输出取自同一段窗口帧（阶跃误差 ≤ 1 帧）。 */
class RmsEnvelopeAlignTest {

    private val upp = NativeRvcEngine.UPP
    private val t = NativeRvcEngine.T
    private val xfFrames = NativeRvcEngine.XF_FR

    /** 输入：窗口帧 stepFrame 起从 0.1 跳到 0.5；输出：恒定 0.3。rmsMix=0（完全跟随输入）后输出跨过 0.3 的帧号。 */
    private fun stepFrameInOutput(tier: NativeEngineConfig.Tier, envelopeOffset: Int, stepFrame: Int): Int {
        val win = FloatArray(NativeRvcEngine.WIN48) { i ->
            val level = if (i / upp < stepFrame) 0.1f else 0.5f
            if (i % 2 == 0) level else -level
        }
        val block = tier.blockSamples
        val out = FloatArray(block) { if (it % 2 == 0) 0.3f else -0.3f }
        RmsEnvelopeMix.apply(out, RmsEnvelopeMix.envelope(win, envelopeOffset, block), 0f)
        for (f in 0 until block / upp) {
            var acc = 0.0
            for (i in f * upp until (f + 1) * upp) acc += out[i].toDouble() * out[i]
            if (sqrt(acc / upp) >= 0.3) return f
        }
        return -1
    }

    @Test
    fun theInputStepLandsOnTheSameOutputFrameWithinOneFrame() {
        for (tier in NativeEngineConfig.Tier.entries) {
            val emittedStart = tier.emittedStart
            val stepFrame = emittedStart + 12
            val aligned = RmsEnvelopeMix.emittedInputOffset(t, tier.block, xfFrames + tier.ahead, upp)
            assertEquals("${tier.name}：包络起点 = 输出块起点帧", emittedStart * upp, aligned)
            val measured = stepFrameInOutput(tier, aligned, stepFrame)
            assertTrue("${tier.name}：阶跃落在第 12 帧（实测 $measured）", abs(measured - 12) <= 1)
        }
    }

    @Test
    fun theOldTailOffsetWasLateBySevenFrames() {
        val tier = NativeEngineConfig.Tier.STANDARD
        val stepFrame = t - xfFrames - tier.block + 12
        val legacyOffset = NativeRvcEngine.WIN48 - tier.blockSamples
        val aligned = RmsEnvelopeMix.emittedInputOffset(t, tier.block, xfFrames, upp)
        assertEquals("旧取法晚 XF_FR 帧 + 960 采样 = 70ms", 7 * upp, legacyOffset - aligned)
        val measured = stepFrameInOutput(tier, legacyOffset, stepFrame)
        assertTrue("旧取法：增益阶跃提前约 7 帧（实测 $measured）", measured in 4..6)
    }

    @Test
    fun engineUsesTheAlignedEnvelopeBehindAnAbSwitch() {
        val engine = File("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        val feature = engine.substringAfter("fun submitHop(").substringAfter("featExec.execute {").substringBefore("synExec.execute {")
        // 审查 B07：取法不变，只是写进跨线程包络缓冲环（envelopeInto + envelopePool）。
        assertTrue(feature.contains("else if (acoustic.rmsAlign) RmsEnvelopeMix.envelopeInto(\n                    win48, RmsEnvelopeMix.emittedInputOffset(T, config.tier.block, XF_FR + config.tier.ahead, UPP), config.tier.blockSamples,"))
        assertTrue("开关关闭时保留旧取法作对照", feature.contains("else RmsEnvelopeMix.envelopeInto(win48, win48.size - adv, adv, envelopePool.next())"))
        assertTrue(engine.contains("prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_RMS_ALIGN, true)"))
        val settings = File("src/main/java/com/rvc/app/GlassSettingsScreen.kt").readText()
        assertTrue(settings.contains("AcousticTuning.KEY_RMS_ALIGN, on"))
        val line = AcousticTuning.engineSummary(AcousticTuning.EngineSwitches(rmsAlign = false), 0, 0, 0, 0)
        assertTrue(line, line.contains("| A4 包络对齐=关（对照）"))
    }
}
