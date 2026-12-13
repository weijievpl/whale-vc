/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.materialkolor.PaletteStyle
import com.materialkolor.rememberDynamicColorScheme
import kotlin.math.pow

/**
 * Pure-Kotlin WCAG contrast & HCT dynamic palette policy so light/dark/photo themes
 * always keep readable foreground inks without washed-out text.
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
    fun bestOnColorArgb(surfaceArgb: Int, darkInkArgb: Int = 0xFF141824.toInt(), lightInkArgb: Int = 0xFFF7F9FC.toInt()): Int =
        if (contrastRatio(darkInkArgb, surfaceArgb) >= contrastRatio(lightInkArgb, surfaceArgb)) darkInkArgb else lightInkArgb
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
    style: PaletteStyle = PaletteStyle.TonalSpot,
): WhaleDynamicPalette {
    val scheme = rememberDynamicColorScheme(
        seedColor = seedColor,
        isDark = darkTheme,
        isAmoled = false,
        style = style,
    )
    return WhaleDynamicPalette(
        primary = scheme.primary,
        onPrimary = scheme.onPrimary,
        primaryContainer = scheme.primaryContainer,
        onPrimaryContainer = scheme.onPrimaryContainer,
        surfaceContainer = scheme.surfaceContainer,
        onSurface = scheme.onSurface,
        onSurfaceVariant = scheme.onSurfaceVariant,
    )
}
