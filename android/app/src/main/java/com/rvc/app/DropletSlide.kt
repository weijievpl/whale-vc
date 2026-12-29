/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.withFrameNanos
import kotlin.math.abs
import kotlin.math.exp

/**
 * 底栏的胶囊自己滑完剩下的 [from] 席，见 [SeatFlow]。力道和页面滑过去时一样，到了就停，不冲过头再荡回来。
 * 换页的那一帧多半要慢一点，新的一页这时才开始干活：再慢的一帧也只当 [SLOWEST] 算，胶囊晚一点到，但不会突然往前蹿一截。
 */
internal suspend fun slideHome(from: Float, velocity: Float, left: (Float) -> Unit) {
    var gap = from
    var speed = velocity
    var before = withFrameNanos { it }
    while (abs(gap) > ARRIVED) {
        val now = withFrameNanos { it }
        val seconds = (now - before).coerceAtMost(SLOWEST) / 1e9f
        before = now
        // 不来回晃的弹簧，往前走 [seconds] 秒。
        val pull = speed + STIFF * gap
        val fade = exp(-STIFF * seconds)
        gap = (gap + pull * seconds) * fade
        speed = (speed - STIFF * pull * seconds) * fade
        if (gap * from <= 0f) return
        left(gap)
    }
}

/** 和页面滑过去的那根弹簧一样硬：24.5 的平方是 600，见 [PagerRail]。 */
private const val STIFF = 24.5f

/** 一席大约三百个像素，差不到一个就算到了。 */
private const val ARRIVED = .003f
private const val SLOWEST = 16_666_667L
