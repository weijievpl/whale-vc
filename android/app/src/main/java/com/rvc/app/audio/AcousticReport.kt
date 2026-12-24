/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import java.util.Locale

/**
 * 【声学 D3】遥测报告的声学两行（纯 JVM，可单测；只在生成报告时调用）：
 * - 「声学开关」：A1–D3 全套开关的实际状态，真机 A/B 一眼核对；
 * - 「声学修正（每分钟）」：各项修正按本次变声时长折算的每分钟次数 / 帧数。
 */
object AcousticReport {
    data class Counts(
        val limiterBlocks: Long = 0,
        val octaveFixes: Long = 0,
        val gapsFilled: Long = 0,
        val blipsRemoved: Long = 0,
        val spikesSmoothed: Long = 0,
        val rangeKneeFrames: Long = 0,
        val trackerKneeFrames: Long = 0,
        val trackerSoftenedFrames: Long = 0,
        val whisperFrames: Long = 0,
        val fryFrames: Long = 0,
        val transients: Long = 0,
    )

    fun switchLine(s: AcousticTuning.EngineSwitches, limiterOn: Boolean): String = listOf(
        "A1 限幅" to limiterOn,
        "A2 F0 后处理" to s.f0Refine,
        "A3 自适应淡化" to s.adaptiveCrossfade,
        "A4 包络对齐" to s.rmsAlign,
        "A5 按帧检索" to s.frameWeights,
        "B1 后级机架" to s.postRack,
        "C2 音域映射" to s.rangeMap,
        "C3 共振峰自动补偿" to s.formantShift,
        "D1 动态磨合" to s.tracker,
        "D2 语气保留" to s.prosody,
        "D3 瞬态保护" to s.transientGuard,
    ).joinToString(" · ") { (name, on) -> "$name=${if (on) "开" else "关"}" } +
        " · FCPE 阈值=" + String.format(Locale.US, "%.3f", s.fcpeThreshold)

    /** 不足 3 秒时只说采样不足，避免把几次修正放大成离谱的每分钟数。 */
    fun ratesLine(c: Counts, minutes: Double): String {
        if (!minutes.isFinite() || minutes < 0.05) return "采样不足（变声不到 3 秒）"
        fun r(v: Long) = String.format(Locale.US, "%.1f", v / minutes)
        return listOf(
            "限幅块" to c.limiterBlocks,
            "八度纠错" to c.octaveFixes,
            "清音补洞" to c.gapsFilled,
            "碎浊音" to c.blipsRemoved,
            "孤立跳变" to c.spikesSmoothed,
            "音域收拢帧" to c.rangeKneeFrames,
            "防破音帧" to c.trackerKneeFrames,
            "清音降检索帧" to c.trackerSoftenedFrames,
            "耳语气声帧" to c.whisperFrames,
            "气泡音帧" to c.fryFrames,
            "瞬态保护" to c.transients,
        ).joinToString(" · ") { (name, v) -> "$name ${r(v)}" } + String.format(Locale.US, "（共 %.1f 分钟）", minutes)
    }
}
