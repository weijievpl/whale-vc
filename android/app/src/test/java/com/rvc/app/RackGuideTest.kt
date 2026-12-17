/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.EchidnaRackPresets.Id
import com.rvc.app.RackGuidePolicy.Step
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 声学 B4：机架页三步上手（录 3 秒 → 选场景 → 一键套用），移调按声纹并夹进场景范围。 */
class RackGuideTest {

    private fun scene(id: Id) = EchidnaRackPresets.scenes.first { it.id == id }
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun stepsAdvanceRecordPickApplyDone() {
        assertEquals(Step.RECORD, RackGuidePolicy.currentStep(calibrated = false, scene = null, applied = false))
        assertEquals(Step.PICK_SCENE, RackGuidePolicy.currentStep(true, null, false))
        assertEquals(Step.APPLY, RackGuidePolicy.currentStep(true, Id.M2F, false))
        assertEquals(Step.DONE, RackGuidePolicy.currentStep(true, Id.M2F, true))
        assertTrue(RackGuidePolicy.stepLabel(Step.RECORD).contains("念 5 秒"))
    }

    @Test
    fun calibratedPitchIsClampedIntoTheScenesDirection() {
        val m2f = scene(Id.M2F).voice!!
        assertEquals("声纹算出 +10，落在范围内照用", 10, RackGuidePolicy.pitchFor(m2f, 10))
        assertEquals("98Hz 男低音到女声 +13 照用", 13, RackGuidePolicy.pitchFor(m2f, 13))
        assertEquals("+18 收到范围上限", 16, RackGuidePolicy.pitchFor(m2f, 18))
        assertEquals("方向错了（−3）也拉回男变女的方向", 8, RackGuidePolicy.pitchFor(m2f, -3))
        assertEquals("女变男 −18 → −16", -16, RackGuidePolicy.pitchFor(scene(Id.F2M).voice!!, -18))
        assertEquals("降电音不移调", 0, RackGuidePolicy.pitchFor(scene(Id.CLEAN).voice!!, 7))
    }

    @Test
    fun withoutCalibrationTheMidpointIsUsedAndTheCopySaysSo() {
        assertEquals(12, RackGuidePolicy.pitchFor(scene(Id.M2F).voice!!, null))
        assertEquals(-12, RackGuidePolicy.pitchFor(scene(Id.F2M).voice!!, null))
        assertEquals(8, RackGuidePolicy.pitchFor(scene(Id.CHILD).voice!!, null))
        val uncalibrated = RackGuidePolicy.explain(scene(Id.M2F), 10, null, null)
        assertTrue(uncalibrated.contains("还没录声纹") && uncalibrated.contains("先录 5 秒会更准"))
        val matched = RackGuidePolicy.explain(scene(Id.M2F), 10, 10, 118f)
        assertTrue(matched.contains("音高中位 118Hz") && matched.contains("移调 +10 半音"))
        val clamped = RackGuidePolicy.explain(scene(Id.M2F), 16, 18, 80f)
        assertTrue(clamped.contains("算出 +18 半音") && clamped.contains("已收进本场景的常见范围 +16 半音"))
        assertTrue("说明手动调整以用户为准", clamped.contains("之后手动调整以你为准"))
    }

    @Test
    fun guideIsWiredWithoutANewCardSurfaceAndOnlyAppliesOnTap() {
        val vm = src("RvcViewModel.kt")
        val apply = vm.substringAfter("fun applyGuideScene(scene: EchidnaRackPresets.Preset): Int? {").substringBefore("\n    }\n")
        for (step in listOf("applyRackPreset(scene)", "applyVoiceHint(hint)", "setDebugKey(pitch.toString())", "RackGuidePolicy.pitchFor(hint, calibratedPitch)")) {
            assertTrue("一键套用包含 $step", apply.contains(step))
        }
        assertTrue("校准完成时交给引导", src("CalibrationRecorderSheet.kt").contains("vm?.recordCalibration(calibration)"))
        val screen = src("GlassRackScreen.kt")
        assertTrue("放在场景预设上方", screen.indexOf("RackGuide(vm)") in 0 until screen.indexOf("Text(\"音色搭子 · 场景预设\""))
        val guide = screen.substringAfter("private fun RackGuide(vm: RvcViewModel) {").substringBefore("\n}\n")
        assertTrue("没选场景时按钮不可点", guide.contains("enabled = scene != null,"))
        assertTrue(guide.contains("vm.applyGuideScene(chosen)"))
        assertEquals("不新增卡片底面（仍是三张）", 3, Regex(Regex.escape(".whaleGroupSurface()")).findAll(screen).count())
    }
}
