/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.inject.InjectMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 去 AI 味 V3：连通性检测像原生系统工具：一行 + 文字按钮，结果一行人话，只有出问题才列出卡住的步骤。 */
class VmicSelfTestNativeTest {

    private val p = VmicSelfTestPolicy
    private fun line(testing: Boolean = false, running: Boolean = true, report: Boolean = true, full: Boolean = false, partial: Boolean = false, pass: Int = 0, total: Int = 3) =
        p.line(testing, running, report, full, partial, pass, total)

    @Test
    fun resultIsOneLineOfPlainLanguage() {
        assertEquals("正在检测…", line(testing = true).text)
        assertEquals("先打开上方主开关再检测", line(running = false, report = false).text)
        assertEquals("尚未检测", line(report = false).text)
        assertEquals("全部正常 · 3/3", line(full = true, pass = 3).text)
        assertFalse("全部通过时不展开步骤", line(full = true, pass = 3).showSteps)
        assertEquals(VmicSelfTestPolicy.Tone.WARN, line(partial = true, pass = 2).tone)
        assertTrue(line(partial = true, pass = 2).showSteps)
        assertEquals("未通过", line().text)
        assertTrue("未通过时列出卡住的步骤", line().showSteps)
        val all = listOf(line(testing = true), line(report = false), line(full = true, pass = 3), line(partial = true, pass = 1), line())
        assertTrue("不再出现 PASS / FAIL", all.none { it.text.contains("PASS") || it.text.contains("FAIL") })
    }

    @Test
    fun stepsAreUserFacingAndPinpointTheFailure() {
        for (mode in listOf(InjectMode.SHIZUKU, InjectMode.ROOT)) {
            val steps = p.steps(mode)
            assertEquals(3, steps.size)
            assertTrue("不出现内部名词", steps.none { it.contains("AudioPolicy") || it.contains("outRingMs") })
        }
        assertEquals(VmicSelfTestPolicy.StepState.DONE, p.stepState(0, stageReached = 1, fullPass = false))
        assertEquals(VmicSelfTestPolicy.StepState.FAILED, p.stepState(1, stageReached = 1, fullPass = false))
        assertEquals(VmicSelfTestPolicy.StepState.PENDING, p.stepState(2, stageReached = 1, fullPass = false))
        assertEquals(VmicSelfTestPolicy.StepState.DONE, p.stepState(2, stageReached = 1, fullPass = true))
        assertEquals("检测", p.actionLabel(testing = false, hasReport = false))
        assertEquals("重新检测", p.actionLabel(testing = false, hasReport = true))
        assertFalse("通道未开启时检测按钮不可点（不放点了没反应的按钮）", p.canStart(testing = false, injectRunning = false))
        assertFalse(p.canStart(testing = true, injectRunning = true))
        assertTrue(p.canStart(testing = false, injectRunning = true))
    }

    @Test
    fun tutorialCardLookIsGone() {
        val vmic = File("src/main/java/com/rvc/app/GlassVmicScreen.kt").readText().replace("\r\n", "\n")
        val check = vmic.substringAfter("// ===== 【去 AI 味 V3】连通性检测")
        for (gone in listOf("\"PASS", "\"FAIL", "outRingMs", "AudioPolicy", "glassWell(", "primaryRim()", "FontFamily.Monospace", "\"连通性自检\"")) {
            assertFalse("检测区已移除 $gone", check.contains(gone))
        }
        assertFalse("不再有竖线步骤条", vmic.contains("self-test-step-border"))
        assertTrue("文字按钮", check.contains("style = WhaleButtonStyle.PLAIN") && check.contains("enabled = VmicSelfTestPolicy.canStart(selfTesting, injectRunning)"))
        assertTrue("只有出问题才列步骤", check.contains("if (selfLine.showSteps) {"))
        assertTrue("真实检测", check.contains("val report = vm.selfTestInject()"))
        assertTrue("结果礼貌播报", check.contains("liveRegion = LiveRegionMode.Polite"))
    }
}
