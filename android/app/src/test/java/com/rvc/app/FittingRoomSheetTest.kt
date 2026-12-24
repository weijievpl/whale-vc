/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.audio.VoiceCalibrationLevel
import com.rvc.app.audio.WaveformRing
import com.rvc.app.fitting.FittingPolicy
import com.rvc.app.fitting.FittingRoom
import com.rvc.app.fitting.FittingSound
import com.rvc.app.fitting.FittingState
import com.rvc.app.fitting.FittingStep
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-135 试衣间的页面：话说得准，声音带画的是真的，关掉就把麦克风还回去。 */
class FittingRoomSheetTest {
    private val root = File("src/main/java/com/rvc/app")
    private fun src(rel: String) = File(root, rel).readText().replace("\r\n", "\n")
    private fun String.occurrences(part: String): Int = split(part).size - 1
    private val sheet = src("FittingRoomSheet.kt")
    private fun block(owner: String): String = sheet.substringAfter(owner, "").substringBefore("\n}\n").also { assertTrue("找不到 $owner", it.isNotEmpty()) }

    @Test fun eachLineSaysOnlyWhatIsHappeningNow() {
        val ready = FittingState(FittingStep.READY)
        assertEquals("点头像换音色，拖滑杆调参数", FittingCopy.status(ready, "青叶"))
        assertEquals("正在变成「青叶」 43%", FittingCopy.status(ready.copy(percent = 43), "青叶"))
        assertEquals("边算边放时只说在放什么", "正在放「青叶」", FittingCopy.status(ready.copy(percent = 43, sound = FittingSound.DRESSED), "青叶"))
        assertEquals("正在放原声", FittingCopy.status(ready.copy(sound = FittingSound.ORIGINAL), "青叶"))
        assertEquals("说 3 到 8 秒，录完先用「青叶」变给你听。换音色、调参数都拿这一段，不用再开口", FittingCopy.invite("青叶"))
        assertFalse("音色还没读出来就不提名字", FittingCopy.invite(null).contains("「"))
        assertEquals("麦克风没出声之前不说已经在录", "麦克风马上就好", FittingCopy.listening(hearing = false, seconds = 0))
        assertEquals("已录 4 秒，最长 8 秒", FittingCopy.listening(hearing = true, seconds = 4))
        assertEquals(listOf("再说 3 秒", "再说 1 秒", "说完了", "说完了"), listOf(0, 2, 3, 8).map(FittingCopy::finish))
        assertEquals("音调对准这个音色 +7", FittingCopy.match(7, 0))
        assertEquals("音调已经对准这个音色", FittingCopy.match(-3, -3))
    }

    /** 录音时长出来的柱子就是真实响度，录完定住的那一条用的是同一把尺子。 */
    @Test fun theStripGrowsWithWhatTheMicrophoneHears() {
        val bars = FittingRoom.BARS
        val ring = WaveformRing()
        fun strip(heard: Int = ring.count) = FloatArray(bars) { FittingPolicy.liveBar(ring, heard, it, bars) }
        assertTrue("还没出声就一根都没有", strip().all { it == 0f })
        val pcm = FloatArray(FittingPolicy.MAX_SECONDS * FittingPolicy.RATE) { i ->
            val t = i / FittingPolicy.RATE.toFloat()
            (0.02f + 0.3f * sin(PI.toFloat() * t / 4f).let { it * it }) * sin(2f * PI.toFloat() * 200f * t)
        }
        val chunk = VoiceCalibrationLevel.CHUNK_SAMPLES
        for (at in pcm.indices step chunk) {
            var sum = 0.0
            for (i in at until at + chunk) sum += pcm[i].toDouble() * pcm[i]
            ring.push(sqrt(sum / chunk).toFloat(), at.toLong())
        }
        val whole = strip()
        val kept = FittingPolicy.bars(pcm, bars)
        assertTrue("录满八秒正好铺满", whole.all { it > 0f })
        for (i in 0 until bars) assertEquals("第 $i 根", kept[i], whole[i], 0.03f)
        assertTrue("有高有低，不是一条直线", whole.max() - whole.min() > 0.2f)
        val early = strip(heard = 75)
        assertEquals("说到三秒走到八分之三", bars * 3 / 8, early.count { it > 0f })
        assertEquals("长过的那几根不再变", whole.take(20), early.take(20))
    }

    @Test fun closingOrLeavingGivesTheMicrophoneBack() {
        val life = sheet.substringAfter("DisposableEffect(owner) {").substringBefore("\n    }\n")
        assertTrue("切到后台就放开", life.contains("if (event == Lifecycle.Event.ON_STOP) room.goAway()"))
        assertTrue("回来接着用", life.contains("if (event == Lifecycle.Event.ON_START) room.comeBack()"))
        assertTrue("关掉什么都不留", life.substringAfter("onDispose {").contains("room.close()"))
        assertFalse("页面说了只在内存里", Regex("FileOutputStream|openFileOutput|writeBytes\\(|MediaStore|createTempFile").containsMatchIn(sheet))
        assertTrue(sheet.contains("subtitle = FittingCopy.PRIVACY,") && FittingCopy.PRIVACY.contains("只放在内存里"))
        assertTrue("没有权限先要权限，不直接去录", sheet.substringAfter("    fun record() {").substringBefore("\n    }\n").contains("else permission.launch(Manifest.permission.RECORD_AUDIO)"))
    }

