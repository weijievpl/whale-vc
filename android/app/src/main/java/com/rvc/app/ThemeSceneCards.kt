/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.rvc.app.ui.design.PressRebound
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.pressRebound
import com.rvc.app.ui.design.rememberWhaleHaptics
import top.yukonga.miuix.kmp.basic.Text

/** 【T-119】浅色 / 深色各一张海景卡（画法出自 Astra 的 T-112 提案），点一张就固定成那种模式。 */
@Composable
internal fun ThemeSceneCards(themeMode: String, onPick: (String) -> Unit) {
    val shown = ThemeModePolicy.shown(themeMode, GlassPalette.themeMode)
    Row(
        Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(SettingsGeometry.SECTION_SPACING_DP.dp),
    ) {
        for (mode in ThemeModePolicy.SCENES) {
            ThemeSceneCard(day = mode == "light", selected = shown == mode, onClick = { onPick(mode) }, modifier = Modifier.weight(1f))
        }
    }
}

/** 与机架场景卡同一种做法：图铺到卡片边，名字在下面；选中时描主色边并打勾，不只靠颜色区分。 */
@Composable
private fun ThemeSceneCard(day: Boolean, selected: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val shape = RoundedCornerShape(GlassPalette.cardRadius().dp)
    val haptics = rememberWhaleHaptics()
    val interaction = remember { MutableInteractionSource() }
    Column(
        modifier
            .pressRebound(interaction, PressRebound.CARD)
            .whaleGroupSurface()
            .then(if (selected) Modifier.border(2.dp, GlassPalette.PrimaryInk, shape) else Modifier)
            .selectable(selected = selected, interactionSource = interaction, indication = LocalIndication.current, role = Role.RadioButton) {
                haptics.picked(already = selected)
                onClick()
            },
    ) {
        Spacer(Modifier.fillMaxWidth().height(SettingsGeometry.SCENE_HEIGHT_DP.dp).seascape(day))
        Row(
            Modifier.fillMaxWidth().heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (day) "浅色" else "深色",
                modifier = Modifier.weight(1f),
                fontSize = WhaleType.Body,
                color = if (selected) GlassPalette.PrimaryInk else GlassPalette.Ink,
                fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
            )
            if (selected) {
                Box(Modifier.size(24.dp).clip(CircleShape).background(GlassPalette.Primary), contentAlignment = Alignment.Center) {
                    WhaleGlyphIcon(WhaleGlyph.CHECK, tint = GlassPalette.OnPrimary, size = 14.dp)
                }
            }
        }
    }
}

/** 天空、日月与四层海浪。路径和画笔只在尺寸变化时重建，静止时没有逐帧开销；月牙是闭合路径，不用离屏擦除。 */
private fun Modifier.seascape(day: Boolean): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val (top, horizon) = GlassPalette.sceneSky(day)
    val sky = Brush.verticalGradient(listOf(top, horizon))
    val sea = GlassPalette.sceneSea(day)
    val sun = GlassPalette.sceneSun(day)
    val radius = h * .19f
    val orb = Offset(w * .32f, h * .36f)
    val moon = Path().apply {
        moveTo(orb.x, orb.y - radius)
        cubicTo(orb.x - 1.65f * radius, orb.y - .93f * radius, orb.x - radius, orb.y + 1.87f * radius, orb.x + radius, orb.y + .52f * radius)
        cubicTo(orb.x + .28f * radius, orb.y + .80f * radius, orb.x - .53f * radius, orb.y - .12f * radius, orb.x, orb.y - radius)
        close()
    }
    val star = Path().apply {
        moveTo(.66f * w, .29f * h)
        lineTo(.67f * w, .35f * h)
        lineTo(.71f * w, .37f * h)
        lineTo(.67f * w, .38f * h)
        lineTo(.66f * w, .45f * h)
        lineTo(.65f * w, .38f * h)
        lineTo(.61f * w, .37f * h)
        lineTo(.65f * w, .35f * h)
        close()
    }
    fun wave(from: Float, bend1: Float, bend2: Float, to: Float) = Path().apply {
        moveTo(0f, h)
        lineTo(0f, h * from)
        cubicTo(.26f * w, bend1 * h, .60f * w, bend2 * h, w, to * h)
        lineTo(w, h)
        close()
    }
    val distant = wave(.69f, .32f, .82f, .48f)
    val middle = wave(.81f, .96f, .42f, .74f)
    val near = wave(.79f, .51f, 1.06f, .85f)
    val foam = wave(.94f, .62f, 1.18f, .78f)
    onDrawBehind {
        drawRect(sky)
        if (day) {
            drawCircle(sun, radius, orb)
        } else {
            drawPath(moon, sun)
            drawPath(star, sun)
            drawCircle(sun, 1.2.dp.toPx(), Offset(.49f * w, .27f * h))
            drawCircle(sun, 1.dp.toPx(), Offset(.78f * w, .18f * h))
        }
        drawPath(distant, horizon.copy(alpha = .64f))
        drawPath(middle, sea.copy(alpha = .58f))
        drawPath(near, sea)
        drawPath(foam, horizon.copy(alpha = .36f))
    }
}
