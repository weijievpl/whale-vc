/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.capsule.ContinuousRoundedRectangle
import com.kyant.capsule.continuities.G2Continuity
import com.rvc.app.GlassPalette
import top.yukonga.miuix.kmp.basic.Text

object WhaleStatusPillPolicy {
    enum class Health { Normal, Warn, Danger, Idle }

    fun color(health: Health): Long = when (health) {
        Health.Normal -> 0xFF36C982
        Health.Warn -> 0xFFFFB547
        Health.Danger -> 0xFFE85D67
        Health.Idle -> 0xFF8B93A6
    }
}

@Composable
fun WhaleStatusPill(
    label: String,
    health: WhaleStatusPillPolicy.Health = WhaleStatusPillPolicy.Health.Idle,
    modifier: Modifier = Modifier,
    trailing: String? = null,
    onClick: (() -> Unit)? = null,
    trailingGlyph: WhaleGlyph? = null,
) {
    val shape = ContinuousRoundedRectangle(WhaleTokens.CornerRadius.pill.dp, continuity = G2Continuity())
    val tint: Color = when (health) {
        WhaleStatusPillPolicy.Health.Normal -> GlassPalette.Ok
        WhaleStatusPillPolicy.Health.Warn -> GlassPalette.Warn
        WhaleStatusPillPolicy.Health.Danger -> GlassPalette.Danger
        WhaleStatusPillPolicy.Health.Idle -> GlassPalette.Ink3
    }
    val lightMode = GlassPalette.themeMode == "light"
    val bgAlpha = if (lightMode) 0.14f else 0.16f
    val borderAlpha = if (lightMode) 0.34f else 0.42f
    val textColor = when {
        health == WhaleStatusPillPolicy.Health.Idle -> GlassPalette.Ink2
        lightMode -> GlassPalette.Ink
        else -> tint
    }

    Row(
        modifier = modifier
            .then(
                if (onClick != null) Modifier.defaultMinSize(minHeight = 48.dp)
                    .clip(shape).clickable(role = Role.Button, onClick = onClick).padding(vertical = 7.dp)
                else Modifier,
            )
            .defaultMinSize(minHeight = 34.dp)
            .clip(shape)
            .background(GlassPalette.Surface).background(tint.copy(alpha = bgAlpha))
            .border(1.dp, tint.copy(alpha = borderAlpha), shape)
            .padding(horizontal = WhaleTokens.Spacing.md.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(tint),
        )
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (trailingGlyph != null) {
            // 【第四波 8a】矢量箭头，不再依赖字体里的「›」字符。
            WhaleGlyphIcon(trailingGlyph, tint = GlassPalette.Ink2, size = 12.dp)
        } else if (!trailing.isNullOrBlank()) {
            Text(
                text = trailing,
                fontSize = 11.sp,
                color = GlassPalette.Ink2,
                maxLines = 1,
            )
        }
    }
}
