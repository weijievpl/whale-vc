package com.rvc.app

import com.rvc.app.hotkey.VolumeKeyStateMachine
import com.rvc.app.island.IslandTriggerMode
import com.rvc.app.ui.design.WhaleSegmentPolicy
import com.rvc.app.ui.design.WhaleTokens
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-225：全站尺寸收过一档以后，还点得准、还对得齐、字调大了还不裁。 */
class CompactGeometryTest {

    private val skin = GlassPalette.skin
    private val mode = GlassPalette.themeMode

    private fun wear(name: String) {
        val accent = ThemeAccentResolver.resolve(ThemeAccentInputs(skin = name, mode = mode, explicitAccent = null, photoColor = null))
        GlassPalette.applyTheme(name, mode, accent, MaterialDecision(MaterialTier.BALANCED, MaterialTierReason.DEVICE))
    }

    @After fun restoreSkin() = wear(skin)

    @Test fun theSwitchKeepsEqualMarginsOnBothEnds() {
        val g = SwitchGeometry
        val left = g.restDp(on = false)
        val right = g.TRACK_WIDTH_DP - g.THUMB_DP - g.restDp(on = true)
        assertEquals("关着时左边留多少，开着时右边就留多少", left, right, 0f)
        assertEquals("上下也留一样多", left, (g.TRACK_HEIGHT_DP - g.THUMB_DP) / 2f, 0f)
        assertTrue("圆钮滑过去的距离看得出来", g.restDp(on = true) - left >= g.THUMB_DP * .8f)
        // 记号画在圆钮让出来的那一段里，半径 3.2dp 的圈也不会压到圆钮。
        assertTrue("记号不被圆钮盖住", g.MARK_INSET_DP + 3.2f <= g.TRACK_WIDTH_DP - g.THUMB_DP - g.INSET_DP)
        assertTrue("单独一颗时热区比轨道大", WhaleDialogPolicy.MIN_TOUCH_DP > g.TRACK_WIDTH_DP)
    }

    @Test fun stackedControlsNeverStealEachOthersTouches() {
        val p = WhaleDialogPolicy
        assertEquals("孤零零一颗补到 48dp", 48f, p.hotHeightDp(p.SLOT_DP, 100f), 0f)
        assertEquals("隔 8dp：两边都补得满", 48f, p.hotHeightDp(p.SLOT_DP, p.STACK_GAP_DP), 0f)
        assertEquals("隔 4dp：中间一人一半", 44f, p.hotHeightDp(p.SLOT_DP, p.TIGHT_GAP_DP), 0f)
        assertEquals("本来就够高的不缩", 60f, p.hotHeightDp(60f, 0f), 0f)
        for (tier in WhaleButtonTier.entries) {
            val slot = maxOf(tier.visualDp, p.SLOT_DP)
            assertTrue("${tier.name} 上下叠两颗", p.hotHeightDp(slot, p.STACK_GAP_DP) >= p.MIN_TOUCH_DP)
            assertTrue("${tier.name} 看得见的部分不比排版高", tier.visualDp <= slot)
        }
        assertTrue("卡片之间也隔得开", ModelLibraryGeometry.GRID_SPACING_DP >= p.STACK_GAP_DP)
    }

    /** 行高 = 上下留白 + 字，最矮 44dp。中文字体的行高约是字号的 1.32 倍。 */
    @Test fun rowsAreCompactAtNormalSizeAndGrowWithLargeText() {
        fun row(scale: Float, vararg lines: Float): Float {
            val text = lines.sumOf { (it * scale * 1.32f).toDouble() }.toFloat() + 2f * (lines.size - 1)
            return maxOf(WhaleGroupPolicy.ROW_MIN_HEIGHT_DP, text + 2 * WhaleGroupPolicy.ROW_PADDING_V_DP)
        }
        val body = WhaleTokens.Type.body
        val caption = WhaleTokens.Type.caption
        assertEquals("单行", 44f, row(1f, body), 0f)
        assertTrue("带一行说明：${row(1f, body, caption)}", row(1f, body, caption) in 52f..57f)
        assertTrue("两倍字号时跟着长高", row(2f, body) > 44f && row(2f, body, caption) > row(1f, body, caption) + 30f)
        assertTrue("正文和小字没有跟着缩", body == 14f && caption == 12f && WhaleTokens.Type.micro == 11f)
    }

    @Test fun everyTriggerModeAndKeyCanStillBePicked() {
        assertEquals(IslandTriggerMode.entries.map { it.storageValue }, SettingChoices.ISLAND_TRIGGER.map { it.value })
        assertEquals(VolumeKeyStateMachine.Key.entries.map { it.storageValue }, SettingChoices.EXPAND_KEY.map { it.value })
        for (options in listOf(SettingChoices.ISLAND_TRIGGER, SettingChoices.EXPAND_KEY)) {
            assertEquals("名字不撞", options.size, options.map { it.label }.toSet().size)
            assertTrue("每一样都说得清", options.all { it.note.isNotBlank() })
        }
    }

    @Test fun choicesSitBesideTheirNameUntilTheTextGrows() {
        val rows = listOf("打开方式" to SettingChoices.ISLAND_TRIGGER, "长按或双击哪个键打开" to SettingChoices.EXPAND_KEY)
        for ((title, options) in rows) {
            for (screen in listOf(360f, 393f, 411f)) {
                val width = screen - 2 * SettingsGeometry.PAGE_SIDE_PADDING_DP - 2 * WhaleGroupPolicy.ROW_PADDING_H_DP
                assertTrue("$title：$screen dp 平常字号并排", SettingChoices.fitsBeside(width, title, options, 1f))
                assertTrue("$title：$screen dp 两倍字号另起一行", !SettingChoices.fitsBeside(width, title, options, 2f))
                // 并排时格子里一行写得完：WhaleSegmentPolicy 用同一把尺子，不会折行。
                val room = SettingChoices.controlWidthDp(options, 1f) / options.size - 2 * WhaleTokens.Spacing.sm
                assertEquals(options.map { it.label }, WhaleSegmentPolicy.folded(options.map { it.label }, room, WhaleTokens.Type.callout))
            }
        }
    }

    @Test fun cornersShrinkTogetherAndStayConcentric() {
        val r = WhaleTokens.Radius
        assertEquals("内件贴着 8dp 内边距，与卡片同心", r.large - WhaleTokens.Spacing.sm, r.medium, 0f)
        assertTrue(r.small < r.medium && r.medium < r.large)
        for (name in listOf("frost", "clay", "eng")) {
            wear(name)
            assertTrue("$name：主卡不比普通卡片方", GlassPalette.heroRadius() >= GlassPalette.cardRadius())
            assertTrue("$name：里面的比外面的收得紧", GlassPalette.wellRadius() < GlassPalette.cardRadius())
            assertTrue("$name：封面不圆过卡片", GlassPalette.coverRadius() <= GlassPalette.coverCardRadius())
        }
        val gaps = listOf(WhaleTokens.Spacing.xs, WhaleTokens.Spacing.sm, WhaleTokens.Spacing.md, WhaleTokens.Spacing.lg, WhaleTokens.Spacing.xl)
        assertEquals("留白五档从小到大", gaps.sorted().distinct(), gaps)
    }
}
