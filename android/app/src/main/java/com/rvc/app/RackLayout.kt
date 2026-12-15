package com.rvc.app

import kotlin.math.roundToInt

/**
 * 机架页布局几何（纯 JVM，可单测）。
 *
 * 阶段 2-3（第 2 页）：留白、卡片间距、卡片内边距与触控尺寸全部派生自模型库 / 总线首页，
 * 三页共享同一套节奏，改一处即同步。
 */
object RackGeometry {
    const val PAGE_SIDE_PADDING_DP = ModelLibraryGeometry.PAGE_SIDE_PADDING_DP
    const val SECTION_SPACING_DP = ModelLibraryGeometry.GRID_SPACING_DP
    const val CARD_PADDING_DP = BusHomeGeometry.CARD_PADDING_DP
    /** 模块标题行的纵向内边距（行高仍 ≥ 触控目标，由开关的 48dp 撑起）。 */
    const val MODULE_HEADER_V_PADDING_DP = 12f
    const val MODULE_ICON_GAP_DP = 12f
    const val TOUCH_TARGET_DP = ModelLibraryGeometry.TOUCH_TARGET_DP
    /** 滑杆可触控高度：画布本身就是 48dp 触控区（原 32dp 低于最小触控目标）。 */
    const val SLIDER_HEIGHT_DP = TOUCH_TARGET_DP
    /** 滑杆两端留给拇指的内边距。 */
    const val SLIDER_THUMB_PAD_DP = 10f
}

/** 机架滑杆的纯数学（触摸位置 ↔ 数值 ↔ 步进），供 Canvas 绘制、手势与读屏 setProgress 共用。 */
object RackSliderMath {
    /** 数值在量程中的比例（0..1）。 */
    fun fraction(value: Float, min: Float, max: Float): Float {
        if (max <= min) return 0f
        return ((value - min) / (max - min)).coerceIn(0f, 1f)
    }

    /** 触摸横坐标 → 数值（两端各留 [padPx] 给拇指，越界钳位）。宽度未知时返回 null。 */
    fun valueAt(x: Float, widthPx: Float, padPx: Float, min: Float, max: Float): Float? {
        if (widthPx <= 0f || max <= min) return null
        val usable = (widthPx - padPx * 2f).coerceAtLeast(1f)
        val pct = ((x - padPx) / usable).coerceIn(0f, 1f)
        return min + (max - min) * pct
    }

    /** 吸附到步进并钳位到量程。 */
    fun snap(value: Float, min: Float, max: Float, step: Float): Float {
        if (step <= 0f) return value.coerceIn(min, max)
        return (min + kotlin.math.round((value - min) / step) * step).coerceIn(min, max)
    }

    /** 读屏 ProgressBarRangeInfo 的中间刻度数（不含两端）。 */
    fun steps(min: Float, max: Float, step: Float): Int {
        if (step <= 0f || max <= min) return 0
        return (((max - min) / step).roundToInt() - 1).coerceAtLeast(0)
    }

    /** 数值显示文本（读屏 stateDescription 与界面共用同一份格式）。 */
    fun format(value: Float, dec: Int, unit: String, showPlus: Boolean): String =
        (if (showPlus && value > 0f) "+" else "") + ("%." + dec.coerceIn(0, 3) + "f").format(value) + unit
}
