/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text

/**
 * 顶部全局提示胶囊（第一波 1a）：状态栏下方居中、宽度随文字、最多 3 行，左侧语义色图标。
 * 点击或上滑立即关闭；停留时长由 [NoticePolicy] 按等级与字数决定（调用方负责计时）。
 *
 * 120Hz 红线：进出场与上滑跟手只在 graphicsLayer 里读动画值，只改 RenderNode 的位移、缩放与透明度，
 * 不重组、不重测；透明度用 ModulateAlpha 逐绘制指令调制，连胶囊大小的离屏层都不开；全程无模糊。
 */
@Composable
internal fun WhaleNoticeCapsule(
    text: String,
    tone: NoticeTone,
    visible: Boolean,
    reduceMotion: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val progress = remember { Animatable(0f) }
    var mounted by remember { mutableStateOf(visible) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(visible, reduceMotion) {
        if (visible) {
            dragOffset = 0f
            mounted = true
            if (reduceMotion) progress.snapTo(1f)
            else progress.animateTo(1f, spring(dampingRatio = .82f, stiffness = 520f))
        } else {
            if (reduceMotion) progress.snapTo(0f)
            else progress.animateTo(0f, tween(durationMillis = 160, easing = FastOutLinearInEasing))
            mounted = false
        }
    }
    if (!mounted) return

    val shape = RoundedCornerShape(NoticeGeometry.CORNER_DP.dp)
    Row(
        modifier = modifier
            .graphicsLayer {
                val p = progress.value
                compositingStrategy = CompositingStrategy.ModulateAlpha
                alpha = p
                translationY = (1f - p) * -NoticeGeometry.ENTER_RISE_DP.dp.toPx() + dragOffset
                val s = NoticeGeometry.ENTER_SCALE + (1f - NoticeGeometry.ENTER_SCALE) * p
                scaleX = s
                scaleY = s
            }
            .widthIn(max = NoticeGeometry.MAX_WIDTH_DP.dp)
            .heightIn(min = NoticeGeometry.MIN_HEIGHT_DP.dp)
            .shadow(8.dp, shape, ambientColor = GlassPalette.noticeShadow(), spotColor = GlassPalette.noticeShadow())
            .clip(shape)
            .background(GlassPalette.noticeSurface())
            .border(1.dp, GlassPalette.noticeRim(tone), shape)
            .pointerInput(Unit) {
                val dismissPx = NoticeGeometry.SWIPE_DISMISS_DP.dp.toPx()
                val maxUpPx = NoticeGeometry.SWIPE_MAX_DP.dp.toPx()
                detectVerticalDragGestures(
                    onDragEnd = {
                        if (dragOffset <= -dismissPx) {
                            currentOnDismiss()
                        } else {
                            val from = dragOffset
                            scope.launch {
                                animate(from, 0f, animationSpec = spring(dampingRatio = .8f, stiffness = 600f)) { value, _ ->
                                    dragOffset = value
                                }
                            }
                        }
                    },
                    onDragCancel = { dragOffset = 0f },
                ) { change, dragAmount ->
                    change.consume()
                    dragOffset = (dragOffset + dragAmount).coerceIn(-maxUpPx, 0f)
                }
            }
            .clickable(role = Role.Button, onClickLabel = "关闭提示") { currentOnDismiss() }
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(start = 10.dp, end = 16.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NoticeToneGlyph(tone)
        Spacer(Modifier.width(10.dp))
        Text(
            text = text,
            fontSize = 13.sp,
            color = GlassPalette.Ink,
            fontWeight = FontWeight(500),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 语义图标：浅色圆底 + 矢量笔画（✓ / ! / × / i），不依赖字体回退的 Unicode 字形；路径在 drawWithCache 里只建一次。 */
@Composable
private fun NoticeToneGlyph(tone: NoticeTone) {
    val ink = GlassPalette.noticeToneInk(tone)
    val soft = GlassPalette.noticeToneSoft(tone)
    Spacer(
        Modifier
            .size(NoticeGeometry.GLYPH_DP.dp)
            .drawWithCache {
                val w = size.width
                val h = size.height
                val strokeWidth = 1.8.dp.toPx()
                val stroke = Stroke(strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
                val path = Path()
                when (tone) {
                    NoticeTone.SUCCESS -> {
                        path.moveTo(w * .30f, h * .52f)
                        path.lineTo(w * .45f, h * .66f)
                        path.lineTo(w * .71f, h * .38f)
                    }
                    NoticeTone.ERROR -> {
                        path.moveTo(w * .36f, h * .36f)
                        path.lineTo(w * .64f, h * .64f)
                        path.moveTo(w * .64f, h * .36f)
                        path.lineTo(w * .36f, h * .64f)
                    }
                    NoticeTone.WARN -> {
                        path.moveTo(w * .5f, h * .27f)
                        path.lineTo(w * .5f, h * .55f)
                    }
                    NoticeTone.INFO -> {
                        path.moveTo(w * .5f, h * .45f)
                        path.lineTo(w * .5f, h * .73f)
                    }
                }
                val dotY = when (tone) {
                    NoticeTone.WARN -> h * .73f
                    NoticeTone.INFO -> h * .28f
                    NoticeTone.SUCCESS, NoticeTone.ERROR -> -1f
                }
                onDrawBehind {
                    drawCircle(soft)
                    drawPath(path, ink, style = stroke)
                    if (dotY >= 0f) drawCircle(ink, radius = strokeWidth * .62f, center = Offset(w * .5f, dotY))
                }
            },
    )
}
