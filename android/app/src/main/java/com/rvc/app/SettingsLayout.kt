package com.rvc.app

/**
 * 设置页布局几何（纯 JVM，可单测）。
 *
 * 阶段 2-3（第 3 页）：留白、分组间距、卡片内边距与触控尺寸派生自模型库 / 总线首页 / 机架，
 * 四页共享同一套节奏。
 */
object SettingsGeometry {
    const val PAGE_SIDE_PADDING_DP = ModelLibraryGeometry.PAGE_SIDE_PADDING_DP
    /** 分组与分组、同组多张卡片之间的间距（= 模型库网格间距）。 */
    const val SECTION_SPACING_DP = ModelLibraryGeometry.GRID_SPACING_DP
    /** 分组标题与其卡片之间的间距。 */
    const val GROUP_LABEL_SPACING_DP = 8f
    const val CARD_PADDING_DP = BusHomeGeometry.CARD_PADDING_DP
    const val TOUCH_TARGET_DP = ModelLibraryGeometry.TOUCH_TARGET_DP
    /** 强调色色块：视觉 30dp 高，外层 48dp 触控区。 */
    const val ACCENT_SWATCH_VISUAL_DP = 30f
    const val ACCENT_SWATCH_COUNT = 6
    /** 延迟时间轴：左侧名称列 / 右侧数值列的宽度；轨道、刻度与数值靠它们对齐。 */
    const val TIMELINE_LABEL_WIDTH_DP = 36f
    const val TIMELINE_VALUE_WIDTH_DP = 52f

    /**
     * 【第二波 4a】分组顺序按使用频率：最常用的外观与悬浮设置在首屏，诊断与关于沉底，
     * 开发者选项永远在最后。源码守卫按这个顺序核对页面上的分组标题。
     */
    val GROUP_ORDER: List<String> = listOf("外观", "悬浮与快捷", "引擎与资源", "权限与设备", "诊断", "关于", "开发者选项")

    /** 【第二波 4b】开发者选项默认隐藏：连点「版本」行这么多次后才出现（Android 惯例）。 */
    const val DEVELOPER_UNLOCK_TAPS = 5

    fun developerUnlockReached(taps: Int): Boolean = taps >= DEVELOPER_UNLOCK_TAPS

    /**
     * 【第二波 4b】诊断组「端到端延迟」收起时的一行摘要：有脉冲回环实测值就报实测值，
     * 没有就如实写「未实测」（绝不猜测）；有单块处理实测时一并带上。
     */
    fun latencySummary(latencyMs: String?, lastBlockMs: Long): String {
        val measured = latencyMs?.trim()?.toIntOrNull()?.takeIf { it > 0 }
        val block = if (lastBlockMs > 0) "每块处理 $lastBlockMs ms" else null
        return when {
            measured != null -> listOfNotNull("%.1f 秒 · 脉冲回环实测".format(measured / 1000f), block).joinToString(" · ")
            block != null -> "端到端未实测 · $block"
            else -> "未实测 · 点开查看延迟构成"
        }
    }

    /** 读屏：强调色色块的名称（按色板顺序，第 6 颗为玫瑰色）。 */
    fun accentSwatchLabel(index: Int): String =
        if (index == ACCENT_SWATCH_COUNT - 1) "强调色 玫瑰" else "强调色 ${index + 1}"

    /** 读屏：可折叠区域的状态与点击动作。 */
    fun expandState(open: Boolean): String = if (open) "已展开" else "已收起"
    fun expandAction(open: Boolean, what: String): String = (if (open) "收起" else "展开") + what
}
