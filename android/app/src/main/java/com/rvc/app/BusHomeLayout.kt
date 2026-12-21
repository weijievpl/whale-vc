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

    /** 当前音色大封面：圆角与模型库封面一致；窄屏收一档避免挤压名字与参数。 */
    const val HERO_COVER_DP = 64f
    const val HERO_COVER_COMPACT_DP = 56f
    const val COMPACT_WIDTH_DP = 360
    const val HERO_COVER_CORNER_DP = ModelLibraryGeometry.COVER_CORNER_DP
    const val HERO_COVER_HALO_DP = 1.5f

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

    fun heroCoverDp(screenWidthDp: Int): Float =
        if (screenWidthDp in 1 until COMPACT_WIDTH_DP) HERO_COVER_COMPACT_DP else HERO_COVER_DP
}
