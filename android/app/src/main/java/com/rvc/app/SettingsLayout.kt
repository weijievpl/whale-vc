package com.rvc.app

import com.rvc.app.hotkey.VolumeKeyStateMachine
import com.rvc.app.island.IslandTriggerMode
import com.rvc.app.nativeengine.StreamEarMode
import com.rvc.app.theme.AccentHue
import com.rvc.app.ui.design.WhaleTokens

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
    const val SCENE_HEIGHT_DP = 76f
    /** 强调色渐变条：22dp 高的长椭圆色带，28dp 的圆钮骑在上面，整条 48dp 都能拖。圆钮滑到头时边缘正好与卡片文字对齐。 */
    const val ACCENT_BAR_HEIGHT_DP = 48f
    const val ACCENT_BAND_DP = 22f
    const val ACCENT_KNOB_DP = 28f
    /** 延迟示意图：左侧名称列（放得下四个字）/ 右侧数值列的宽度，两条轨道靠它们对齐。 */
    const val TIMELINE_LABEL_WIDTH_DP = 56f
    const val TIMELINE_VALUE_WIDTH_DP = 52f

    /**
     * 分组顺序按使用频率：没有底栏席位的工具和最常来找的两件事在最上面，外观不再占满第一屏，诊断与关于沉底，
     * 开发者选项永远在最后。源码守卫按这个顺序核对页面上的分组标题。
     */
    val GROUP_ORDER: List<String> = listOf("常用", "悬浮与快捷", "外观", "引擎与资源", "诊断", "关于", "开发者选项")

    /** 开发者选项里「延迟」那一行右边的话：测过总延迟就报总延迟，没测过报最近一段的处理用时，都没有就照实说。 */
    fun latencySummary(latencyMs: String?, lastBlockMs: Long): String {
        val measured = latencyMs?.trim()?.toIntOrNull()?.takeIf { it > 0 }
        return when {
            measured != null -> "实测 %.1f 秒".format(measured / 1000f)
            lastBlockMs > 0 -> "${BusStatusProjection.WORK_LABEL} $lastBlockMs ms"
            else -> "还没测过"
        }
    }

    /**
     * 现在生效的强调色叫什么。优先级与 [ThemeAccentResolver] 相同：自己选的 > 照片取色 > 皮肤默认。
     * [chosen] 是自己选过的颜色（没选过是 null），名字按色相起，旧版本存下的颜色也叫得出来。
     */
    fun accentStatus(chosen: Int?, fromPhoto: Boolean, skin: String): String = when {
        chosen != null -> AccentHue.describe(chosen)
        fromPhoto -> "取自照片"
        else -> "默认 · ${accentDefaultName(skin)}"
    }

    /** 一键复位按钮上的字：写清楚会回到哪种颜色。 */
    fun accentReset(skin: String): String = "默认${accentDefaultName(skin)}"

    private fun accentDefaultName(skin: String): String = if (skin == "clay") "陶土" else "珊瑚"

    /** 读屏：可折叠区域的状态与点击动作。 */
    fun expandState(open: Boolean): String = if (open) "已展开" else "已收起"
    fun expandAction(open: Boolean, what: String): String = (if (open) "收起" else "展开") + what
}

/**
 * 开发者选项展开以后的四组。展开只决定摆不摆出来，不改任何开关；关掉「开发者选项」再打开，又是四行收着的。
 */
object DeveloperGroups {
    enum class Group(val title: String) {
        WATCH("观察与测速"),
        ENGINE("算法与资源"),
        SCHEDULE("性能与调度"),
        SOUND("声学对照"),
    }

    val NONE_OPEN: Set<Group> = emptySet()

    /** 各开各的：点一组不会把别的组合上，正在看的地方就不会跳走。 */
    fun toggled(open: Set<Group>, group: Group): Set<Group> = if (group in open) open - group else open + group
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

/** 设置里「几样挑一样」的一项：存下来的值、格子里写什么、选中以后补在名字下面的那一句。 */
data class SettingChoice(val value: String, val label: String, val note: String)

/**
 * 【T-225】挑一样的那几行。原来每一样都是一块两行字的方块，光「打开方式」就占约 96dp；
 * 现在名字和说明在左、分段在右，与开关行差不多高。并排放不下（屏幕窄、字号大）时分段另起一行占满。
 */
object SettingChoices {
    val ISLAND_TRIGGER: List<SettingChoice> = listOf(
        SettingChoice(IslandTriggerMode.TOUCH_ONLY.storageValue, "仅手点", "不接管音量键"),
        SettingChoice(IslandTriggerMode.VOLUME_KEY_ONLY.storageValue, "仅音量键", "只留一个小点"),
        SettingChoice(IslandTriggerMode.HYBRID.storageValue, "混合", "手点和音量键"),
    )
    val EXPAND_KEY: List<SettingChoice> = listOf(
        SettingChoice(VolumeKeyStateMachine.Key.VOLUME_UP.storageValue, VolumeKeyStateMachine.Key.VOLUME_UP.label, "下键切回原声"),
        SettingChoice(VolumeKeyStateMachine.Key.VOLUME_DOWN.storageValue, VolumeKeyStateMachine.Key.VOLUME_DOWN.label, "和旧版一样"),
    )
    /** 流式耳朵怎么用。[ready] = 手机里有模型，官方的或自己导入的都算。 */
    fun streamEar(ready: Boolean): List<SettingChoice> = listOf(
        SettingChoice(StreamEarMode.OFF.key, StreamEarMode.OFF.label, if (ready) "照旧用原来的" else "还没有模型，在下面「可选资源」里下载"),
        SettingChoice(StreamEarMode.SHADOW.key, StreamEarMode.SHADOW.label, if (ready) "两个都算，出声的还是原来的，更费电" else "还没有模型，照旧用原来的"),
        SettingChoice(StreamEarMode.LIVE.key, StreamEarMode.LIVE.label, if (ready) "用它出声，算不成就换回原来的" else "还没有模型，照旧用原来的"),
    )

    const val GAP_DP = WhaleTokens.Spacing.md

    /** 分段要多宽：每格一样宽，放得下最长的那个名字，再多留 2dp 免得取整时差半个像素。 */
    fun controlWidthDp(options: List<SettingChoice>, fontScale: Float): Float =
        options.size * (options.maxOf { it.label.length } * WhaleTokens.Type.callout * fontScale + 2 * WhaleTokens.Spacing.sm + 2f)

    /** 左边的名字和最长的那句说明都能一行写完，才并排放。 */
    fun fitsBeside(rowWidthDp: Float, title: String, options: List<SettingChoice>, fontScale: Float): Boolean {
        val words = maxOf(title.length * WhaleTokens.Type.body, options.maxOf { it.note.length } * WhaleTokens.Type.caption) * fontScale
        return rowWidthDp - controlWidthDp(options, fontScale) - GAP_DP >= words
    }
}
