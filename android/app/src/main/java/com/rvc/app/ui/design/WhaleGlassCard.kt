/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.capsule.ContinuousRoundedRectangle
import com.kyant.capsule.continuities.G2Continuity
import com.rvc.app.GlassPalette
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect

/**
 * Flagship G2-continuous squircle glass surface for WhaleVC v1.0.
 *
 * - Light mode uses a true nested dual-stroke rim (outer 8% dark edge + 1dp inset 85% white
 *   specular highlight) so glass never looks washed out on light/photo backgrounds.
 * - Dark mode uses a subtle top-lit translucent rim.
 * - When [hazeState] is supplied, applies real Haze 1.5 progressive backdrop blur.
 */
@Composable
fun WhaleGlassCard(
    modifier: Modifier = Modifier,
    lightMode: Boolean = GlassPalette.themeMode == "light",
    hazeState: HazeState? = null,
    cornerRadius: Dp = WhaleTokens.CornerRadius.lg.dp,
    contentPadding: PaddingValues = PaddingValues(WhaleTokens.Spacing.lg.dp),
    accentBorder: Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val outerShape = ContinuousRoundedRectangle(cornerRadius, continuity = G2Continuity())
    val innerRadius = (cornerRadius.value - 1f).coerceAtLeast(1f).dp
    val innerShape = ContinuousRoundedRectangle(innerRadius, continuity = G2Continuity())

    val outerStroke = accentBorder ?: if (lightMode) {
        Color.Black.copy(alpha = WhaleTokens.LightOutline.outerDarkAlpha)
    } else {
        Color.White.copy(alpha = 0.14f)
    }
    val innerHighlight = if (lightMode) {
        Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = WhaleTokens.LightOutline.innerHighlightAlpha),
                Color.White.copy(alpha = 0.42f),
            ),
        )
    } else {
        Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = 0.18f),
                Color.White.copy(alpha = 0.03f),
            ),
        )
    }

    val fillColor = if (hazeState != null) {
        if (lightMode) Color.White.copy(alpha = 0.62f) else GlassPalette.Bg.copy(alpha = 0.56f)
    } else {
        if (lightMode) Color.White.copy(alpha = 0.80f) else GlassPalette.Surface
    }

    val hazeModifier = if (hazeState != null) {
        Modifier.hazeEffect(
            state = hazeState,
            style = HazeStyle(
                backgroundColor = GlassPalette.Bg,
                blurRadius = 22.dp,
                tint = HazeTint(fillColor),
                noiseFactor = if (lightMode) 0.02f else 0.04f,
            ),
        )
    } else {
        Modifier.background(fillColor)
    }

    Box(
        modifier = modifier
            .clip(outerShape)
            .then(hazeModifier)
            .border(1.dp, outerStroke, outerShape)
            .padding(1.dp)
            .clip(innerShape)
            .border(1.dp, innerHighlight, innerShape),
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            content = content,
        )
    }
}
