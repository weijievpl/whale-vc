/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Text

/**
 * 【T-111】仪表读数：数值在上（正文字号、等宽数字），名称在下（角标字号）。
 * 几个读数等分一行时，每格宽度固定，数值跳动只在自己的格子里变，不推动旁边的读数。
 */
@Composable
internal fun WhaleMetric(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = GlassPalette.Ink,
    spoken: String = "$label $value",
) {
    // 读屏按「名称 数值」一句话念，不拆成两个焦点、也不先念数值。
    Column(modifier.clearAndSetSemantics { contentDescription = spoken }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            value,
            fontSize = WhaleType.Body,
            color = valueColor,
            fontWeight = FontWeight(600),
            style = WhaleType.Tabular,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(label, fontSize = WhaleType.Micro, color = GlassPalette.Ink3, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * 【T-111】滑杆标题行：名称在左、当前值靠右对齐（等宽数字）。
 * 值不再夹在说明文字中间，拖动时眼睛只需要看右边同一个位置；[note] 只写取值的含义。
 */
@Composable
internal fun WhaleParamLine(label: String, value: String, modifier: Modifier = Modifier, note: String? = null) {
    Row(
        modifier.fillMaxWidth().semantics(mergeDescendants = true) { },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, fontSize = WhaleType.Body, color = GlassPalette.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            note?.let { Text(it, fontSize = WhaleType.Micro, color = GlassPalette.Ink3, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        Text(
            value,
            fontSize = WhaleType.Callout,
            color = GlassPalette.Ink,
            fontWeight = FontWeight(600),
            style = WhaleType.Tabular,
            maxLines = 1,
        )
    }
}
