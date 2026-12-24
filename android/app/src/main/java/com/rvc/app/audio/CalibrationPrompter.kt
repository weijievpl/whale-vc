/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import kotlin.math.ceil

/**
 * 声纹标定的跟读提词器（纯 JVM，可单测）：界面用大字显示当前该念的示范文案与剩余秒数，用户照着念即可。
 *
 * - 3 秒建议：一句短话，只为算参数，不存声纹；
 * - 5 秒快标：一句日常话；
 * - 25 秒四段精调：平常聊天 / 开心上扬 / 轻声气音 / 清辅音咬字（6 + 6 + 6 + 7 秒），自动高亮并切到当前段。
 * 每段先「准备」[PREPARE_MS]（让用户看清文案），再开始录音倒计时。第一段的准备时间没人说话，正好听一下房间有多吵。
 */
object CalibrationPrompter {
    const val TUNE_TEXT = "今天天气不错，我用平时的声音说话。"
    const val QUICK_TEXT = "今天天气挺不错的，我用平时最舒服的声音试试这套变声自不自然。"
    const val PREPARE_MS = 1_200L

    enum class Mode { TUNE, QUICK, FINE }
    enum class Phase { IDLE, PREPARE, RECORDING, ANALYZING }

    data class Cue(
        val mode: Mode?,
        val phase: Phase,
        /** 精调的段号（0 起）；快标恒为 0。 */
        val index: Int,
        val total: Int,
        val title: String,
        val text: String,
        val seconds: Int,
        /** 开始录音的单调时钟（毫秒）；只在 [Phase.RECORDING] 有意义。 */
        val startedAtMs: Long = 0L,
    )

    private val styles get() = VoiceProfileAnalyzer.Style.entries

    /** 还没开始：预览快标要念的一句话。 */
    fun idle(): Cue = Cue(
        mode = null, phase = Phase.IDLE, index = 0, total = 1,
        title = "预览 · 5 秒快标要念的一句话",
        text = QUICK_TEXT,
        seconds = VoiceProfileAnalyzer.QUICK_SECONDS,
    )

    fun tune(phase: Phase, startedAtMs: Long = 0L): Cue = Cue(
        mode = Mode.TUNE, phase = phase, index = 0, total = 1,
        title = "3 秒建议 · 用平时的声音",
        text = TUNE_TEXT,
        seconds = TuningAdvisor.TALK_SECONDS,
        startedAtMs = startedAtMs,
    )

    fun quick(phase: Phase, startedAtMs: Long = 0L): Cue = Cue(
        mode = Mode.QUICK, phase = phase, index = 0, total = 1,
        title = "5 秒快标 · 用平时最舒服的声音",
        text = QUICK_TEXT,
        seconds = VoiceProfileAnalyzer.QUICK_SECONDS,
        startedAtMs = startedAtMs,
    )

    fun fine(index: Int, phase: Phase, startedAtMs: Long = 0L): Cue {
        val i = index.coerceIn(0, styles.size - 1)
        val style = styles[i]
        return Cue(
            mode = Mode.FINE, phase = phase, index = i, total = styles.size,
            title = "第 ${i + 1}/${styles.size} 段 · ${style.label}",
            text = style.prompt,
            seconds = style.seconds,
            startedAtMs = startedAtMs,
        )
    }

    fun analyzing(mode: Mode): Cue = Cue(
        mode = mode, phase = Phase.ANALYZING, index = 0, total = 1,
        title = if (mode == Mode.TUNE) "正在算参数" else "正在分析你的声纹",
        text = if (mode == Mode.TUNE) "录音只在内存里分析，算完即丢。" else "录音只在内存里分析，算完即丢，只保存统计数字。",
        seconds = 0,
    )

    /** 录音中的剩余秒数（向上取整，夹在 0..seconds）；其余阶段返回整段秒数。 */
    fun remainingSeconds(cue: Cue, nowMs: Long): Int {
        if (cue.phase != Phase.RECORDING) return cue.seconds
        val leftMs = cue.startedAtMs + cue.seconds * 1_000L - nowMs
        return ceil(leftMs / 1_000.0).toInt().coerceIn(0, cue.seconds)
    }

    /** 准备时的那一行：第一段要先听房间，请人别出声；后面几段只是让人看清词。 */
    fun prepareLabel(cue: Cue): String = if (cue.index == 0) "先别出声，听一下房间有多吵" else "准备…看清这句再开口"

    fun countdownLabel(cue: Cue, nowMs: Long): String = when (cue.phase) {
        Phase.IDLE -> "点下方按钮开始 · 共 ${cue.seconds} 秒"
        Phase.PREPARE -> prepareLabel(cue)
        Phase.RECORDING -> "还剩 ${remainingSeconds(cue, nowMs)} 秒"
        Phase.ANALYZING -> "分析中…"
    }

    /** 录音机顶部的极简段标：「建议 · 3 秒」「快标 · 5 秒」，精调「1/4 · 平常聊天」。 */
    fun segmentTag(cue: Cue): String = when (cue.mode) {
        Mode.FINE -> "${cue.index + 1}/${cue.total} · ${styles[cue.index.coerceIn(0, styles.size - 1)].label}"
        Mode.TUNE -> "建议 · ${cue.seconds} 秒"
        Mode.QUICK -> "快标 · ${cue.seconds} 秒"
        null -> "预览"
    }

    /** 精调四段的进度条文字（当前段由界面高亮）。 */
    fun segmentLabels(): List<String> = styles.map { "${it.label} ${it.seconds}s" }
}
