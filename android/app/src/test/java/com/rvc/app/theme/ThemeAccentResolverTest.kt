/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.theme

import com.rvc.app.SeaLegibility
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
        assertEquals(ThemeAccentResolver.SEA_DARK_PRIMARY_ARGB, resolve("frost", "dark").primary)
        assertEquals(ThemeAccentResolver.DEFAULT_PRIMARY_ARGB, resolve("frost", "light").primary)
        assertEquals(ThemeAccentResolver.SEA_DARK_PRIMARY_ARGB, resolve("eng", "dark").primary)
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
        val policy = WhaleDynamicPalettePolicy
        val darkInk = 0xFF000000.toInt()
        val lightInk = 0xFFFFFFFF.toInt()
        val extremes = listOf(0xFFFFF4C2.toInt(), 0xFF101820.toInt(), 0xFFEC6A4A.toInt(), 0xFF2FD3A6.toInt())
        for (c in extremes + (0..255).map { darkInk or (it * 0x010101) }) {
            val t = resolve(explicit = c)
            val dark = policy.contrastRatio(darkInk, c)
            val light = policy.contrastRatio(lightInk, c)
            val got = policy.contrastRatio(t.onPrimary, c)
            assertEquals(maxOf(dark, light), got, 1e-9)
            assertTrue("solid CTA contrast $got", got >= 4.5)
            assertEquals(c, t.primary)
        }

        // Real light/dark page, card, well and hero colors. Check text over both plain and tinted surfaces.
        val themes = listOf(
            0xFF101F39 to listOf(0xFFF1F5FB, 0xFFFFFFFF, 0xFFEAF0F8, 0xFFE8F4FF),
            0xFFF4F8FF to listOf(0xFF081425, 0xFF12223A, 0xFF1C304C, 0xFF142C53),
            0xFF11131A to listOf(0xFFEEEFF4, 0xFFFFFFFF, 0xFFE5E7F0),
            0xFFF2F4F8 to listOf(0xFF0A0C10, 0xFF13161E, 0xFF1C202B),
            0xFF2B1D18 to listOf(0xFFE8DDD2, 0xFFF4EBE3, 0xFFDFCEBF),
            0xFFF6EAE1 to listOf(0xFF1C1410, 0xFF2B201A, 0xFF140E0B),
        )
        for ((ink, canvas) in themes) {
            val surfaces = canvas.map { it.toInt() }.toIntArray()
            val seeds = extremes + listOf(darkInk, lightInk, 0xFF777777.toInt(),
                ThemeAccentResolver.DEFAULT_PRIMARY_ARGB, ThemeAccentResolver.SEA_DARK_PRIMARY_ARGB)
            for (seed in seeds) {
                val text = SeaLegibility.onCards(seed, ink.toInt(), surfaces)
                for (bg in surfaces) {
                    for (alpha in listOf(0f, .09f, .12f, .16f)) {
                        val ratio = policy.contrastRatio(text, policy.blendArgb(bg, seed, alpha))
                        assertTrue("card contrast $ratio seed=$seed bg=$bg", ratio >= 4.5)
                    }
                }
            }
        }
        for (c in listOf(0xFF285DEA, 0xFF084CD0)) assertTrue(policy.contrastRatio(lightInk, c.toInt()) >= 4.5)
        for (c in listOf(0xFF96E3FF, 0xFF87B7FF)) assertTrue(policy.contrastRatio(0xFF081F43.toInt(), c.toInt()) >= 4.5)
    }

    @Test fun resolverIsDeterministic() {
        val a = resolve("clay", "light", photo = 0xFF884422.toInt())
        val b = resolve("clay", "light", photo = 0xFF884422.toInt())
        assertEquals(a, b)
    }
}
