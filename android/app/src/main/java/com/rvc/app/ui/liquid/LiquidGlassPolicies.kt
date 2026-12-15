/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.liquid

import kotlin.math.roundToInt

/** Pure policies for the liquid tab bar; Compose/Android wrappers stay outside JVM logic. */
internal object LiquidGlassPolicies {
    const val TAB_COUNT = 5
    const val RUBBER_BAND_DP = 4f
    const val PRESSED_SCALE = 78f / 56f

    fun clampIndex(index: Int, tabsCount: Int = TAB_COUNT): Int = index.coerceIn(0, (tabsCount - 1).coerceAtLeast(0))
    fun visualSelectedIndex(dragging: Boolean, dragFraction: Float, selectedIndex: Int, tabsCount: Int): Int =
        if (dragging && !dragFraction.isNaN()) clampIndex(kotlin.math.round(dragFraction).toInt(), tabsCount)
        else clampIndex(selectedIndex, tabsCount)
    fun indexAt(x: Float, width: Float, tabsCount: Int = TAB_COUNT): Int {
        if (tabsCount <= 1 || width <= 0f) return 0
        return clampIndex(((x.coerceIn(0f, width) / width * tabsCount) - .5f).roundToInt(), tabsCount)
    }
    fun rubberBand(overrunPx: Float, density: Float): Float {
        if (overrunPx == 0f || density <= 0f) return 0f
        val max = RUBBER_BAND_DP * density
        val amount = kotlin.math.abs(overrunPx)
        val resisted = max * (1f - 1f / (amount / max + 1f))
        return resisted.coerceAtMost(max) * kotlin.math.sign(overrunPx)
    }
    /**
     * 底栏图标/文字高亮跟随胶囊的**实际渲染位置**，而不是目标页序号：
     * 胶囊左缘位于 [indicatorLeftPx]，每格宽 [slotWidthPx]；胶囊正好压在第 [index] 格上时为 1，
     * 偏离一整格及以上为 0，中间线性过渡。这样点击切页时颜色随胶囊一起“滑过去”，
     * 不会出现胶囊还没到、目标图标已经先亮起的错位。宽度未知（首帧未测量）时返回 NaN，由调用方回退到选中态。
     */
    fun highlightFraction(indicatorLeftPx: Float, slotWidthPx: Float, index: Int): Float {
        if (slotWidthPx <= 0f || indicatorLeftPx.isNaN()) return Float.NaN
        val distance = kotlin.math.abs(indicatorLeftPx / slotWidthPx - index)
        return (1f - distance).coerceIn(0f, 1f)
    }
    fun snapPosition(x: Float, width: Float, tabsCount: Int = TAB_COUNT): Int = indexAt(x, width, tabsCount)
    fun springTargets() = listOf(
        SpringTarget(1f, 1000f, .001f), SpringTarget(.5f, 300f, .01f),
        SpringTarget(1f, 1000f, .001f), SpringTarget(.6f, 250f, .001f), SpringTarget(.7f, 250f, .001f),
    )
}

/** Pointer-independent drag policy: track continuously, commit selection only on release. */
internal class ReleaseCommitDrag {
    var dragPosition: Float = 0f
        private set
    var lastSlot: Int = 0
        private set
    private var widthPx: Float = 0f
    private var count: Int = 1
    private var active = false
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var slopPx = 8f

    fun onDown(xPx: Float, widthPx: Float, tabsCount: Int, yPx: Float = 0f, touchSlopPx: Float = 8f): Int {
        this.widthPx = widthPx.coerceAtLeast(0f)
        this.count = tabsCount.coerceAtLeast(1)
        downX = xPx
        downY = yPx
        slopPx = touchSlopPx.coerceAtLeast(0f)
        dragging = false
        val unit = this.widthPx / this.count
        val initialPos = if (unit > 0f) (xPx / unit).coerceIn(0f, this.count - 0.0001f) else 0f
        dragPosition = initialPos
        lastSlot = initialPos.toInt().coerceIn(0, this.count - 1)
        active = true
        return lastSlot
    }

    fun onMove(xPx: Float, yPx: Float = downY): Int {
        if (!active) return lastSlot
        if (!dragging) {
            val dx = xPx - downX
            val dy = yPx - downY
            if (kotlin.math.abs(dx) <= slopPx || kotlin.math.abs(dx) < kotlin.math.abs(dy)) return lastSlot
            dragging = true
        }
        val unit = widthPx / count
        dragPosition = if (unit > 0f) (xPx / unit).coerceIn(0f, count - 0.0001f) else 0f
        lastSlot = dragPosition.toInt().coerceIn(0, count - 1)
        return lastSlot
    }

    fun onRelease(): Int {
        active = false
        dragging = false
        return lastSlot
    }

    fun isActive(): Boolean = active
    fun isDragging(): Boolean = dragging
}
internal data class SpringTarget(val dampingRatio: Float, val stiffness: Float, val visibilityThreshold: Float)
