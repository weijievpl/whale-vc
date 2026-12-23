/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

/**
 * 控制台提前备好（纯 JVM，可单测；T-129）。
 *
 * 展开慢，慢在现建窗口、现排界面。胶囊停稳之后趁空先把控制台排好，挂着但不显示：没有画面，也接不到触摸；
 * 点开时只要摆好位置亮出来。拆旧换新全在主线程，所以避开胶囊自己的动画和正在进行的拖动。
 */
internal object IslandPrewarmPolicy {
    /** 胶囊出现后再等这么久才动手：它自己的出场动画这时已经走完了。 */
    const val DELAY_MS = 420L

    enum class Step { SKIP, LATER, PREPARE }

    /** 排版时用到的一切。有一项变了，备好的那一扇就对不上了，要重新排。 */
    data class Key(
        val display: IslandLayoutStabilityPolicy.DisplaySizePx,
        val density: Float,
        val fontScale: Float,
        val reduced: Boolean,
        val mode: IslandTriggerMode,
    )

    /** [shown] 是屏幕上那扇窗口的样子；[ready] 是已经备好了一扇。 */
    fun next(shown: IslandPresence?, leaving: Boolean, dragging: Boolean, ready: Boolean): Step = when {
        ready || leaving || shown != IslandPresence.CAPSULE -> Step.SKIP
        dragging -> Step.LATER
        else -> Step.PREPARE
    }
}
