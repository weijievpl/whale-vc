package com.rvc.app.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import com.kyant.capsule.ContinuousRoundedRectangle
import com.kyant.capsule.continuities.G2Continuity

/** Standalone G2 card primitive. Existing screens intentionally do not consume it yet. */
@Composable
fun WhaleGlassCard(
    modifier: Modifier = Modifier,
    lightMode: Boolean = true,
    hazeState: HazeState? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    // hazeState is reserved for the Sunday composition pass; keeping it in the API
    // avoids coupling this foundation to a particular Haze rendering strategy.
    @Suppress("UNUSED_VARIABLE")
    val reservedHaze = hazeState
    val shape = ContinuousRoundedRectangle(WhaleTokens.CornerRadius.lg.dp, continuity = G2Continuity())
    val outer = if (lightMode) {
        Color.Black.copy(alpha = WhaleTokens.LightOutline.outerDarkAlpha)
    } else Color.White.copy(alpha = 0.16f)
    val inner = if (lightMode) {
        Color.White.copy(alpha = WhaleTokens.LightOutline.innerHighlightAlpha)
    } else Color.White.copy(alpha = 0.08f)
    Column(
        modifier = modifier
            .clip(shape)
            .background(Color.White.copy(alpha = if (lightMode) 0.72f else 0.10f))
            .border(1.dp, outer, shape)
            .border(1.dp, inner, shape)
            .padding(WhaleTokens.Spacing.lg.dp),
        content = content,
    )
}
