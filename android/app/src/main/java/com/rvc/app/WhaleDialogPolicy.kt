/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 弹窗 / 底部弹层 / 按钮的统一尺寸与交互规则（纯 JVM，可单测；第四波 7a）。
 *
 * - 按钮可见高度只分三档：48（弹窗内整行操作）/ 44（弹窗底部按钮）/ 36（顶栏、卡片里的紧凑胶囊）；
 *   无论可见多高，触控热区一律 ≥48dp。
 * - 弹窗底部按钮：次要（取消 / 跳过）在左，主要在右；危险的主要操作用红色。
 * - 底部弹层：拖动把手下拉超过 1/4 高度或快速下甩即关闭，否则回弹。
 */
enum class WhaleButtonTier(val visualDp: Float, val fontSp: Float, val horizontalPaddingDp: Float) {
    LARGE(48f, 14f, 18f),
    MEDIUM(44f, 14f, 16f),
    SMALL(36f, 12f, 12f),
}

/** PLAIN：无底色无描边的主色文字按钮（抽屉右上角「完成」）。 */
enum class WhaleButtonStyle { SECONDARY, TONAL, PRIMARY, DANGER, PLAIN }

object WhaleDialogPolicy {
    const val MIN_TOUCH_DP = 48f
    const val SHEET_DISMISS_FRACTION = 0.25f
    const val SHEET_FLING_DP_PER_S = 1200f

    /** 可滚动弹层最高占屏高的比例：顶部始终露出一截暗化背景，提示这是可下拉关闭的抽屉。 */
    const val SHEET_MAX_HEIGHT_FRACTION = 0.92f

    /** 触控热区高度：不低于 48dp。 */
    fun touchHeightDp(tier: WhaleButtonTier): Float = maxOf(tier.visualDp, MIN_TOUCH_DP)

    /** 弹窗主要按钮的样式：危险操作为红色，其余为主色实心。 */
    fun confirmStyle(danger: Boolean): WhaleButtonStyle = if (danger) WhaleButtonStyle.DANGER else WhaleButtonStyle.PRIMARY

    /** 弹层只允许向下拖，不会被拖离底边以上。 */
    fun clampDrag(currentPx: Float, deltaPx: Float): Float {
        val next = currentPx + deltaPx
        return if (next.isNaN() || next < 0f) 0f else next
    }

    /** 松手时是否关闭：拖过弹层高度 1/4，或向下甩动足够快。 */
    fun shouldDismissSheet(dragPx: Float, sheetHeightPx: Float, velocityPxPerS: Float, density: Float): Boolean {
        if (dragPx <= 0f) return false
        val farEnough = sheetHeightPx > 0f && dragPx >= sheetHeightPx * SHEET_DISMISS_FRACTION
        val flung = velocityPxPerS >= SHEET_FLING_DP_PER_S * density.coerceAtLeast(0.5f)
        return farEnough || flung
    }
}
