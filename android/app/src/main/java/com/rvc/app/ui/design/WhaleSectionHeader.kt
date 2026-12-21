/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rvc.app.GlassPalette
import com.rvc.app.WhaleType
import top.yukonga.miuix.kmp.basic.Text

/** The single canonical section header primitive replacing scattered SectionLabel helpers. */
@Composable
fun WhaleSectionHeader(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = WhaleTokens.Spacing.sm.dp, bottom = WhaleTokens.Spacing.xs.dp),
        horizontalArrangement = Arrangement.spacedBy(WhaleTokens.Spacing.sm.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                fontSize = WhaleType.Callout,
                fontWeight = FontWeight.SemiBold,
                color = GlassPalette.Ink2,
                letterSpacing = 0.3.sp,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    fontSize = WhaleType.Caption,
                    color = GlassPalette.Ink3,
                )
            }
        }
        action?.invoke()
    }
}
