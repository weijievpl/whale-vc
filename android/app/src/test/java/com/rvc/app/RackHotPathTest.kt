/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-121 机架：拖滑杆时到底重组了几次（真的跑一套组合来数），以及曲线的算法没有随画法一起变。 */
class RackHotPathTest {

    @Composable private fun Leaf(read: () -> Unit) = read()

    /** 从一款预设开始拖均衡：页面只在「预设名 → 自定义」那一下重组一次，之后拖多少格都不动；拖回原处又亮回那一款。 */
    @Test fun draggingASliderRecomposesThePageOnlyWhenThePresetChanges() {
        val preset = EchidnaRackPresets.all.first { it.params.eqOn }
        val live = mutableStateOf(preset.params)
        var pages = 0
        var readings = 0
        var shown: EchidnaRackPresets.Id? = null
        fun bass(db: Float) {
            live.value = live.value.copy(eqGains = listOf(db) + preset.params.eqGains.drop(1))
        }
        ComposeStage().use { stage ->
            stage.show {
                val active by remember { activeRackPreset { live.value } }
                pages++
                shown = active?.id
                Leaf { live.value.eqGains; readings++ }
            }
            assertEquals(preset.id, shown)
            assertEquals(1 to 1, pages to readings)
            for (i in 1..30) {
                bass(preset.params.eqGains.first() + i * .25f)
                stage.frame()
            }
            assertEquals("走了三十格：页面一次，读数三十次", 2 to 31, pages to readings)
            assertEquals("手改过就是自定义", null, shown)
            bass(preset.params.eqGains.first())
            stage.frame()
            assertEquals(3, pages)
            assertEquals(preset.id, shown)
        }
    }

    @Test fun everyPresetRecognisesItself() {
        for (preset in EchidnaRackPresets.all) assertNotNull(preset.id.name, activeRackPreset { preset.params }.value)
        assertEquals(null, activeRackPreset { EchidnaRack.Params(highpassHz = 83f) }.value)
    }

    // ---------------------------------------------------------------- 曲线

    @Test fun theHighPassCurveIsThreeDecibelsDownAtItsCutoff() {
        val m = RackCurveMath
        assertEquals("左右两端就是 20 Hz 与 2 kHz", 0f to 1f, m.hpfAt(20f) to m.hpfAt(2000f))
        assertEquals("对数横轴：200 Hz 在正中", .5f, m.hpfAt(200f), 1e-4f)
        for (cutoff in listOf(20f, 80f, 110f, 300f)) {
            assertEquals("切频 $cutoff Hz", 3.01f, m.hpfCut(cutoff, m.hpfAt(cutoff)), .02f)
            val cuts = (0..m.HPF_STEPS).map { m.hpfCut(cutoff, it / m.HPF_STEPS.toFloat()) }
            assertTrue("频率越高压得越少", cuts.zipWithNext().all { (a, b) -> b <= a + 1e-4f })
            assertTrue("画在格子以内", cuts.all { it in 0f..m.HPF_DEPTH_DB })
            assertEquals("高频原样放行", 0f, cuts.last(), .05f)
        }
    }

    @Test fun theGateKneeStaysVisibleAtBothEnds() {
        val m = RackCurveMath
        assertEquals(.5f, m.gateKnee(-30f), 1e-6f)
        assertEquals(.05f to .95f, m.gateKnee(-60f) to m.gateKnee(0f))
        assertEquals("五个圆点在五等分格正中", listOf(.1f, .3f, .5f, .7f, .9f), (0 until m.EQ_BANDS).map { m.eqAt(it) })
    }

    @Test fun theCompressorCurveBendsAtItsThreshold() {
        val m = RackCurveMath
        for (level in -60..0 step 5) assertEquals("1:1 且不补偿就是对角线", level.toFloat(), m.compOut(level.toFloat(), -24f, 1f, 0f), 1e-4f)
        assertEquals("门限以下不动", -40f, m.compOut(-40f, -24f, 4f, 0f), 1e-4f)
        assertEquals("超出 24 dB 按 4:1 只剩 6 dB", -18f, m.compOut(0f, -24f, 4f, 0f), 1e-4f)
        assertEquals("补偿整体抬高", -15f, m.compOut(0f, -24f, 4f, 3f), 1e-4f)
        assertEquals("不会画到 0 dB 以上", 0f, m.compOut(0f, -6f, 2f, 12f), 0f)
        assertEquals("压缩比小于 1 按 1 算", -10f, m.compOut(-10f, -24f, .5f, 0f), 1e-4f)
        assertEquals(0f to 1f, m.level(-60f) to m.level(0f))
    }
}