    /** 每一帧都在变的只有声音带：录多久、放到哪儿不带着整个抽屉重组，停下来就不再每帧转。 */
    @Test fun onlyTheStripFollowsEveryFrame() {
        val ticking = sheet.substringAfter("LaunchedEffect(moving) {").substringBefore("\n    }\n")
        assertTrue(ticking.contains("while (moving) withFrameNanos {") && sheet.contains("val moving = state.step == FittingStep.RECORDING || state.sound != null"))
        val draw = sheet.substringAfter("private val TakeStripDraw").substringBefore("\n}\n")
        val body = draw.substringAfter("onDrawBehind {")
        assertTrue(body.contains("strip.heard.intValue") && body.contains("strip.head.floatValue"))
        assertEquals("放到哪儿只在绘制时读", 1, sheet.occurrences("strip.head.floatValue"))
        val pane = block("private fun RecordPane(")
        assertEquals("读数一秒才变一次", pane.occurrences("heard.intValue"), Regex("derivedStateOf \\{ heard\\.intValue").findAll(pane).count())
        for (fake in listOf("Random", "sin(", "cos(")) assertFalse("不画编出来的波形：$fake", sheet.contains(fake))
    }

    @Test fun aSliderAsksForANewTakeOnlyWhenYouLetGo() {
        val dial = block("private fun FittingDial(")
        assertTrue("拖着只改读数", dial.contains("held = it\n            if (!dragging) onSettle(it)"))
        assertTrue("松手才算数", dial.contains("dragging = down\n            if (!down) onSettle(held)"))
        val pane = block("private fun WornPane(")
        assertTrue("拖回原处等于没动，不重放", pane.contains("if (next != look) room.tryOn(next)"))
        assertEquals("三根滑杆都走这一套", 3, pane.occurrences("FittingDial("))
        assertEquals("滑杆和对准音高都不绕过它", 4, pane.occurrences("change(look.adjusted("))
    }

    /** 点不了、不起作用的东西都说明白为什么。 */
    @Test fun whatCannotWorkSaysWhy() {
        assertTrue("变声占着麦克风：就地能停", sheet.contains("live -> FittingHold(\"正在实时变声，麦克风被它占着\", \"停止变声\") { vm.setHalActive(false) }"))
        val lacking = sheet.substringAfter("lacking.isNotEmpty() -> ").substringBefore("\n            }\n")
        assertTrue("缺基础模型：先去补齐，不让人白录一段", lacking.contains("vm.showMissingModels()") && lacking.contains("onDismiss()"))
        assertTrue("一个能用的都没有也说一声", sheet.contains("voices?.isEmpty() == true -> FittingHold("))
        val show = src("RvcViewModel.kt").substringAfter("fun showMissingModels() {").substringBefore("\n    }\n")
        assertTrue("弹窗里的红字要对得上", show.indexOf("refreshBaseModelStatus()") in 0 until show.indexOf("_missingModelPrompt.value = true"))
        val pane = block("private fun WornPane(")
        assertTrue("没有音高的模型不给音调滑杆", pane.substringAfter("if (worn.pitched) {").contains("WhaleParamLine(\"音调\", IDLE_PARAM,"))
        assertTrue("没有索引的不给音色度", pane.substringAfter("if (worn.indexed) {").contains("WhaleParamLine(\"音色度\", IDLE_PARAM,"))
        assertTrue("旧版和不完整的音色不摆出来", sheet.contains("it.modelId !in issues && RoleManager.isStreamQdqRole(it.dir)"))
    }

    @Test fun twoWaysInAndOneChoiceOut() {
        val library = src("GlassRealModelScreen.kt")
        val mine = library.substringAfter("                0 -> {\n").substringBefore("                1 -> {\n")
        val entry = mine.substringAfter("if (roles.isNotEmpty() && query.isBlank()) {").substringBefore("if (roles.isEmpty()) {")
        assertTrue("有音色、没在搜索时排在最前面", entry.contains("fullSpan(\"fitting\")") && entry.contains("onClick = { showFitting = true }"))
        assertTrue(library.contains("if (showFitting) FittingRoomSheet(vm) { showFitting = false }"))
        val workshop = src("GlassOfflineConvert.kt")
        assertTrue("工坊里先停掉正在放的", workshop.contains("onClick = { stopPlayback(); fitting = true }"))
        assertTrue(workshop.contains("if (fitting) FittingRoomSheet(vm) { fitting = false }"))
        assertTrue("挑中了整套记下再关门", sheet.contains("vm.adopt(look)\n                    onDismiss()"))
        assertEquals("一屏只有一颗主按钮", 1, sheet.occurrences("WhaleButtonStyle.PRIMARY"))
        val hanger = block("private fun VoiceHanger(")
        assertTrue("单选语义，头像不重复念", hanger.contains("role = Role.RadioButton") && hanger.contains("clearAndSetSemantics { }"))
        assertTrue("录音按钮不震，和标定录音同一颗", block("private fun RecordPane(").contains("RecordButton(") && !block("private fun RecordPane(").contains("haptics"))
    }
}
