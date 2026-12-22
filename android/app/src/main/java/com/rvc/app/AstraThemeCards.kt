/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Text

/** Selecting a landscape pins that mode. With "auto" the check follows the effective system mode. */
@Composable
internal fun AstraThemeCards(themeMode: String, onPick: (String) -> Unit) {
    val effective = if (themeMode == "auto") GlassPalette.themeMode else themeMode
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        for (mode in listOf("light", "dark")) {
            val light = mode == "light"
            val selected = effective == mode
            Column(
                Modifier.weight(1f).clip(WhaleRadius.Large)
                    .background(GlassPalette.Surface)
                    .border(if (selected) 2.dp else 1.dp,
                        if (selected) GlassPalette.PrimaryInk else GlassPalette.LineStrong, WhaleRadius.Large)
                    .selectable(selected, role = androidx.compose.ui.semantics.Role.RadioButton) { onPick(mode) }
                    .padding(4.dp),
            ) {
                Box(Modifier.fillMaxWidth().height(94.dp).clip(WhaleRadius.Large).landscape(light))
                Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(if (light) "浅色" else "深色", color = GlassPalette.Ink,
                        fontSize = WhaleType.Body, fontWeight = FontWeight.Bold)
                    if (selected) AstraCheck()
                    else Box(Modifier.size(20.dp).border(1.dp, GlassPalette.Ink3, CircleShape))
                }
            }
        }
    }
}

/** Draw two waves, a sky and one luminary once per size. The crescent is a closed path, no erasing layer. */
private fun Modifier.landscape(day: Boolean) = drawWithCache {
    val w = size.width
    val h = size.height
    val (top, horizon) = GlassPalette.sky(day)
    val sky = Brush.verticalGradient(listOf(top, horizon))
    val water = GlassPalette.ocean(day)
    val sun = GlassPalette.sun(day)
    val radius = h * .19f
    val cx = w * .32f
    val cy = h * .36f
    val moon = Path().apply {
        moveTo(cx, cy - radius)
        cubicTo(cx - 1.65f * radius, cy - .93f * radius, cx - radius, cy + 1.87f * radius, cx + radius, cy + .52f * radius)
        cubicTo(cx + .28f * radius, cy + .80f * radius, cx - .53f * radius, cy - .12f * radius, cx, cy - radius)
        close()
    }
    fun wave(y: Float, y1: Float, y2: Float, end: Float) = Path().apply {
        moveTo(0f, h)
        lineTo(0f, h * y)
        cubicTo(.26f * w, y1 * h, .60f * w, y2 * h, w, end * h)
        lineTo(w, h)
        close()
    }
    val distant = wave(.69f, .32f, .82f, .48f)
    val middle = wave(.81f, .96f, .42f, .74f)
    val near = wave(.79f, .51f, 1.06f, .85f)
    val foam = wave(.94f, .62f, 1.18f, .78f)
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
    onDrawBehind {
        drawRect(sky)
        if (day) drawCircle(sun, radius, Offset(cx, cy))
        else {
            drawPath(moon, sun)
            drawPath(star, sun)
            drawCircle(sun, 1.2.dp.toPx(), Offset(.49f * w, .27f * h))
            drawCircle(sun, 1.dp.toPx(), Offset(.78f * w, .18f * h))
        }
        drawPath(distant, horizon.copy(alpha = .64f))
        drawPath(middle, water.copy(alpha = .58f))
        drawPath(near, water)
        drawPath(foam, horizon.copy(alpha = .36f))
    }
}
