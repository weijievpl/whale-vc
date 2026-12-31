/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.AudioCardKey
import com.rvc.app.AudioPanelTokens
import com.rvc.app.audio.CalibrationPrompter.Mode
import com.rvc.app.audio.CalibrationPrompter.Phase
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 录我的音高：机架卡片只留摘要 + 跟读提词器与分段倒计时。 */
class CalibrationPrompterTest {

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun quickCueShowsTheScriptAndCountsDownFiveSeconds() {
        val idle = CalibrationPrompter.idle()
        assertNull("未开始也能预览", idle.mode)
        assertEquals("今天天气挺不错的，我用平时最舒服的声音试试这套变声自不自然。", idle.text)
        assertEquals("点下方按钮开始 · 共 5 秒", CalibrationPrompter.countdownLabel(idle, 0L))
        assertEquals("第一段先听房间，请人别出声", "先别出声，听一下房间有多吵", CalibrationPrompter.countdownLabel(CalibrationPrompter.quick(Phase.PREPARE), 0L))
        assertEquals("准备…看清这句再开口", CalibrationPrompter.countdownLabel(CalibrationPrompter.fine(1, Phase.PREPARE), 0L))
        val cue = CalibrationPrompter.quick(Phase.RECORDING, startedAtMs = 10_000L)
        assertEquals(CalibrationPrompter.QUICK_TEXT, cue.text)
        assertEquals("还剩 5 秒", CalibrationPrompter.countdownLabel(cue, 10_000L))
        assertEquals("不足 1 秒按 1 秒显示", 1, CalibrationPrompter.remainingSeconds(cue, 14_010L))
        assertEquals(0, CalibrationPrompter.remainingSeconds(cue, 15_000L))
        assertEquals("超时不出现负数", 0, CalibrationPrompter.remainingSeconds(cue, 99_000L))
        assertEquals("时钟回拨也不超过整段", 5, CalibrationPrompter.remainingSeconds(cue, 0L))
    }

    @Test
    fun fineCuesWalkTheFourScriptsInOrder() {
        val texts = listOf(
            "大家好，我现在用平时最舒服的音量自然说话，不刻意压低也不抬高。",
            "哇真的假的！太棒了吧，哈哈哈这波操作简直绝了！",
            "嘘，轻轻说一句悄悄话，你现在能听清楚我的呼吸和语气吗？",
            "四十四只石狮子，悄悄数着树上的松鼠，今天课堂正式开始。",
        )
        assertEquals(listOf("平常聊天 6s", "开心上扬 6s", "轻声气音 6s", "清辅音咬字 7s"), CalibrationPrompter.segmentLabels())
        assertEquals("四段合计 25 秒", 25, VoiceProfileAnalyzer.Style.entries.sumOf { it.seconds })
        texts.forEachIndexed { i, text ->
            val cue = CalibrationPrompter.fine(i, Phase.RECORDING, startedAtMs = 0L)
            assertEquals(Mode.FINE, cue.mode)
            assertEquals(text, cue.text)
            assertEquals(i, cue.index)
            assertTrue(cue.title, cue.title.startsWith("第 ${i + 1}/4 段 · "))
        }
        val last = CalibrationPrompter.fine(3, Phase.RECORDING, startedAtMs = 0L)
        assertEquals("第 4 段 7 秒", "还剩 7 秒", CalibrationPrompter.countdownLabel(last, 0L))
        assertEquals("越界段号夹到最后一段", 3, CalibrationPrompter.fine(9, Phase.PREPARE).index)
        assertEquals("分析中…", CalibrationPrompter.countdownLabel(CalibrationPrompter.analyzing(Mode.FINE), 0L))
    }

    @Test
    fun theRackCardIsASlimSummaryThatOpensTheRecorder() {
        assertEquals("我的音高", AudioPanelTokens.card(AudioCardKey.MY_PITCH).title)
        val panel = src("AudioExperiencePanel.kt")
        val card = panel.substringAfter("private fun MyPitchCard(").substringBefore("\n}\n")
        val more = panel.substringAfter("private fun MineMoreCard(").substringBefore("\n}\n")
        val mine = card.indexOf("VoiceprintCard.rangeLine(voiceProfile)")
        val reference = card.indexOf("ReferenceLines(vm, fit)")
        assertTrue("先我的音高，再极简一行参考音", mine in 0 until reference)
        assertTrue("主按钮打开录音机", card.indexOf("onClick = { mine.recorderOpen = true }") in mine until reference)
        assertTrue(card.contains("VoiceprintCard.primaryLabel(voiceProfile)"))
        assertTrue("导入收在「更多」里", !card.contains("importReference") && more.contains("onClick = mine.importReference,"))
        val row = panel.substringAfter("private fun TargetPitchRow(").substringBefore("\n}\n")
        assertTrue("目标音高一行四格等分，不和导入挤在一起", more.contains("TargetPitchRow(") && row.contains("targets.forEachIndexed") && row.contains("Modifier.weight(1f)"))
        assertEquals(listOf("萝莉" to 245, "女声" to 210, "少年" to 160, "磁性男" to 115), VoiceprintCard.TARGETS)
        assertFalse("卡片不再录音、不再横向滚动裁字", (card + more).contains("VoiceCalibrationCapture.recordSeconds(") || (card + more).contains("horizontalScroll"))
        assertFalse("旧的含混文案与提词框不再出现", panel.contains("提取参考视频/音频") || panel.contains("无参考角色档案") || panel.contains("CalibrationPrompterBox"))
        val host = panel.substringAfter("internal fun AudioExperiencePanel(").substringBefore("\n}\n")
        assertTrue("录音机和防串麦那两页挂在面板上，不跟着任何一张卡被收走", host.trimEnd().endsWith("mine?.let { MyVoiceSheets(it, live) }"))
    }

