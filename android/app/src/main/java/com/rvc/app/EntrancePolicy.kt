/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 区块错峰入场动画的播放规则（纯 JVM，可单测；去 AI 味 G5）。
 *
 * 旧版每次切 Tab、每个页面首次出现都让各段依次淡入上浮（首页 6 段、机架 7 段、设置 8 段），
 * 是典型的模板动效，也让 120Hz 下切页多出一串过渡帧。现在只在冷启动首屏的一个短窗口内播放一次，
 * 之后切 Tab / 首次进入其它页一律零延迟直出；减弱动效时从不播放。
 */
object EntrancePolicy {
    /** 冷启动首屏窗口：第一次请求入场动画起算。 */
    const val COLD_START_WINDOW_MS = 1_200L
    const val STEP_DELAY_MS = 24
    const val MAX_DELAY_MS = 96
    const val FADE_MS = 220
    const val SLIDE_MS = 260

    @Volatile
    private var windowStartMs = -1L

    fun shouldAnimate(nowMs: Long, reduceMotion: Boolean): Boolean {
        if (reduceMotion) return false
        val start = windowStartMs.takeIf { it >= 0 } ?: nowMs.also { windowStartMs = it }
        return nowMs - start in 0..COLD_START_WINDOW_MS
    }

    fun delayMs(index: Int): Int = (index * STEP_DELAY_MS).coerceIn(0, MAX_DELAY_MS)

    /** 仅供单测：模拟一次新的冷启动。 */
    internal fun resetForTest() {
        windowStartMs = -1L
    }
}
