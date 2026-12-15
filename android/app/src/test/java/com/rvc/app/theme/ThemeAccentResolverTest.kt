/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.theme

import com.rvc.app.ThemeAccentInputs
import com.rvc.app.ThemeAccentResolver
import com.rvc.app.ThemeAccentTokens
import com.rvc.app.ui.design.WhaleDynamicPalettePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeAccentResolverTest {
    private fun resolve(skin: String = "frost", mode: String = "dark", explicit: Int? = null, photo: Int? = null) =
        ThemeAccentResolver.resolve(ThemeAccentInputs(skin, mode, explicit, photo))

    @Test fun explicitSwatchIsUsedVerbatimInBothModes() {
        val pale = 0xFFFFF4C2.toInt() // 浅色背景上对比度很低的选色也不能被偷偷改写
        for (mode in listOf("light", "dark")) {
            val t = resolve(mode = mode, explicit = pale, photo = 0xFF336699.toInt())
            assertEquals(pale, t.primary)
            assertEquals(ThemeAccentTokens.Source.EXPLICIT, t.source)
        }
    }

    @Test fun explicitSwatchWithoutAlphaBitsIsMadeOpaqueNotDropped() {
        val t = resolve(explicit = 0x01336699)
        assertEquals(0xFF336699.toInt(), t.primary)
    }

    @Test fun zeroAlphaExplicitFallsBackToPhotoThenSkin() {
        assertEquals(ThemeAccentTokens.Source.PHOTO, resolve(explicit = 0x00ABCDEF, photo = 0xFF2266AA.toInt()).source)
        assertEquals(ThemeAccentTokens.Source.SKIN_DEFAULT, resolve(explicit = 0x00ABCDEF).source)
    }

    @Test fun photoColorIsHarmonizedForReadability() {
        val washed = 0xFFF8F8F0.toInt()
        val t = resolve(mode = "light", photo = washed)
        assertEquals(ThemeAccentTokens.Source.PHOTO, t.source)
        assertEquals(WhaleDynamicPalettePolicy.harmonizeAccentArgb(washed, darkTheme = false), t.primary)
    }

    @Test fun skinDefaultsAreStablePerSkinAndMode() {
        assertEquals(ThemeAccentResolver.DEFAULT_PRIMARY_ARGB, resolve("frost", "dark").primary)
        assertEquals(ThemeAccentResolver.DEFAULT_PRIMARY_ARGB, resolve("eng", "light").primary)
        assertEquals(ThemeAccentResolver.CLAY_LIGHT_PRIMARY_ARGB, resolve("clay", "light").primary)
        assertEquals(ThemeAccentResolver.CLAY_DARK_PRIMARY_ARGB, resolve("clay", "dark").primary)
    }

    @Test fun switchingModeOrSkinNeverChangesAnExplicitPrimary() {
        val pick = 0xFF5B8CFF.toInt()
        val all = listOf("frost", "eng", "clay").flatMap { s -> listOf("light", "dark").map { m -> resolve(s, m, explicit = pick).primary } }
        assertTrue(all.all { it == pick })
    }

    @Test fun onPrimaryAlwaysHasTheBetterContrast() {
        listOf(0xFFFFF4C2.toInt(), 0xFF101820.toInt(), 0xFFEC6A4A.toInt(), 0xFF2FD3A6.toInt()).forEach { c ->
            val t = resolve(explicit = c)
            val dark = WhaleDynamicPalettePolicy.contrastRatio(0xFF141824.toInt(), c)
            val light = WhaleDynamicPalettePolicy.contrastRatio(0xFFF7F9FC.toInt(), c)
            val got = WhaleDynamicPalettePolicy.contrastRatio(t.onPrimary, c)
            assertEquals(maxOf(dark, light), got, 1e-9)
        }
    }

    @Test fun resolverIsDeterministic() {
        val a = resolve("clay", "light", photo = 0xFF884422.toInt())
        val b = resolve("clay", "light", photo = 0xFF884422.toInt())
        assertEquals(a, b)
    }
}