    @Test
    fun theRecorderPromptsEachStepAndDrawsWithoutRecomposing() {
        val sheet = src("CalibrationRecorderSheet.kt")
        val segment = sheet.substringAfter("suspend fun segment(").substringBefore("\n                }\n")
        assertTrue("每段先准备再录音", segment.indexOf("delay(CalibrationPrompter.PREPARE_MS)") in 0 until segment.indexOf("VoiceCalibrationCapture.recordSeconds("))
        assertTrue("真实电平进波形环、可随时停", segment.contains("onLevel = { ring.push(it, System.nanoTime()) }") && segment.contains("isCancelled = { cancelled.get() }"))
        assertTrue(sheet.contains("segment(CalibrationPrompter.fine(i, CalibrationPrompter.Phase.RECORDING), style.seconds)"))
        val frame = sheet.substringAfter("LaunchedEffect(stage) {").substringBefore("\n    }\n")
        assertTrue("只在录音中推进帧时钟", frame.contains("if (stage == RecorderStage.RECORDING) while (true) withFrameNanos { frameNanos.longValue = it }"))
        assertTrue("帧时钟只经过这一个读数口", sheet.contains("val elapsedNow = remember { { elapsedMs(frameNanos.longValue) } }"))
        val clock = sheet.substringAfter("private val ClockFaceDraw").substringBefore("\n}\n")
        assertTrue("等宽大号计时在绘制阶段读帧时钟，十二个字形只排一次版",
            clock.indexOf("face.measurer.measure(") in 0 until clock.indexOf("onDrawBehind {") &&
                clock.indexOf("face.elapsedMs()") > clock.indexOf("onDrawBehind {") && sheet.contains("fontFeatureSettings = \"tnum\""))
        val wave = sheet.substringAfter("private val RecorderWaveDraw").substringBefore("\n}\n").substringAfter("onDrawBehind {")
        assertTrue("波形在绘制阶段读帧时钟与真实电平", wave.contains("wave.elapsedMs()") && wave.contains("ring.fromNewest(back)"))
        assertFalse("零模糊", sheet.contains("blur(") || sheet.contains("Haze") || sheet.contains("layerBackdrop"))
        val button = sheet.substringAfter("internal fun RecordButton(").substringBefore("\n}\n")
        assertTrue("红色大胶囊 ≥56dp，按压回弹走全站同一个（只在图层里读）",
            button.contains("heightIn(min = 60.dp)") && button.contains("GlassPalette.recordButtonFill()") && button.contains(".pressRebound(interaction, PressRebound.BUTTON)"))
        assertFalse("录音按钮不震：一震就录进声纹里了", button.contains("aptic"))
        val dispose = sheet.substringAfter("DisposableEffect(Unit) {").substringBefore("\n    }\n")
        assertTrue("关闭 / 离开页面即停录", dispose.contains("cancelled.set(true)") && dispose.contains("job?.cancel()"))
        assertTrue("实时变声开启即停录", sheet.contains("if (!canCalibrate && stage == RecorderStage.RECORDING) stopRecording("))
        assertEquals("1/4 · 平常聊天", CalibrationPrompter.segmentTag(CalibrationPrompter.fine(0, Phase.RECORDING)))
        assertEquals("快标 · 5 秒", CalibrationPrompter.segmentTag(CalibrationPrompter.quick(Phase.RECORDING)))
        val capture = src("VoiceCalibrationCapture.kt")
        assertTrue("每 40 ms 报一次电平，取消即抛出",
            capture.contains("com.rvc.app.audio.VoiceCalibrationLevel.CHUNK_SAMPLES") && capture.contains("if(isCancelled()) throw java.util.concurrent.CancellationException("))
    }
}
