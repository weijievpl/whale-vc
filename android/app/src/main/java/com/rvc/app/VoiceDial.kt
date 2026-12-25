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

    /** 数值在滑杆上的位置，不收进两头：自动移调能给到 +13，比这支滑杆的 ±12 远。 */
    fun position(value: Float): Float = if (value.isNaN()) 0f else (value - min) / (max - min)

    /** 圆钮画在哪里（0..1）。 */
    fun fraction(value: Float): Float = position(value).coerceIn(0f, 1f)

    /** 手指位置落在哪一格上。[start] 是按下去时的位置：本来就在滑杆外面的值按住不动不改，往回一格是一格，但不能再往外拖。 */
    fun snap(position: Float, start: Float = .5f): Float =
        min + (max - min) * (inReach(position, start) * cells).roundToInt() / cells

    fun moved(from: Float, deltaPx: Float, widthPx: Float, start: Float = .5f): Float =
        if (widthPx <= 0f) from else inReach(from + deltaPx / widthPx, start)

    private fun inReach(position: Float, start: Float): Float = position.coerceIn(minOf(0f, start), maxOf(1f, start))

    fun differs(next: Float, current: Float): Boolean = abs(next - current) > 1e-4f

    fun text(value: Float): String = if (this == PITCH) BusHomeCopy.signed(value.roundToInt()) else BusHomeCopy.percent(value)

    /** T-133：这支滑杆对 [role] 不起作用的原因；起作用返回 null。 */
    fun idleReason(role: RoleInfo?): String? = when {
        role == null -> null
        this == PITCH && !role.pitched -> "这个音色没有音高"
        this == TIMBRE && !role.indexed -> "没有索引文件"
        else -> null
    }
}

/** 参数对当前音色不起作用时，数值的位置写这个。 */
internal const val IDLE_PARAM = "不适用"
