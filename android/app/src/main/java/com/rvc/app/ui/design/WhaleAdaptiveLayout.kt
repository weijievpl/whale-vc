package com.rvc.app.ui.design

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass

object WhaleAdaptiveLayoutPolicy {
    fun isTwoPane(windowSizeClass: WindowSizeClass): Boolean =
        windowSizeClass.widthSizeClass != WindowWidthSizeClass.Compact
}

@Composable
fun WhaleAdaptiveTwoPane(
    windowSizeClass: WindowSizeClass,
    modifier: Modifier = Modifier,
    left: @Composable () -> Unit,
    right: @Composable () -> Unit,
) {
    if (WhaleAdaptiveLayoutPolicy.isTwoPane(windowSizeClass)) {
        Row(
            modifier.fillMaxWidth().widthIn(max = 1200.dp),
            horizontalArrangement = Arrangement.spacedBy(WhaleTokens.Spacing.lg.dp),
        ) {
            Box(Modifier.weight(1f)) { left() }
            Box(Modifier.weight(1f)) { right() }
        }
    } else {
        androidx.compose.foundation.layout.Column(
            modifier,
            verticalArrangement = Arrangement.spacedBy(WhaleTokens.Spacing.md.dp),
        ) {
            left()
            right()
        }
    }
}
