/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.rvc.app.GlassMotion
import com.rvc.app.GlassPalette
import com.rvc.app.LocalGlassReduceMotion
import com.rvc.app.WhaleDialogPolicy
import com.rvc.app.WhaleType
import top.yukonga.miuix.kmp.basic.Text

/** 分段控件的几何（纯 JVM，可单测）。 */
object WhaleSegmentPolicy {
    /** 每一格的高度，也是整条槽的高度；热区由 Compose 补到 48dp，见 [WhaleDialogPolicy.SLOT_DP]。 */
    const val CELL_HEIGHT_DP: Float = WhaleDialogPolicy.SLOT_DP
    /** 滑块四周留给槽的边。 */
    const val INSET_DP: Float = 3f
    const val DISABLED_ALPHA: Float = 0.38f

    fun thumbWidth(trackWidth: Float, count: Int, inset: Float): Float =
        (trackWidth / count.coerceAtLeast(1) - 2 * inset).coerceAtLeast(0f)

    /** 滑块左缘。[position] 是动画中的格序（可为小数）；从右往左排版时整体镜像。 */
    fun thumbLeft(position: Float, trackWidth: Float, count: Int, inset: Float, rtl: Boolean): Float {
        val cells = count.coerceAtLeast(1)
        val cell = trackWidth / cells
        val slot = position.coerceIn(0f, (cells - 1).toFloat())
        return (if (rtl) trackWidth - (slot + 1f) * cell else slot * cell) + inset
    }

    /**
     * 字号调大以后，一格放不下最长的那个名字：四个字以上的都从中间折成两行，不用省略号截掉。
     * [roomDp] 是一格里能写字的宽度，[charDp] 是一个字的宽度。
     */
    fun folded(labels: List<String>, roomDp: Float, charDp: Float): List<String> {
        if (labels.all { it.length * charDp <= roomDp }) return labels
        return labels.map { if (it.length < 4) it else it.substring(0, (it.length + 1) / 2) + "\n" + it.substring((it.length + 1) / 2) }
    }
}

/**
 * 【T-111】分段控件的槽与滑块。滑块位置只在绘制阶段读取：切换时不重组、不重新测量（120Hz）。
 * [selectedIndex] 不在范围内时只画槽，不假装选中了某一格。
 */
@Composable
internal fun Modifier.whaleSegmentTrack(count: Int, selectedIndex: Int): Modifier {
    val position = animateFloatAsState(
        targetValue = selectedIndex.coerceIn(0, (count - 1).coerceAtLeast(0)).toFloat(),
        animationSpec = GlassMotion.snappy(LocalGlassReduceMotion.current),
        label = "segment-thumb",
    )
    val visible = selectedIndex in 0 until count
    val thumb = GlassPalette.segmentSelectedBg()
    val rim = GlassPalette.segmentSelectedRim()
    val shadow = GlassPalette.segmentSelectedShadow()
    val hairline = with(LocalDensity.current) { 1.dp.toPx() }
    val rimLine = remember(hairline) { Stroke(hairline) }
    return this
        // 只铺底、不裁剪：里面没有会画出界的东西，裁了反而把格子补到槽外的那一圈热区切掉。
        .background(GlassPalette.segmentTrackBg(), GlassPalette.PillShape)
        .drawBehind {
            if (!visible) return@drawBehind
            val inset = WhaleSegmentPolicy.INSET_DP.dp.toPx()
            val left = WhaleSegmentPolicy.thumbLeft(position.value, size.width, count, inset, layoutDirection == LayoutDirection.Rtl)
            val thumbSize = Size(WhaleSegmentPolicy.thumbWidth(size.width, count, inset), size.height - 2 * inset)
            val corner = CornerRadius(thumbSize.height / 2f)
            // 贴着滑块下沿的一道接触阴影，代替模糊投影。
            drawRoundRect(shadow, Offset(left, inset + hairline), thumbSize, corner)
            drawRoundRect(thumb, Offset(left, inset), thumbSize, corner)
            drawRoundRect(rim, Offset(left, inset), thumbSize, corner, style = rimLine)
        }
}

/**
 * 【T-111】全站唯一的文字分段控件：槽高 40dp、滑块 34dp，选中靠明度与字重。
 * 整条是一个单选组，每一格报出自己的选中状态。[folds] = 字号调大、一行放不下时把名字折成两行，槽跟着变高。
 */
@Composable
internal fun WhaleSegmentedControl(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    role: Role = Role.Tab,
    folds: Boolean = false,
    onClickLabel: (String) -> String = { "切换到$it" },
) {
    if (!folds) return SegmentRow(labels, labels, selectedIndex, onSelect, modifier, enabled, role, onClickLabel)
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val room = maxWidth.value / labels.size.coerceAtLeast(1) - 2 * WhaleTokens.Spacing.sm
        val shown = WhaleSegmentPolicy.folded(labels, room, with(LocalDensity.current) { WhaleType.Callout.toDp().value })
        SegmentRow(labels, shown, selectedIndex, onSelect, Modifier, enabled, role, onClickLabel)
    }
}

/** [shown] 是写在格子里的样子，读屏念的动作仍用 [labels]。 */
@Composable
private fun SegmentRow(
    labels: List<String>,
    shown: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    role: Role,
    onClickLabel: (String) -> String,
) {
    val haptics = rememberWhaleHaptics()
    Row(
        modifier.fillMaxWidth().whaleSegmentTrack(labels.size, selectedIndex).selectableGroup(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        labels.forEachIndexed { index, label ->
            val active = index == selectedIndex
            val ink = GlassPalette.segmentInk(active)
            Box(
                Modifier.weight(1f)
                    .heightIn(min = WhaleSegmentPolicy.CELL_HEIGHT_DP.dp)
                    .semantics { selected = active }
                    // 滑块移动就是按下的反馈，不再叠一层涟漪。
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        enabled = enabled,
                        role = role,
                        onClickLabel = onClickLabel(label),
                    ) {
                        haptics.picked(already = active)
                        onSelect(index)
                    }
                    .padding(horizontal = WhaleTokens.Spacing.sm.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = shown[index],
                    fontSize = WhaleType.Callout,
                    color = if (enabled) ink else ink.copy(alpha = WhaleSegmentPolicy.DISABLED_ALPHA),
                    fontWeight = FontWeight(if (active) 700 else 500),
                    textAlign = TextAlign.Center,
                    maxLines = 1 + shown[index].count { it == '\n' },
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
