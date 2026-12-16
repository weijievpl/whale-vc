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

/** 声纹标定：「我的声纹」与「模型参考音」分区 + 跟读提词器与分段倒计时。 */
class CalibrationPrompterTest {

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun quickCueShowsTheScriptAndCountsDownFiveSeconds() {
        val idle = CalibrationPrompter.idle()
        assertNull("未开始也能预览", idle.mode)
        assertEquals("今天天气挺不错的，我用平时最舒服的声音试试这套变声自不自然。", idle.text)
        assertEquals("点下方按钮开始 · 共 5 秒", CalibrationPrompter.countdownLabel(idle, 0L))
        assertEquals("准备…看清这句再开口", CalibrationPrompter.countdownLabel(CalibrationPrompter.quick(Phase.PREPARE), 0L))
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
    fun myVoiceprintAndTheModelReferenceAreSeparateSections() {
        assertEquals("声纹标定", AudioPanelTokens.card(AudioCardKey.CALIBRATION).title)
        val panel = src("AudioExperiencePanel.kt")
        val card = panel.substringAfter("if (AudioCardKey.CALIBRATION in cards)").substringBefore("// ===== 子卡 5")
        val mine = card.indexOf("Text(\"我的个人声纹 · 直接对着麦克风说\"")
        val model = card.indexOf("Text(\"为当前模型导入参考音（可选）\"")
        assertTrue("先讲我的声纹，再讲可选的模型参考音", mine in 0 until model)
        val record = card.indexOf("text = if(canCalibrate)\"5 秒快标\" else \"引擎运行中\"")
        assertTrue("录音按钮在「我的声纹」块里", record in mine until model)
        val picker = card.indexOf("referencePicker.launch(arrayOf(\"audio/*\",\"video/*\"))")
        assertTrue("导入文件只在「模型参考音」块里", picker > model)
        assertTrue(card.contains("\"导入参考音频 / 视频（5–10 秒）\""))
        assertFalse("旧的含混文案不再出现", panel.contains("提取参考视频/音频") || panel.contains("无参考角色档案"))
    }

    @Test
    fun theTeleprompterFollowsEachRecordingStep() {
        val panel = src("AudioExperiencePanel.kt")
        val card = panel.substringAfter("if (AudioCardKey.CALIBRATION in cards)").substringBefore("// ===== 子卡 5")
        assertTrue("提词框在按钮上方", card.indexOf("CalibrationPrompterBox(cue) { cueNowMs }") in 0 until card.indexOf("\"5 秒快标\""))
        val quick = card.substringAfter("\"5 秒快标\"").substringBefore("\"25 秒精调\"")
        assertTrue("快标：开录前切到录音提词",
            quick.indexOf("CalibrationPrompter.quick(com.rvc.app.audio.CalibrationPrompter.Phase.RECORDING") in
                0 until quick.indexOf("VoiceCalibrationCapture.recordSeconds("))
        val fine = card.substringAfter("val segments=styles.mapIndexed { i, style ->").substringBefore("VoiceProfileAnalyzer.analyze(segments")
        assertTrue("精调：每段先准备、再切到录音并高亮当前段",
            fine.indexOf("CalibrationPrompter.fine(i,com.rvc.app.audio.CalibrationPrompter.Phase.PREPARE)") <
                fine.indexOf("CalibrationPrompter.fine(i,com.rvc.app.audio.CalibrationPrompter.Phase.RECORDING") &&
                fine.indexOf("CalibrationPrompter.Phase.RECORDING") < fine.indexOf("VoiceCalibrationCapture.recordSeconds(context,style.seconds)"))
        assertEquals("快标与精调结束都回到预览", 2, Regex(Regex.escape("cue=com.rvc.app.audio.CalibrationPrompter.idle()")).findAll(card).count())
        val ticker = panel.substringAfter("LaunchedEffect(cue) {").substringBefore("\n    }\n")
        assertTrue("只在录音中刷新倒计时", ticker.contains("if (cue.phase == com.rvc.app.audio.CalibrationPrompter.Phase.RECORDING)"))
        val box = panel.substringAfter("private fun CalibrationPrompterBox(").substringBefore("\n}\n")
        assertTrue("剩余秒数只在提词框里读", box.contains("countdownLabel(cue, nowMs())"))
        assertTrue("示范文案用大字", box.contains("Text(cue.text, fontSize = WhaleType.Headline"))
    }
}
