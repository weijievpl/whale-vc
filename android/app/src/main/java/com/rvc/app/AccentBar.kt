/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.rvc.app.theme.AccentHue
import top.yukonga.miuix.kmp.basic.Text

/**
 * T-129 强调色：横向长椭圆的全光谱渐变条，取代六颗固定圆点。
 *
 * - T-173：拖到哪里，全站的颜色就跟到哪里（[onPreview] 只改内存里的颜色，见 [AccentTide]）；松手或点一下才由 [onPick] 存下来。
 * - 点一下，圆钮带着弹性滑过去；恢复默认也是滑回去。
 * - 色带只画一次，圆钮自成一层（[SlideBar]）；拖动中这里不重组，也不新建任何画笔。
 * - 颜色全部来自 [AccentHue]，亮度锁死，拖到哪里都看得清字。旧版本存下的颜色原样保留，圆钮停在它的色相上，直到再次拖动。
 * - 「默认珊瑚 / 默认陶土」只在自己选过颜色时出现，点了一定有变化。
 */
@Composable
internal fun AccentBar(chosen: Int?, photo: Int?, skin: String, onPreview: (Int) -> Unit, onPick: (Int) -> Unit, onReset: () -> Unit) {
    val mode = GlassPalette.themeMode
    // 定下来的颜色。全站正画着的可能还在过渡，圆钮不能拿它当位置，不然会跟着走一段弯路。
    val resting = remember(chosen, photo, skin, mode) { ThemeAccentResolver.resolve(ThemeAccentInputs(skin, mode, chosen, photo)).primary }
    val status = SettingsGeometry.accentStatus(chosen, fromPhoto = photo != null, skin)
    // 手指底下还没定下来的颜色，0 表示没有。选中的颜色落定（chosen 变了）时换一个新的，读数不会闪回旧名字。
    val preview = remember(chosen) { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf(false) }
    val place = AccentHue.positionOf(resting)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val knob = GlassPalette.sliderThumb()
    val shade = GlassPalette.rackSliderThumbShadow()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) { }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("强调色", fontSize = WhaleType.Body, color = GlassPalette.Ink, maxLines = 1)
                AccentReadout(preview, resting, status)
            }
            if (chosen != null) {
                WhaleButton(SettingsGeometry.accentReset(skin), onClick = onReset, tier = WhaleButtonTier.SMALL, onClickLabel = "恢复默认强调色")
            }
        }
        SlideBar(
            label = "强调色",
            value = place,
            valueText = status,
            valueRange = 0f..1f,
            onValueChange = { at ->
                preview.intValue = AccentHue.argbAt(at)
                if (dragging) onPreview(preview.intValue) else onPick(preview.intValue)
            },
            modifier = Modifier.drawCached(AccentBand(GlassPalette.accentBandRim(), rtl), accentBandDraw),
            step = AccentHue.STEP,
            height = SettingsGeometry.ACCENT_BAR_HEIGHT_DP.dp,
            pad = (SettingsGeometry.ACCENT_KNOB_DP / 2f).dp,
            heldScale = 1.1f,
            glide = KnobGlide,
            onDragState = { down ->
                dragging = down
                if (!down && preview.intValue != 0) onPick(preview.intValue)
            },
        ) { at, grow ->
            val radius = (SettingsGeometry.ACCENT_KNOB_DP / 2f).dp.toPx()
            val spot = slideSpot(at, radius, rtl)
            // 停着时圆钮里是真正在用的颜色（旧颜色、照片取色不一定在色带上）；动起来就是正下方那一格。
            val tone = Color(if (at == place) resting else AccentHue.argbAt(at))
            for (ring in 2 downTo 0) drawCircle(tone.copy(alpha = GlassPalette.accentGlowAlpha(ring)), radius * grow + (4 + 4 * ring).dp.toPx(), spot)
            drawCircle(shade, radius * grow + 1.dp.toPx(), spot + Offset(0f, 1.dp.toPx()))
            drawCircle(knob, radius * grow, spot)
            drawCircle(tone, (radius - 4.dp.toPx()) * grow, spot)
        }
    }
}

/** 圆钮滑过去的手感：过一点头，再回来停住。 */
private val KnobGlide = spring<Float>(dampingRatio = .7f, stiffness = 280f, visibilityThreshold = .0005f)

/** 标题下的读数单独一块：拖动时一秒变几十次，只重组这一行字。字色按预览中的颜色推导，任何颜色都 ≥ 4.5:1。 */
@Composable
private fun AccentReadout(preview: IntState, resting: Int, status: String) {
    val live = preview.intValue
    Text(
        text = if (live == 0) status else AccentHue.describe(live),
        fontSize = WhaleType.Caption,
        color = GlassPalette.accentInk(Color(if (live == 0) resting else live)),
        fontWeight = FontWeight(600),
        style = WhaleType.Tabular,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 色带的外观参数，按值相等：重组多少次都沿用同一支渐变画笔。 */
private data class AccentBand(val rim: Color, val rtl: Boolean)

private val accentBandDraw: CacheDrawScope.(AccentBand) -> DrawResult = { band ->
    val thick = SettingsGeometry.ACCENT_BAND_DP.dp.toPx()
    val pad = (SettingsGeometry.ACCENT_KNOB_DP / 2f).dp.toPx()
    val far = size.width - pad
    val fill = Brush.horizontalGradient(
        colors = List(AccentHue.SLOTS + 1) { Color(AccentHue.argbAt(it * AccentHue.STEP)) },
        startX = if (band.rtl) far else pad,
        endX = if (band.rtl) pad else far,
    )
    val top = (size.height - thick) / 2f
    val hair = 1.dp.toPx()
    val edge = Stroke(hair)
    onDrawBehind {
        drawRoundRect(fill, Offset(0f, top), Size(size.width, thick), CornerRadius(thick / 2f))
        drawRoundRect(band.rim, Offset(hair / 2f, top + hair / 2f), Size(size.width - hair, thick - hair), CornerRadius((thick - hair) / 2f), style = edge)
    }
}
