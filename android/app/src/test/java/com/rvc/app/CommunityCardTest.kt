/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import com.rvc.app.ui.design.WhaleDynamicPalettePolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 社区卡片的低饱和色：在六套外观里真的换一遍，算圆标和小标签上的字读不读得清。 */
class CommunityCardTest {

    private fun wear(skin: String, mode: String) {
        val accent = ThemeAccentResolver.resolve(ThemeAccentInputs(skin = skin, mode = mode, explicitAccent = null, photoColor = null))
        GlassPalette.applyTheme(skin, mode, accent, MaterialDecision(MaterialTier.BALANCED, MaterialTierReason.DEVICE))
    }

    @After fun backToDefault() = wear("frost", "dark")

    @Test fun everyTagReadsInAllSixLooks() {
        for (skin in listOf("frost", "clay", "eng")) for (mode in listOf("light", "dark")) {
            wear(skin, mode)
            val card = GlassPalette.libraryCardSurface()
            for (hue in CommunityHue.entries) {
                val back = GlassPalette.communitySoft(hue).compositeOver(card)
                val ratio = WhaleDynamicPalettePolicy.contrastRatio(GlassPalette.communityInk(hue).toArgb(), back.toArgb())
                assertTrue("$skin / $mode / $hue 只有 ${"%.2f".format(ratio)}:1", ratio >= WhaleDynamicPalettePolicy.TEXT_CONTRAST)
            }
            assertEquals("六种颜色互不相同", CommunityHue.entries.size, CommunityHue.entries.map { GlassPalette.communityInk(it).toArgb() }.toSet().size)
        }
    }

    @Test fun theSameHueChangesBetweenLightAndDark() {
        val light = run { wear("frost", "light"); CommunityHue.entries.map { GlassPalette.communityInk(it).toArgb() } }
        val dark = run { wear("frost", "dark"); CommunityHue.entries.map { GlassPalette.communityInk(it).toArgb() } }
        assertTrue(light.zip(dark).none { (a, b) -> a == b })
    }
}
