/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

object WhaleAdaptiveLayoutPolicy {
    const val MAX_CONTENT_WIDTH_DP = 1120

    fun isTwoPane(windowSizeClass: WindowSizeClass): Boolean =
        windowSizeClass.widthSizeClass != WindowWidthSizeClass.Compact

    fun isTwoPane(widthDp: Int): Boolean =
        WhaleTokens.windowLevel(widthDp) != WhaleTokens.WindowLevel.Compact

    fun maxContainerWidthDp(widthDp: Int): Int = when (WhaleTokens.windowLevel(widthDp)) {
        WhaleTokens.WindowLevel.Compact -> widthDp.coerceAtLeast(0)
        WhaleTokens.WindowLevel.Medium -> minOf(widthDp, 840)
        WhaleTokens.WindowLevel.Expanded -> minOf(widthDp, MAX_CONTENT_WIDTH_DP)
    }
}

/**
 * Responsive two-pane container that preserves caller [modifier] consistently across both
 * compact (single-column) and medium/expanded (side-by-side) layouts.
 */
@Composable
fun WhaleAdaptiveTwoPane(
    windowSizeClass: WindowSizeClass,
    modifier: Modifier = Modifier,
    maxWidth: Dp = WhaleAdaptiveLayoutPolicy.MAX_CONTENT_WIDTH_DP.dp,
    left: @Composable () -> Unit,
    right: @Composable () -> Unit,
) {
    WhaleAdaptiveTwoPane(
        twoPane = WhaleAdaptiveLayoutPolicy.isTwoPane(windowSizeClass),
        modifier = modifier,
        maxWidth = maxWidth,
        left = left,
        right = right,
    )
}

@Composable
fun WhaleAdaptiveTwoPane(
    widthDp: Int,
    modifier: Modifier = Modifier,
    maxWidth: Dp = WhaleAdaptiveLayoutPolicy.MAX_CONTENT_WIDTH_DP.dp,
    left: @Composable () -> Unit,
    right: @Composable () -> Unit,
) {
    WhaleAdaptiveTwoPane(
        twoPane = WhaleAdaptiveLayoutPolicy.isTwoPane(widthDp),
        modifier = modifier,
        maxWidth = maxWidth,
        left = left,
        right = right,
    )
}

@Composable
private fun WhaleAdaptiveTwoPane(
    twoPane: Boolean,
    modifier: Modifier,
    maxWidth: Dp,
    left: @Composable () -> Unit,
    right: @Composable () -> Unit,
) {
    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.TopCenter,
    ) {
        if (twoPane) {
            Row(
                modifier = Modifier.fillMaxWidth().widthIn(max = maxWidth),
                horizontalArrangement = Arrangement.spacedBy(WhaleTokens.Spacing.lg.dp),
            ) {
                Box(Modifier.weight(1f)) { left() }
                Box(Modifier.weight(1f)) { right() }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(WhaleTokens.Spacing.md.dp),
            ) {
                left()
                right()
            }
        }
    }
}
