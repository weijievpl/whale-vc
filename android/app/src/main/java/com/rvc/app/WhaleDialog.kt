/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rvc.app.ui.design.PressRebound
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.WhaleHaptic
import com.rvc.app.ui.design.pressRebound
import com.rvc.app.ui.design.rememberWhaleHaptics
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import top.yukonga.miuix.kmp.basic.Text

/** 弹窗底部的一个操作。danger = true 时主要按钮显示为红色。 */
class WhaleDialogAction(
    val label: String,
    val danger: Boolean = false,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/**
 * 【第四波 7a】统一按钮：可见高度按 [WhaleButtonTier] 分 44 / 40 / 32 三档，排版最少占 40dp，触控热区恒 ≥48dp。
 * 按压涟漪只画在可见胶囊内；颜色全部来自 GlassPalette。
 */
@Composable
internal fun WhaleButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tier: WhaleButtonTier = WhaleButtonTier.MEDIUM,
    style: WhaleButtonStyle = WhaleButtonStyle.SECONDARY,
    enabled: Boolean = true,
    shape: Shape = GlassPalette.PillShape,
    onClickLabel: String? = null,
) {
    val bg = when (style) {
        // T-111：次要按钮与强调按钮同一块中性底，只靠字色分层；白底胶囊放在白卡片上几乎看不见边界。
        WhaleButtonStyle.SECONDARY -> GlassPalette.neutralFill()
        // 【去 AI 味 G1】强调按钮改中性底 + 主色字，不再铺粉底。
        WhaleButtonStyle.TONAL -> GlassPalette.neutralFill()
        WhaleButtonStyle.PRIMARY -> GlassPalette.Primary
        WhaleButtonStyle.DANGER -> GlassPalette.dangerSoft()
        WhaleButtonStyle.PLAIN -> Color.Transparent
    }
    val rim = when (style) {
        WhaleButtonStyle.SECONDARY -> Color.Transparent
        WhaleButtonStyle.TONAL -> Color.Transparent
        WhaleButtonStyle.PRIMARY -> GlassPalette.Primary
        WhaleButtonStyle.DANGER -> Color.Transparent
        WhaleButtonStyle.PLAIN -> Color.Transparent
    }
    val ink = when (style) {
        WhaleButtonStyle.SECONDARY -> GlassPalette.Ink
        WhaleButtonStyle.TONAL -> GlassPalette.PrimaryInk
        WhaleButtonStyle.PRIMARY -> GlassPalette.OnPrimary
        WhaleButtonStyle.DANGER -> GlassPalette.DangerInk
        WhaleButtonStyle.PLAIN -> GlassPalette.PrimaryInk
    }
    val fade = if (enabled) 1f else 0.45f
    val interaction = remember { MutableInteractionSource() }
    val haptics = rememberWhaleHaptics()
    Box(
        modifier
            .heightIn(min = WhaleDialogPolicy.SLOT_DP.dp)
            .widthIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClickLabel = onClickLabel,
            ) {
                // 一屏最多一颗主按钮，只有它按下去带触感；次要按钮只有回弹，不处处都震。
                if (style == WhaleButtonStyle.PRIMARY) haptics.perform(WhaleHaptic.PICK)
                onClick()
            },
        propagateMinConstraints = true,
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .pressRebound(interaction, PressRebound.BUTTON)
                .requiredHeightIn(min = tier.visualDp.dp)
                .clip(shape)
                .background(bg.copy(alpha = bg.alpha * fade))
                .border(1.dp, rim.copy(alpha = rim.alpha * fade), shape)
                .indication(interaction, LocalIndication.current)
                .padding(horizontal = tier.horizontalPaddingDp.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text,
                color = ink.copy(alpha = ink.alpha * fade),
                fontSize = tier.fontSp.sp,
                fontWeight = FontWeight(600),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 【第四波 7a】统一弹窗骨架：标题 + 说明 + 内容 + 底部按钮行（次要在左、主要在右，危险为红色）。
 * 只用系统 Dialog 自带的背景暗化，零模糊；内容不嵌套滚动，保持紧凑。
 */
@Composable
internal fun WhaleDialog(
    title: String,
    onDismissRequest: () -> Unit,
    message: String? = null,
    primary: WhaleDialogAction? = null,
    secondary: WhaleDialogAction? = null,
    content: @Composable ColumnScope.() -> Unit = {},
) {
    Dialog(onDismissRequest = onDismissRequest) {
        val shape = RoundedCornerShape(GlassPalette.cardRadius().dp)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(GlassPalette.modalDialogSurface())
                .border(1.dp, GlassPalette.LineStrong, shape)
                .semantics { paneTitle = title }
                .padding(BusHomeGeometry.CARD_PADDING_DP.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                title,
                Modifier.semantics { heading() },
                color = GlassPalette.Ink,
                fontSize = WhaleType.Headline,
                fontWeight = FontWeight(700),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            message?.let { Text(it, color = GlassPalette.Ink2, fontSize = WhaleType.Callout) }
            content()
            if (primary != null || secondary != null) {
                Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // 次要在左、主要在右（RTL 语言由布局自动镜像）。
                    secondary?.let { action ->
                        WhaleButton(action.label, action.onClick, Modifier.weight(1f), tier = WhaleButtonTier.MEDIUM,
                            style = WhaleButtonStyle.SECONDARY, enabled = action.enabled)
                    }
                    primary?.let { action ->
                        WhaleButton(action.label, action.onClick, Modifier.weight(1f), tier = WhaleButtonTier.MEDIUM,
                            style = WhaleDialogPolicy.confirmStyle(action.danger), enabled = action.enabled)
                    }
                }
            }
        }
    }
}

/** 弹层的边框：平时铺满屏宽；[Card] 是一张卡片，屏幕再宽也只有这么宽，留白也多一点。 */
internal enum class SheetFrame(val widest: Dp, val padding: Dp) {
    Full(Dp.Unspecified, BusHomeGeometry.CARD_PADDING_DP.dp),
    Card(480.dp, 20.dp),
}

/**
 * 【第四波 7a】统一底部弹层：顶部拖动把手（下拉关闭）+ 标题 +「完成」，内容不嵌套滚动。
 * 只用系统 Dialog 自带的背景暗化，零模糊；进场与拖动位移只在 graphicsLayer 里读取，不触发重组。
 * 【去 AI 味 V1】scrollable = true 时正文是唯一一层滚动（把手与标题固定），弹层最高约 92% 屏高；
 * 「完成」改为不带底色的主色文字按钮（原生系统抽屉的写法）。
 */
@Composable
internal fun WhaleSheet(
    title: String,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    subtitleLines: Int = Int.MAX_VALUE,
    doneLabel: String = "完成",
    scrollable: Boolean = false,
    /** 正文是一组组卡片：抽屉铺页面底色，卡片才浮得出来。直接放滑杆这类控件的抽屉传 false，仍用卡片底色。 */
    grouped: Boolean = scrollable,
    /** 标题左边的单色小图标。 */
    mark: WhaleGlyph? = null,
    frame: SheetFrame = SheetFrame.Full,
    /** 一个抽屉里有几页时，现在是哪一页：换了页从头看起，不停在上一页滚到的地方。 */
    page: Any? = null,
    /** 标题右边、「完成」左边的小按钮。 */
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val reduceMotion = LocalGlassReduceMotion.current
    val enter = remember { Animatable(if (reduceMotion) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (!reduceMotion) enter.animateTo(1f, tween(240, easing = FastOutSlowInEasing))
    }
    var dragPx by remember { mutableFloatStateOf(0f) }
    var sheetHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current.density
    val dragState = rememberDraggableState { delta -> dragPx = WhaleDialogPolicy.clampDrag(dragPx, delta) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
        val maxSheetHeight = maxHeight * WhaleDialogPolicy.SHEET_MAX_HEIGHT_FRACTION
        Column(Modifier.fillMaxSize()) {
            Box(
                Modifier.weight(1f).fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClickLabel = "关闭$title",
                        onClick = onDismiss,
                    ),
            )
            val corner = GlassPalette.cardRadius().dp
            val shape = RoundedCornerShape(topStart = corner, topEnd = corner)
            Column(
                Modifier.align(Alignment.CenterHorizontally).widthIn(max = frame.widest).fillMaxWidth()
                    .heightIn(max = maxSheetHeight)
                    .onSizeChanged { sheetHeightPx = it.height }
                    .graphicsLayer {
                        translationY = (1f - enter.value) * 80.dp.toPx() + dragPx
                        fadeTo(0.4f + 0.6f * enter.value)
                    }
                    .clip(shape)
                    .background(if (grouped) GlassPalette.sheetGroupedSurface() else GlassPalette.sheetSurface())
                    .border(1.dp, GlassPalette.sheetRim(), shape)
                    .semantics { paneTitle = title }
                    .navigationBarsPadding()
                    .padding(start = frame.padding, end = frame.padding, bottom = maxOf(14.dp, frame.padding)),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(
                    Modifier.fillMaxWidth().draggable(
                        state = dragState,
                        orientation = Orientation.Vertical,
                        onDragStopped = { velocity ->
                            if (WhaleDialogPolicy.shouldDismissSheet(dragPx, sheetHeightPx.toFloat(), velocity, density)) {
                                onDismiss()
                            } else {
                                animate(dragPx, 0f, velocity, spring(dampingRatio = 0.9f, stiffness = 600f)) { value, _ -> dragPx = value }
                            }
                        },
                    ),
                ) {
                    Box(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(width = 40.dp, height = 4.dp).clip(GlassPalette.PillShape).background(GlassPalette.sheetHandle()))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        mark?.let {
                            WhaleGlyphIcon(it, tint = GlassPalette.Ink, size = 20.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                title,
                                Modifier.semantics { heading() },
                                color = GlassPalette.Ink,
                                fontSize = WhaleType.Headline,
                                fontWeight = FontWeight(700),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            subtitle?.let { Text(it, color = GlassPalette.Ink3, fontSize = WhaleType.Caption, maxLines = subtitleLines, overflow = TextOverflow.Ellipsis) }
                        }
                        actions()
                        WhaleButton(doneLabel, onDismiss, tier = WhaleButtonTier.SMALL, style = WhaleButtonStyle.PLAIN)
                    }
                }
                if (scrollable) {
                    Column(
                        Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(key(page) { rememberScrollState() }),
                        verticalArrangement = Arrangement.spacedBy(if (grouped) 10.dp else 8.dp),
                    ) { content() }
                } else {
                    content()
                }
            }
        }
        }
    }
}
