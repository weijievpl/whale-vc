/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * T-119 首页三支滑杆的取值规则（纯 JVM，可单测）。
 * 一格是音调 1 个半音、百分比 5%：首页滑杆只有手指宽几格，做粗调；1% 的精细值在完整参数弹层里拖。
 * 已有的精细值（比如 72%）照实显示，不拖就不会被取整。
 */
internal enum class VoiceDial(val label: String, val unit: String, val min: Float, val max: Float, private val cells: Int) {
    PITCH("音调", "半音", -12f, 12f, 24),
    TIMBRE("音色度", "", 0f, 1f, 20),
    LOUDNESS("音量比", "", 0f, 1f, 20);

    /** 读屏用的中间刻度数（不含两端）。 */
    val steps: Int get() = cells - 1

    /** 相邻两格差多少。 */
    val step: Float get() = (max - min) / cells

    /** 彩色一段从哪里画起：音调从正中的 0 往两边，百分比从最左边。 */
    val origin: Float get() = if (this == PITCH) .5f else 0f

    fun fraction(value: Float): Float =
        if (value.isNaN()) 0f else ((value - min) / (max - min)).coerceIn(0f, 1f)

    /** 手指位置（0..1）落在哪一格上。 */
    fun snap(fraction: Float): Float = min + (max - min) * (fraction.coerceIn(0f, 1f) * cells).roundToInt() / cells

    fun moved(from: Float, deltaPx: Float, widthPx: Float): Float =
        if (widthPx <= 0f) from else (from + deltaPx / widthPx).coerceIn(0f, 1f)

    fun differs(next: Float, current: Float): Boolean = abs(next - current) > 1e-4f

    fun text(value: Float): String = if (this == PITCH) BusHomeCopy.signed(value.roundToInt()) else BusHomeCopy.percent(value)

    /** T-133：这支滑杆对 [role] 不起作用的原因；起作用返回 null。 */
    fun idleReason(role: RoleInfo?): String? = when {
        role == null -> null
        this == PITCH && !role.pitched -> "模型没有音高"
        this == TIMBRE && !role.indexed -> "没有检索索引"
        else -> null
    }
}

/** 参数对当前音色不起作用时，数值的位置写这个。 */
internal const val IDLE_PARAM = "不适用"
