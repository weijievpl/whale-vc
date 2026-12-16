/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.inject.InjectMode

/**
 * 连通性检测的呈现（纯 JVM，可单测；去 AI 味 V3）。
 *
 * 旧版是 ①②③ 竖线步骤条 + 灰框说明（写着 outRingMs、AudioPolicy）+ 等宽 PASS / FAIL 徽标 + 红描边大按钮，
 * 像教程卡片。现在是一行「连通性检测」+ 右侧文字按钮「检测」，结果只用一行人话；
 * 只有部分通过或未通过时才在下方列出具体卡在哪一步。
 */
object VmicSelfTestPolicy {
    enum class Tone { NEUTRAL, BUSY, OK, WARN, FAIL }

    data class Line(val text: String, val tone: Tone, val showSteps: Boolean)

    enum class StepState { DONE, FAILED, PENDING }

    /** 面向用户的步骤名：不出现 AudioPolicy / outRingMs 等内部名词。 */
    fun steps(mode: InjectMode): List<String> = if (mode == InjectMode.SHIZUKU) {
        listOf("连接 Shizuku 服务", "注册音频通道", "确认低延迟与防回声")
    } else {
        listOf("写入测试音", "从麦克风录回", "比对声音特征")
    }

    fun line(
        testing: Boolean,
        injectRunning: Boolean,
        hasReport: Boolean,
        fullPass: Boolean,
        partial: Boolean,
        passCount: Int,
        totalCount: Int,
    ): Line = when {
        testing -> Line("正在检测…", Tone.BUSY, showSteps = false)
        !hasReport && !injectRunning -> Line("先打开上方主开关再检测", Tone.NEUTRAL, showSteps = false)
        !hasReport -> Line("尚未检测", Tone.NEUTRAL, showSteps = false)
        fullPass -> Line("全部正常 · $passCount/$totalCount", Tone.OK, showSteps = false)
        partial -> Line("部分正常 · $passCount/$totalCount", Tone.WARN, showSteps = true)
        else -> Line("未通过", Tone.FAIL, showSteps = true)
    }

    fun actionLabel(testing: Boolean, hasReport: Boolean): String = when {
        testing -> "检测中"
        hasReport -> "重新检测"
        else -> "检测"
    }

    /** 检测只在通道已开启且不在检测中时可点（不放点了没反应的按钮）。 */
    fun canStart(testing: Boolean, injectRunning: Boolean): Boolean = !testing && injectRunning

    /** stageReached = 已完成的步骤数；第一个没完成的步骤就是卡住的那一步。 */
    fun stepState(index: Int, stageReached: Int, fullPass: Boolean): StepState = when {
        fullPass || index < stageReached -> StepState.DONE
        index == stageReached.coerceAtLeast(0) -> StepState.FAILED
        else -> StepState.PENDING
    }
}
