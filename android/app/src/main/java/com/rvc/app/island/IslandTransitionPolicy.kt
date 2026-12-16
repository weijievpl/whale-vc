/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

/** 展开面板的进场几何：从收起态胶囊所在位置（轴心）以胶囊宽度比例「长」成整块面板。 */
data class IslandEnterGeometry(val pivotFractionX: Float, val startScaleX: Float) {
    companion object {
        val Default = IslandEnterGeometry(pivotFractionX = 0.5f, startScaleX = IslandTransitionPolicy.MIN_START_SCALE_X)
    }
}

/**
 * 灵动岛展开 / 收起过渡（纯 JVM，可单测；第三波 6a）。
 *
 * 旧版展开 / 收起是直接销毁窗口再新建，中间没有任何过渡。现在：
 *  - 展开：先挂上新窗口（面板内容从透明、按胶囊比例缩小的状态开始），[HANDOFF_MS] 后再拆旧胶囊窗口，
 *    面板以胶囊所在位置为轴心用弹簧长成整块；
 *  - 收起：总线先置 expanded = false 让面板播反向动画，[EXIT_MS] 后再换回胶囊窗口；期间再次展开会取消这次换窗。
 * 全程只改 graphicsLayer 的缩放 / 透明度，不做任何跨窗模糊，也不在动画里逐帧改 WindowManager 布局。
 */
object IslandTransitionPolicy {
    /** 收起反向动画时长；动画结束后才换回胶囊窗口。 */
    const val EXIT_MS = 180L
    /** 新窗口挂上后再拆旧窗口的交接延时（约 3 帧 @60Hz），避免两次窗口切换之间出现空白帧。 */
    const val HANDOFF_MS = 48L
    const val START_SCALE_Y = 0.3f
    const val MIN_START_SCALE_X = 0.25f
    const val ENTER_DAMPING = 0.86f
    const val ENTER_STIFFNESS = 520f
    /** 收起后胶囊重新出现时的淡入时长。 */
    const val CAPSULE_FADE_IN_MS = 160

    fun pivotFraction(capsuleCenterPx: Float, panelLeftPx: Float, panelWidthPx: Float): Float =
        if (panelWidthPx <= 0f) 0.5f else ((capsuleCenterPx - panelLeftPx) / panelWidthPx).coerceIn(0f, 1f)

    fun startScaleX(pillWidthPx: Float, panelWidthPx: Float): Float =
        if (panelWidthPx <= 0f || pillWidthPx <= 0f) MIN_START_SCALE_X else (pillWidthPx / panelWidthPx).coerceIn(MIN_START_SCALE_X, 1f)

    fun enterGeometry(capsuleCenterPx: Float, pillWidthPx: Float, panelLeftPx: Float, panelWidthPx: Float): IslandEnterGeometry =
        IslandEnterGeometry(
            pivotFractionX = pivotFraction(capsuleCenterPx, panelLeftPx, panelWidthPx),
            startScaleX = startScaleX(pillWidthPx, panelWidthPx),
        )

    /** 只有「展开 → 收起」需要先播反向动画再换窗；其余切换立即生效。 */
    fun shouldDeferCollapse(wasExpanded: Boolean, wantExpanded: Boolean): Boolean = wasExpanded && !wantExpanded

    fun lerp(start: Float, stop: Float, fraction: Float): Float = start + (stop - start) * fraction
}
