/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.EchidnaRackPresets.Id
import com.rvc.app.RackGuidePolicy.Apply
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 机架页「场景预设」卡：点一下一步到位（机架 + 声纹移调），移调按声纹并夹进场景范围。 */
class RackGuideTest {

    private fun scene(id: Id) = EchidnaRackPresets.scenes.first { it.id == id }
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private fun preset(id: Id) = EchidnaRackPresets.all.first { it.id == id }

    @Test
    fun oneTapAppliesRackOnlyOrRackPlusVoiceprint() {
        for (id in listOf(Id.BYPASS, Id.GAME_NOISE, Id.NIGHT)) assertEquals("$id 只写机架", Apply.RACK_ONLY, RackGuidePolicy.applyFor(preset(id)))
        for (p in EchidnaRackPresets.scenes) assertEquals("${p.id} 连同声纹移调一起套用", Apply.RACK_AND_VOICE, RackGuidePolicy.applyFor(p))
    }

    @Test
    fun noShiftScenesKeepTheUsersCurrentPitch() {
        assertTrue("降电音不把男变女的移调冲回 0", RackGuidePolicy.keepsPitch(scene(Id.CLEAN).voice!!))
        assertTrue(RackGuidePolicy.keepsPitch(scene(Id.ANCHOR).voice!!))
        for (id in listOf(Id.M2F, Id.F2M, Id.ELDER, Id.CHILD)) assertFalse("$id 要移调", RackGuidePolicy.keepsPitch(scene(id).voice!!))
        val kept = RackGuidePolicy.explainKeptPitch(scene(Id.CLEAN))
        assertEquals("已套用「降电音 · 干净底声」：音调没动，其余参数换成了推荐值", kept)
        val apply = src("RvcViewModel.kt").substringAfter("fun applyGuideScene(scene: EchidnaRackPresets.Preset): Int? {").substringBefore("\n    }\n")
        val keepBranch = apply.substringAfter("if (RackGuidePolicy.keepsPitch(hint)) {").substringBefore("\n        }\n")
        assertTrue(keepBranch.contains("applyRackPreset(scene)") && keepBranch.contains("applyVoiceHint(hint)"))
        assertFalse("不移调场景不写移调", keepBranch.contains("setDebugKey("))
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
        val guessed = RackGuidePolicy.explain(scene(Id.M2F), 12, null)
        assertEquals("没录过就说是常见值", "已套用「男变女 · 通透」：音调先按常见值调到 +12，在「听自己的变声」里说几句会更准。其余参数也换成了推荐值", guessed)
        val matched = RackGuidePolicy.explain(scene(Id.M2F), 10, 10)
        assertEquals("已套用「男变女 · 通透」：按你的声音把音调调到 +10。其余参数也换成了推荐值", matched)
        val clamped = RackGuidePolicy.explain(scene(Id.F2M), -16, -18)
        assertEquals("算出来的和实际用的都写上", "已套用「女变男 · 增厚」：按你的声音该调 -18，超出这个场景的常见范围，先调到 -16。其余参数也换成了推荐值", clamped)
        for (text in listOf(guessed, matched, clamped, RackGuidePolicy.explainPitchless(scene(Id.M2F)), RackGuidePolicy.explainKeptPitch(scene(Id.CLEAN)))) {
            assertTrue("说人话，提示胶囊三行放得下：$text", PlainWords.isPlain(text) && text.length <= 65)
            assertEquals("套用是平常事，不标成出错", NoticeTone.INFO, NoticePolicy.classify(text))
        }
    }

    @Test
    fun presetCardReplacesTheDuplicatedGuideAndRecorderBars() {
        val vm = src("RvcViewModel.kt")
        val apply = vm.substringAfter("fun applyGuideScene(scene: EchidnaRackPresets.Preset): Int? {").substringBefore("\n    }\n")
        for (step in listOf("applyRackPreset(scene)", "applyVoiceHint(hint)", "setDebugKey(pitch.toString())", "RackGuidePolicy.pitchFor(hint, calibratedPitch)")) {
            assertTrue("一键套用包含 $step", apply.contains(step))
        }
        assertTrue("校准完成时交给引导", src("CalibrationRecorderSheet.kt").contains("vm?.recordCalibration(calibration)"))
        val vmSrc = src("RvcViewModel.kt")
        val dispatch = vmSrc.substringAfter("fun applyScenePreset(preset: EchidnaRackPresets.Preset) {").substringBefore("\n    }\n")
        assertTrue(dispatch.contains("RackGuidePolicy.Apply.RACK_ONLY -> applyRackPreset(preset)"))
        assertTrue(dispatch.contains("RackGuidePolicy.Apply.RACK_AND_VOICE -> applyGuideScene(preset)"))
        val screen = src("GlassRackScreen.kt")
        for (gone in listOf("三步上手", "音色搭子", "点选预设快速套用", "③ 一键套用", "套用推荐参数", "private fun RackGuide(")) {
            assertFalse("机架头屏不再有：$gone", screen.contains(gone))
        }
        assertFalse("录音只留「我的音高」里那一个入口", screen.contains("CalibrationRecorderSheet("))
        val recorder = src("AudioExperiencePanel.kt").replace("\r\n", "\n").split("        CalibrationRecorderSheet(")
        assertEquals("全应用只有一处打开录音机", 1, recorder.size - 1)
        assertTrue("点了才打开，关得掉", recorder.first().substringAfterLast("private fun MyVoiceSheets(").contains("if (mine.recorderOpen) {\n"))
        val entry = screen.substringAfter("private fun SceneEntry(").substringBefore("\n}\n")
        assertTrue("点之前就说清楚会改音调", screen.contains("PolishHeading(PolishPart.SCENE)\n                    SceneEntry(") && entry.contains("header = reach.title") && entry.contains("onPick(preset)"))
        for (rack in listOf(screen, src("RackProCards.kt"))) assertFalse("六套人声预设不走场景那条路，不碰音调", rack.substringBefore("private fun SceneEntry(").contains("applyGuideScene"))
    }
}
