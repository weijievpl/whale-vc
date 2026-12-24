/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.rvc.app.ui.design.PressRebound
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.WhaleHaptic
import com.rvc.app.ui.design.pressRebound
import com.rvc.app.ui.design.rememberWhaleHaptics

/**
 * T-120：圆形图标按钮。主要动作是主色实底、可见 48dp；次要动作是中性底、可见 40dp；热区一律 48dp。
 * [label] 写动作本身（「暂停伴奏」），读屏直接念它。
 */
@Composable
internal fun WhaleIconButton(
    glyph: WhaleGlyph,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    enabled: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    val haptics = rememberWhaleHaptics()
    val fade = if (enabled) 1f else .45f
    val fill = if (primary) GlassPalette.Primary else GlassPalette.neutralFill()
    val ink = if (primary) GlassPalette.OnPrimary else GlassPalette.Ink
    Box(
        modifier
            .size(WhaleDialogPolicy.MIN_TOUCH_DP.dp)
            .semantics { contentDescription = label }
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button) {
                if (primary) haptics.perform(WhaleHaptic.PICK)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .pressRebound(interaction, PressRebound.SMALL)
                .size(if (primary) 48.dp else 40.dp)
                .clip(CircleShape)
                .background(fill.copy(alpha = fill.alpha * fade))
                .indication(interaction, LocalIndication.current),
            contentAlignment = Alignment.Center,
        ) {
            WhaleGlyphIcon(glyph, tint = ink.copy(alpha = ink.alpha * fade), size = if (primary) 22.dp else 18.dp)
        }
    }
}
