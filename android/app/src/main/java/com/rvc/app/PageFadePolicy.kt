/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * T-121 切换底栏页面时的淡入淡出（纯 JVM，可单测）：旧页先淡完，新页再淡进来。
 * 原来两页同时半透明地叠着画，150ms 里每一帧都要画两整页、再各开一块整屏缓冲；
 * 现在打开过的页面之间切换，任何一帧最多画一页，字也不会两页叠在一起。
 */
internal object PageFadePolicy {
    const val DURATION_MS = 150
    /** 进出时左右滑动的距离。 */
    const val SHIFT_DP = 18f

    /** [presence] 是这一页的到场程度（见 [PageStage]）：1 在场、0 离场，切换时两页一进一退、加起来是 1。来回切换也没有跳变。 */
    fun alpha(presence: Float): Float = ((presence - .5f) * 2f).coerceIn(0f, 1f)
}
