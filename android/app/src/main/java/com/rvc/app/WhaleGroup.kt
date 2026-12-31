/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.rememberWhaleHaptics
import top.yukonga.miuix.kmp.basic.Text

/**
 * 【去 AI 味 G1】分组底面：一组只有这一层。浅色不描边、只靠底色分层；深色留极弱描边。
 * 【T-163】液态玻璃是一层轻磨砂，深浅色都有顶上那线亮边。
 * 【T-121】旗舰档再加一圈内缘高光；每一段都按值相等，卡片重组时这层底不会跟着重画。
 */
internal fun Modifier.whaleGroupSurface(): Modifier {
    // 【T-111】圆角跟随皮肤（液态玻璃 / 哑光 20、工程 12），与总线卡片、弹窗同一个来源。
    val shape = RoundedCornerShape(GlassPalette.cardRadius().dp)
    if (GlassPalette.layeredGlass()) return frostPane(shape)
    val rim = GlassPalette.groupRim()
    return this.clip(shape)
        .background(GlassPalette.groupSurfaceBrush(), shape)
        .then(if (rim.alpha > 0f) Modifier.border(0.8.dp, rim, shape) else Modifier)
        .materialEdge(shape)
}

/**
 * 【去 AI 味 G1】iOS 风格分组：可选组标题（700）+ 唯一一层底面 + 可选组底说明（footer）。
 * 组内只放 [WhaleRow] / [WhaleSwitchRow] / [WhaleGroupBlock]，不再嵌套卡片或灰框。
 */
@Composable
internal fun WhaleGroup(
    modifier: Modifier = Modifier,
    header: String? = null,
    footer: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WhaleGroupPolicy.GROUP_SPACING_DP.dp)) {
        header?.let {
            Text(
                it,
                Modifier.padding(start = 4.dp).semantics { heading() },
                fontSize = WhaleType.Callout,
                color = GlassPalette.pageInk2(),
                fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
            )
        }
        Column(Modifier.fillMaxWidth().whaleGroupSurface(), content = content)
        footer?.let {
            Text(it, Modifier.padding(horizontal = 4.dp), fontSize = WhaleType.Caption, color = GlassPalette.groupFooterInk())
        }
    }
}

/**
 * 【T-120】直接写在页面上的小节标题，右侧一个「去看全部」的动作：标题与 [WhaleGroup] 的组标题同一套，
 * 动作占 40dp、热区由 Compose 补到 48dp，带矢量箭头；全部内容在抽屉里打开，不在页面原地撑开一长墙。
 */
@Composable
internal fun WhaleActionHeader(title: String, action: String, onAction: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            title,
            Modifier.weight(1f).semantics { heading() },
            fontSize = WhaleType.Callout,
            color = GlassPalette.pageInk2(),
            fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
        )
        Row(
            Modifier.heightIn(min = WhaleDialogPolicy.SLOT_DP.dp).clip(WhaleRadius.Medium)
                .clickable(role = Role.Button, onClickLabel = "打开$title", onClick = onAction)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(action, fontSize = WhaleType.Callout, color = GlassPalette.onPage(GlassPalette.PrimaryInk), fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG))
            WhaleGlyphIcon(WhaleGlyph.FORWARD, tint = GlassPalette.onPage(GlassPalette.PrimaryInk), size = 14.dp)
        }
    }
}

/** 行间发丝线：两端都与行内边距对齐，左边齐着文字、右边齐着开关和数值。 */
@Composable
internal fun WhaleRowDivider() {
    WhaleHairline(Modifier.padding(horizontal = WhaleGroupPolicy.DIVIDER_INSET_DP.dp))
}

/** 【T-111】全站唯一一种分隔线：粗细与颜色只在这里定，卡片内整宽、行间由调用方给缩进。 */
@Composable
internal fun WhaleHairline(modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxWidth()
            .height(WhaleGroupPolicy.DIVIDER_THICKNESS_DP.dp)
            .background(GlassPalette.rowDivider()),
    )
}

/**
 * 【去 AI 味 G1】信息 / 跳转行：标题 400、值用正文黑 400；可点的行一律带尾部矢量箭头与按钮语义，
 * 纯信息行没有箭头、不可点。note 只写会变化的状态或后果。[expanded] 非空时这一行就地展开内容，箭头随之朝下。
 */
@Composable
internal fun WhaleRow(
    title: String,
    modifier: Modifier = Modifier,
    value: String? = null,
    note: String? = null,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    last: Boolean = false,
    expanded: Boolean? = null,
) {
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
                .then(if (expanded != null) Modifier.semantics { stateDescription = if (expanded) "已展开" else "已收起" } else Modifier)
                .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClickLabel = onClickLabel, onClick = onClick) else Modifier)
                .padding(horizontal = WhaleGroupPolicy.ROW_PADDING_H_DP.dp, vertical = WhaleGroupPolicy.ROW_PADDING_V_DP.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR))
                note?.let { Text(it, fontSize = WhaleType.Caption, color = GlassPalette.Ink2, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            }
            value?.let {
                Spacer(Modifier.width(10.dp))
                Text(
                    it,
                    fontSize = WhaleType.Body,
                    color = GlassPalette.rowValueInk(),
                    fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR),
                    style = WhaleType.Tabular,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onClick != null) {
                Spacer(Modifier.width(8.dp))
                if (expanded == true) WhaleGlyphIcon(WhaleGlyph.EXPAND, tint = GlassPalette.Ink3, size = 14.dp)
                else WhaleGlyphIcon(WhaleGlyph.FORWARD, tint = GlassPalette.Ink3, size = 14.dp)
            }
        }
        if (!last) WhaleRowDivider()
    }
}

/**
 * 【去 AI 味 G1】开关行：整行是读屏唯一的开关（Role.Switch），右侧 GlassSwitch 对读屏隐藏，避免重复朗读。
 */
@Composable
internal fun WhaleSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    note: String? = null,
    enabled: Boolean = true,
    last: Boolean = false,
) {
    val haptics = rememberWhaleHaptics()
    val press = remember { MutableInteractionSource() }
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
                .toggleable(value = checked, interactionSource = press, indication = LocalIndication.current, enabled = enabled, role = Role.Switch) { on ->
                    haptics.toggled(on)
                    onCheckedChange(on)
                }
                .padding(horizontal = WhaleGroupPolicy.ROW_PADDING_H_DP.dp, vertical = WhaleGroupPolicy.ROW_PADDING_V_DP.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    title,
                    fontSize = WhaleType.Body,
                    color = if (enabled) GlassPalette.Ink else GlassPalette.Ink3,
                    fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR),
                )
                note?.let { Text(it, fontSize = WhaleType.Caption, color = GlassPalette.Ink2, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            }
            Spacer(Modifier.width(10.dp))
            Box(Modifier.clearAndSetSemantics { }) {
                GlassSwitch(on = checked, enabled = enabled, press = press, onChange = null)
            }
        }
        if (!last) WhaleRowDivider()
    }
}

/** 【去 AI 味 G1】组内自定义内容块（分段选择、滑杆等）：统一内边距 + 行间发丝线，不再自带卡片。 */
@Composable
internal fun WhaleGroupBlock(
    modifier: Modifier = Modifier,
    last: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = WhaleGroupPolicy.ROW_PADDING_H_DP.dp, vertical = WhaleGroupPolicy.ROW_PADDING_V_DP.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
        if (!last) WhaleRowDivider()
    }
}
