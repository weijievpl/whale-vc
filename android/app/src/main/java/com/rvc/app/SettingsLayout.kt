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
    /** 日夜海景卡里风景的高度。 */
    const val SCENE_HEIGHT_DP = 96f
    /** 强调色色块：视觉 30dp 圆点，外层整行 48dp 触控区。 */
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

    /** 强调色的名字，顺序与 GlassPalette.accentSwatches 一一对应。 */
    val ACCENT_NAMES: List<String> = listOf("朱橙", "海蓝", "薄荷", "紫藤", "琥珀", "玫瑰")
    const val ACCENT_COLUMNS = 3

    /** 读屏：强调色色块的名称。 */
    fun accentSwatchLabel(index: Int): String = "强调色 ${ACCENT_NAMES[index]}"

    /**
     * 现在生效的强调色叫什么。优先级与 [ThemeAccentResolver] 相同：自己选的 > 照片取色 > 皮肤默认；
     * [index] 是所选颜色在色板里的位置，旧版本存下的其他颜色找不到位置（-1），如实写「自选」。
     */
    fun accentStatus(chosen: Boolean, index: Int, fromPhoto: Boolean, skin: String): String = when {
        chosen -> ACCENT_NAMES.getOrNull(index) ?: "自选"
        fromPhoto -> "取自照片"
        skin == "clay" -> "默认 · 陶土"
        else -> "默认 · 珊瑚"
    }

    /** 读屏：可折叠区域的状态与点击动作。 */
    fun expandState(open: Boolean): String = if (open) "已展开" else "已收起"
    fun expandAction(open: Boolean, what: String): String = (if (open) "收起" else "展开") + what
}

/**
 * 【T-119】深浅模式：两张海景卡各代表一种固定模式，「跟随系统」是独立开关。
 * 跟随系统时，勾打在此刻真正生效的那一张上；点任意一张都会固定下来。
 */
object ThemeModePolicy {
    const val AUTO = "auto"
    val SCENES: List<String> = listOf("light", "dark")

    /** 只有明确存了浅色或深色才算固定，其余（含读不懂的旧值）都按跟随系统处理。 */
    fun followsSystem(saved: String): Boolean = saved !in SCENES

    /** 勾在哪一张上：[effective] 是界面此刻真正使用的模式。 */
    fun shown(saved: String, effective: String): String = if (followsSystem(saved)) effective else saved

    /** 关掉「跟随系统」时停在当前的样子，画面不跳变。 */
    fun afterToggle(followSystem: Boolean, effective: String): String = if (followSystem) AUTO else effective
}
