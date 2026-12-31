/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 弹窗 / 底部弹层 / 按钮的统一尺寸与交互规则（纯 JVM，可单测；第四波 7a）。
 *
 * - 按钮可见高度只分三档：44（弹窗内整行操作）/ 40（弹窗底部按钮）/ 32（顶栏、卡片里的紧凑胶囊）；
 *   无论可见多高，触控热区一律 ≥48dp。排版只占 [WhaleDialogPolicy.SLOT_DP]，不足的由 Compose 自己往外补。
 * - 弹窗底部按钮：次要（取消 / 跳过）在左，主要在右；危险的主要操作用红色。
 * - 底部弹层：拖动把手下拉超过 1/4 高度或快速下甩即关闭，否则回弹。
 */
enum class WhaleButtonTier(val visualDp: Float, val fontSp: Float, val horizontalPaddingDp: Float) {
    LARGE(44f, 14f, 16f),
    MEDIUM(40f, 14f, 14f),
    SMALL(32f, 12f, 12f),
}

/** PLAIN：无底色无描边的主色文字按钮（抽屉右上角「完成」）。 */
enum class WhaleButtonStyle { SECONDARY, TONAL, PRIMARY, DANGER, PLAIN }

object WhaleDialogPolicy {
    const val MIN_TOUCH_DP = 48f

    /**
     * 【T-225】按钮、胶囊、分段、滑杆在排版里最少占多高。可点控件比 48dp 小的时候，Compose 会把热区往四周补到 48dp，
     * 每边 4dp。两排之间隔 [STACK_GAP_DP] 以上，两边都补得满；挨得最近的（机架的滑杆、成行的标签）隔 [TIGHT_GAP_DP]，
     * 中间那点地方一人一半，每排还有 44dp。
     */
    const val SLOT_DP = 40f
    const val STACK_GAP_DP = 8f
    const val TIGHT_GAP_DP = 4f

    /** 上下两排都是 [slotDp] 高、隔 [gapDp] 时，每排实际能点中的高度。 */
    fun hotHeightDp(slotDp: Float, gapDp: Float): Float = minOf(maxOf(slotDp, MIN_TOUCH_DP), slotDp + gapDp)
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
