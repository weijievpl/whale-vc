/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kyant.capsule.ContinuousRoundedRectangle
import com.kyant.capsule.continuities.G2Continuity
import com.rvc.app.GlassPalette
import com.rvc.app.WhaleButtonTier
import com.rvc.app.WhaleDialogPolicy
import com.rvc.app.WhaleType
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
    // T-111：状态只由圆点与淡底说明，文字深浅两套都用正文色；描边退到刚好收住边缘，四页页头不再各顶一圈彩框。
    val bgAlpha = if (lightMode) 0.12f else 0.16f
    val borderAlpha = if (lightMode) 0.22f else 0.28f
    val textColor = if (health == WhaleStatusPillPolicy.Health.Idle) GlassPalette.pageInk2() else GlassPalette.Ink

    val interaction = remember { MutableInteractionSource() }
    // T-111：可见胶囊 36dp，可点时外层补足 48dp 触控热区；涟漪只画在可见胶囊内。
    Box(
        modifier = modifier.then(
            if (onClick != null) {
                Modifier
                    .heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)
                    .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            } else Modifier,
        ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = WhaleButtonTier.SMALL.visualDp.dp)
                .clip(shape)
                .background(tint.copy(alpha = bgAlpha))
                .border(1.dp, tint.copy(alpha = borderAlpha), shape)
                .indication(interaction, LocalIndication.current)
                .padding(horizontal = WhaleTokens.Spacing.md.dp, vertical = WhaleTokens.Spacing.xs.dp),
            horizontalArrangement = Arrangement.spacedBy(WhaleTokens.Spacing.sm.dp),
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
                fontSize = WhaleType.Caption,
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
                    fontSize = WhaleType.Micro,
                    color = GlassPalette.Ink2,
                    maxLines = 1,
                )
            }
        }
    }
}
