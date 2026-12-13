/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhalePrimitivesPolicyTest {
    @Test fun statusHealthMapsToStableSemanticColors() {
        assertEquals(0xFF36C982, WhaleStatusPillPolicy.color(WhaleStatusPillPolicy.Health.Normal))
        assertEquals(0xFFFFB547, WhaleStatusPillPolicy.color(WhaleStatusPillPolicy.Health.Warn))
        assertEquals(0xFFE85D67, WhaleStatusPillPolicy.color(WhaleStatusPillPolicy.Health.Danger))
        assertEquals(0xFF8B93A6, WhaleStatusPillPolicy.color(WhaleStatusPillPolicy.Health.Idle))
    }

    @Test fun tiltClampKeepsAnglesWithinDesignBounds() {
        assertEquals(-12f, WhaleTitaniumEasterEggPolicy.clampTilt(-90f), 0f)
        assertEquals(12f, WhaleTitaniumEasterEggPolicy.clampTilt(90f), 0f)
        assertEquals(4f, WhaleTitaniumEasterEggPolicy.clampTilt(4f), 0f)
        assertTrue(WhaleTitaniumEasterEggPolicy.supportsRuntimeShader(33))
        assertFalse(WhaleTitaniumEasterEggPolicy.supportsRuntimeShader(32))
    }

    @Test fun titaniumDragDeltaMapsAndClampsSafely() {
        val (rx, ry) = WhaleTitaniumEasterEggPolicy.dragDeltaToTilt(dx = 500f, dy = -500f, widthPx = 400f, heightPx = 300f)
        assertEquals(12f, rx, 0f)
        assertEquals(12f, ry, 0f)
        val (zeroX, zeroY) = WhaleTitaniumEasterEggPolicy.dragDeltaToTilt(0f, 0f, 0f, 0f)
        assertEquals(0f, zeroX, 0f)
        assertEquals(0f, zeroY, 0f)
        assertTrue(WhaleTitaniumEasterEggPolicy.TITANIUM_AGSL.contains("reflect("))
    }

    @Test fun adaptiveLayoutPolicyBreakpointsMatchTokens() {
        assertFalse(WhaleAdaptiveLayoutPolicy.isTwoPane(412))
        assertTrue(WhaleAdaptiveLayoutPolicy.isTwoPane(600))
        assertTrue(WhaleAdaptiveLayoutPolicy.isTwoPane(960))
        assertEquals(840, WhaleAdaptiveLayoutPolicy.maxContainerWidthDp(840))
        assertEquals(WhaleAdaptiveLayoutPolicy.MAX_CONTENT_WIDTH_DP, WhaleAdaptiveLayoutPolicy.maxContainerWidthDp(1400))
    }

    @Test fun dynamicPalettePolicyPicksHigherContrastInk() {
        val darkInk = 0xFF141824.toInt()
        val lightInk = 0xFFF7F9FC.toInt()
        assertEquals(darkInk, WhaleDynamicPalettePolicy.bestOnColorArgb(0xFFFFFFFF.toInt(), darkInk, lightInk))
        assertEquals(lightInk, WhaleDynamicPalettePolicy.bestOnColorArgb(0xFF0E1118.toInt(), darkInk, lightInk))
        assertTrue(WhaleDynamicPalettePolicy.contrastRatio(darkInk, 0xFFFFFFFF.toInt()) > 12.0)
    }
}
