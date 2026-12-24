/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import kotlin.math.floor

/** 触感按「发生了什么」分，不按震动波形分。 */
enum class WhaleHaptic {
    /** 拖动时跨过一个刻度，最轻。 */
    TICK,

    /** 选中另一项、拖到了头。 */
    PICK,

    /** 开关打开 / 关上。 */
    ON, OFF,

    /** 长按抓住了东西，或一次有分量的动作。 */
    HOLD,
}

/** 纯 JVM：哪种触感对应系统的哪个常量，以及拖动时什么时候该震。 */
object WhaleHapticPolicy {
    /** 两次刻度之间至少隔这么久；划得再快也是一粒一粒的，不会连成一片嗡嗡声。 */
    const val TICK_GAP_MS = 28L

    /** 一根滑杆上最多这么多个刻度。 */
    const val MAX_NOTCHES = 40
    private const val DEFAULT_NOTCHES = 20
    private val MULTIPLES = intArrayOf(1, 2, 5, 10, 20, 50)

    /**
     * 系统触感常量。原来用的 TEXT_HANDLE_MOVE 在安卓里默认是不震的（要厂商单独打开），这里一律不用；
     * 安卓 14 才有的刻度 / 开关触感，在更早的系统上换成手感最接近的那一个。
     */
    fun constant(kind: WhaleHaptic, sdk: Int): Int {
        val fine = sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        return when (kind) {
            WhaleHaptic.TICK -> if (fine) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK else HapticFeedbackConstants.CLOCK_TICK
            WhaleHaptic.PICK -> if (fine) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CONTEXT_CLICK
            WhaleHaptic.ON -> if (fine) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.CONTEXT_CLICK
            WhaleHaptic.OFF -> if (fine) HapticFeedbackConstants.TOGGLE_OFF else HapticFeedbackConstants.CLOCK_TICK
            WhaleHaptic.HOLD -> HapticFeedbackConstants.LONG_PRESS
        }
    }

    fun tickDue(nowMs: Long, lastMs: Long): Boolean = nowMs - lastMs >= TICK_GAP_MS

    /** 滑杆上相邻两个刻度隔多远：步进太细就几格并成一个刻度，没有步进就均分成 [DEFAULT_NOTCHES] 段。 */
    fun notch(min: Float, max: Float, step: Float): Float {
        val span = max - min
        if (span <= 0f) return 0f
        if (step > 0f) for (times in MULTIPLES) if (span / (step * times) <= MAX_NOTCHES + .5f) return step * times
        return span / DEFAULT_NOTCHES
    }

    /** 数值从 [from] 拖到 [to] 该不该震：到头重一点，跨过刻度轻一点，还在同一个刻度里就不震。 */
    fun whileSliding(from: Float, to: Float, min: Float, max: Float, step: Float): WhaleHaptic? {
        val width = notch(min, max, step)
        if (width <= 0f || from.isNaN() || to.isNaN() || from == to) return null
        if (to <= min || to >= max) return WhaleHaptic.PICK
        fun cell(value: Float): Float = floor((value - min) / width + 1e-3f)
        return if (cell(from) != cell(to)) WhaleHaptic.TICK else null
    }
}

/**
 * 全站唯一的触感出口。走 View 的接口：系统的「触感反馈」开关关着就不震，不需要震动权限。
 * 只在主线程的点击与手势里调用。
 */
class WhaleHaptics internal constructor(private val view: View) {
    private var lastTickMs = 0L

    fun perform(kind: WhaleHaptic) {
        if (kind == WhaleHaptic.TICK) {
            val now = SystemClock.uptimeMillis()
            if (!WhaleHapticPolicy.tickDue(now, lastTickMs)) return
            lastTickMs = now
        }
        view.performHapticFeedback(WhaleHapticPolicy.constant(kind, Build.VERSION.SDK_INT))
    }

    /** 开关拨到了哪一边，就给哪一边的手感。 */
    fun toggled(on: Boolean) = perform(if (on) WhaleHaptic.ON else WhaleHaptic.OFF)

    /** 点了单选里的一项；点的就是正在用的那一项时不震。 */
    fun picked(already: Boolean) {
        if (!already) perform(WhaleHaptic.PICK)
    }
}

@Composable
fun rememberWhaleHaptics(): WhaleHaptics {
    val view = LocalView.current
    return remember(view) { WhaleHaptics(view) }
}
