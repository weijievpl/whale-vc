package com.rvc.app

import com.rvc.app.ui.design.WhaleTokens

/**
 * 总线首页的布局几何（纯 JVM，可单测）。
 *
 * 阶段 2-3 视觉统一：首页的留白、卡片节奏、封面圆角与触控尺寸全部**派生自模型库**
 * （[ModelLibraryGeometry]），两页改一处即同步，避免各页各写一套魔法数字。
 */
object BusHomeGeometry {
    /** 页面左右留白、卡片间距：与模型库网格完全一致。 */
    const val PAGE_SIDE_PADDING_DP = ModelLibraryGeometry.PAGE_SIDE_PADDING_DP
    const val SECTION_SPACING_DP = ModelLibraryGeometry.GRID_SPACING_DP

    /** 主驾驶舱（hero）内边距与内部行距。 */
    const val HERO_PADDING_DP = WhaleTokens.Spacing.lg
    const val HERO_INNER_SPACING_DP = WhaleTokens.Spacing.md

    /** 【T-119】当前音色大封面放在主卡右侧：圆角与模型库封面一致；窄屏收一档避免挤压名字。 */
    const val HERO_COVER_DP = 118f
    const val HERO_COVER_COMPACT_DP = 88f
    const val COMPACT_WIDTH_DP = 360
    const val HERO_COVER_CORNER_DP = ModelLibraryGeometry.COVER_CORNER_DP
    const val HERO_COVER_HALO_DP = 1.5f
    /** 名字与封面之间、名字与尾部箭头之间的留白，以及箭头本身。 */
    const val HERO_COVER_GAP_DP = WhaleTokens.Spacing.sm
    const val HERO_CHEVRON_DP = 14f
    const val HERO_CHEVRON_GAP_DP = WhaleTokens.Spacing.xs

    /** 一键变声主按钮。 */
    const val CTA_HEIGHT_DP = 56f
    const val CTA_GLYPH_WELL_DP = 30f

    /**
     * 全站卡片内边距的唯一来源（机架 / 设置 / 音频面板都从这里派生）。
     * 【T-111】14 → 16：与主驾驶舱、分组行（[WhaleGroupPolicy.ROW_PADDING_H_DP]）同一条左边线，
     * 同一页上下几张卡片的文字不再错开 2dp。
     */
    const val CARD_PADDING_DP = WhaleTokens.Spacing.lg

    /** 可点行 / 速切胶囊的最小高度 = 模型库触控目标（≥ 48dp）。 */
    const val TOUCH_TARGET_DP = ModelLibraryGeometry.TOUCH_TARGET_DP
    const val ROLE_CHIP_COVER_DP = 24f
    const val ROLE_CHIP_SPACING_DP = 8f
    /** 【T-111】速切胶囊里名字的最大宽度：360dp 宽的屏幕上，最长的名字也能让旁边露出下一颗。 */
    const val ROLE_CHIP_NAME_MAX_DP = 136f

    /** 【T-119】「声音调节」：一支滑杆的高度（整块可拖可点）与轨道高度；系统字号超过这个倍数就改成一支一行。 */
    const val DIAL_HEIGHT_DP = 56f
    const val DIAL_TRACK_DP = 16f
    const val DECK_STACK_FONT_SCALE = 1.18f

    fun heroCoverDp(screenWidthDp: Int): Float =
        if (screenWidthDp in 1 until COMPACT_WIDTH_DP) HERO_COVER_COMPACT_DP else HERO_COVER_DP

    /** 主卡光晕的半径：一半正好盖住封面和它的边距，文字全部落在淡的那一半里。 */
    fun heroGlowRadiusDp(screenWidthDp: Int): Float = 2f * (heroCoverDp(screenWidthDp) + HERO_PADDING_DP)

    /** 主卡左侧留给音色名的宽度。[paneWidthDp] 是主卡所在一栏的宽度（含页边距）。 */
    fun heroNameWidthDp(paneWidthDp: Float, screenWidthDp: Int): Float =
        paneWidthDp - 2 * PAGE_SIDE_PADDING_DP - 2 * HERO_PADDING_DP - heroCoverDp(screenWidthDp) -
            HERO_COVER_GAP_DP - HERO_CHEVRON_GAP_DP - HERO_CHEVRON_DP

    /** 音色名两行内放得下就用页标题字号；放不下的长名字退到卡片标题字号，不让人只看到半个名字。 */
    fun heroNameUsesTitle(name: String, nameWidthDp: Float, fontScale: Float): Boolean {
        val perLine = nameWidthDp / (WhaleTokens.Type.title * fontScale.coerceAtLeast(.5f))
        // 汉字占一个字宽，字母数字按 0.58 估；折行时词尾会空出一截，所以两行只按 1.8 行算。
        val units = name.fold(0f) { sum, c -> sum + if (c.code >= 0x2E80) 1f else .58f }
        return units <= perLine * 1.8f
    }
}
