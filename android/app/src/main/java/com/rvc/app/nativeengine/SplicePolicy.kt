/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/**
 * 【声学 A3】块间拼接方式的选择（纯 JVM，可单测）。
 *
 * 相位锁定（ph0）真正生效时，上一块的前视尾巴与新块开头是同一段时间、同一相位，固定 50ms 淡化就是同相混合；
 * 此时 SOLA 每块平移 ±几毫秒反而会引入时间抖动、破坏 ph0 对齐。PhaseLock.prepare 找不到 l_sin_gen 结构的模型
 * 会静默回退到原模型（每块正弦激励从相位 0 起算），这类模型才需要 SOLA 找同相点。
 */
internal object SplicePolicy {
    fun effective(mode: NativeEngineConfig.SpliceMode, phaseLocked: Boolean): NativeEngineConfig.SpliceMode = when (mode) {
        NativeEngineConfig.SpliceMode.AUTO ->
            if (phaseLocked) NativeEngineConfig.SpliceMode.FIXED_FADE else NativeEngineConfig.SpliceMode.SOLA
        else -> mode
    }

    /** 遥测报告头里的拼接描述。 */
    fun label(configured: NativeEngineConfig.SpliceMode, effective: NativeEngineConfig.SpliceMode?, phaseLocked: Boolean): String {
        val actual = when (effective) {
            null -> "未开始"
            NativeEngineConfig.SpliceMode.FIXED_FADE -> "固定淡化"
            else -> "SOLA2"
        }
        val why = if (phaseLocked) "相位锁定" else "无相位锁定"
        val origin = if (configured == NativeEngineConfig.SpliceMode.AUTO) "自动" else "手动"
        return "$actual（$origin · $why）"
    }
}

/** 【声学 A3】合成线程写、报告生成时读的拼接状态。 */
internal class SpliceState {
    @Volatile var configured: NativeEngineConfig.SpliceMode = NativeEngineConfig.SpliceMode.AUTO
    @Volatile var effective: NativeEngineConfig.SpliceMode? = null
    @Volatile var phaseLocked: Boolean = false

    fun label(): String = SplicePolicy.label(configured, effective, phaseLocked)
}
