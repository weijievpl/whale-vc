/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import kotlin.math.pow

/**
 * Pure-Kotlin WCAG contrast & perceptual tonal palette policy (zero Material3 ColorScheme
 * classpath coupling) so light/dark/photo themes always keep crisp readable inks.
 */
object WhaleDynamicPalettePolicy {
    fun relativeLuminance(argb: Int): Double {
        fun lin(c: Int): Double {
            val s = (c and 0xFF) / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        val r = lin(argb ushr 16)
        val g = lin(argb ushr 8)
        val b = lin(argb)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    fun contrastRatio(fgArgb: Int, bgArgb: Int): Double {
        val l1 = relativeLuminance(fgArgb)
        val l2 = relativeLuminance(bgArgb)
        val hi = maxOf(l1, l2)
        val lo = minOf(l1, l2)
        return (hi + 0.05) / (lo + 0.05)
    }

    /** Chooses dark or light ink with higher contrast against [surfaceArgb]. */
    fun bestOnColorArgb(
        surfaceArgb: Int,
        darkInkArgb: Int = 0xFF141824.toInt(),
        lightInkArgb: Int = 0xFFF7F9FC.toInt(),
    ): Int = if (contrastRatio(darkInkArgb, surfaceArgb) >= contrastRatio(lightInkArgb, surfaceArgb)) {
        darkInkArgb
    } else {
        lightInkArgb
    }

    internal const val DARK_SURFACE_ARGB: Int = 0xFF141824.toInt()
    internal const val LIGHT_SURFACE_ARGB: Int = 0xFFF4F7FC.toInt()
    internal const val DARK_ON_SURFACE_ARGB: Int = 0xFFF3F5FA.toInt()
    internal const val LIGHT_ON_SURFACE_ARGB: Int = 0xFF111521.toInt()
    internal const val DARK_ON_SURFACE_VARIANT_ARGB: Int = 0xFFAAB0C0.toInt()
    internal const val LIGHT_ON_SURFACE_VARIANT_ARGB: Int = 0xFF475066.toInt()

    /** Gently nudges accent luminance when a photo seed is too bright on light or too dark on dark. */
    fun harmonizeAccentArgb(seedArgb: Int, darkTheme: Boolean): Int {
        val bg = if (darkTheme) DARK_SURFACE_ARGB else LIGHT_SURFACE_ARGB
        if (contrastRatio(seedArgb, bg) >= 3.2) return seedArgb
        val target = if (darkTheme) 0xFFFFFFFF.toInt() else 0xFF182032.toInt()
        return blendArgb(seedArgb, target, 0.32f)
    }

    internal fun blendArgb(a: Int, b: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        val inv = 1f - f
        val ar = (a ushr 16) and 0xFF; val ag = (a ushr 8) and 0xFF; val ab = a and 0xFF
        val br = (b ushr 16) and 0xFF; val bg = (b ushr 8) and 0xFF; val bb = b and 0xFF
        val r = (ar * inv + br * f).toInt().coerceIn(0, 255)
        val g = (ag * inv + bg * f).toInt().coerceIn(0, 255)
        val bl = (ab * inv + bb * f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
    }
}

data class WhaleDynamicPalette(
    val primary: Color,
    val onPrimary: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color,
    val surfaceContainer: Color,
    val onSurface: Color,
    val onSurfaceVariant: Color,
)

@Composable
fun rememberWhaleDynamicPalette(
    seedColor: Color,
    darkTheme: Boolean,
): WhaleDynamicPalette = remember(seedColor, darkTheme) {
    val primaryArgb = WhaleDynamicPalettePolicy.harmonizeAccentArgb(seedColor.toArgb(), darkTheme)
    val primary = Color(primaryArgb)
    val onPrimary = Color(WhaleDynamicPalettePolicy.bestOnColorArgb(primaryArgb))
    val baseSurface = Color(
        if (darkTheme) WhaleDynamicPalettePolicy.DARK_SURFACE_ARGB
        else WhaleDynamicPalettePolicy.LIGHT_SURFACE_ARGB,
    )
    val primaryContainer = lerp(baseSurface, primary, if (darkTheme) 0.24f else 0.16f)
    val onPrimaryContainer = Color(WhaleDynamicPalettePolicy.bestOnColorArgb(primaryContainer.toArgb()))
    val surfaceContainer = lerp(baseSurface, primary, if (darkTheme) 0.06f else 0.04f)
    val onSurface = Color(
        if (darkTheme) WhaleDynamicPalettePolicy.DARK_ON_SURFACE_ARGB
        else WhaleDynamicPalettePolicy.LIGHT_ON_SURFACE_ARGB,
    )
    val onSurfaceVariant = Color(
        if (darkTheme) WhaleDynamicPalettePolicy.DARK_ON_SURFACE_VARIANT_ARGB
        else WhaleDynamicPalettePolicy.LIGHT_ON_SURFACE_VARIANT_ARGB,
    )
    WhaleDynamicPalette(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        surfaceContainer = surfaceContainer,
        onSurface = onSurface,
        onSurfaceVariant = onSurfaceVariant,
    )
}
