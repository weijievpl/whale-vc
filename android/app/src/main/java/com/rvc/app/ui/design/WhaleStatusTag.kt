/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rvc.app.GlassPalette
import com.rvc.app.WhaleType
import top.yukonga.miuix.kmp.basic.Text

/** 状态的语气。颜色由 [GlassPalette.toneInk] / [GlassPalette.toneSoft] 按当前皮肤给出，页面不再自己挑色。 */
enum class WhaleTone {
    /** 就绪、运行正常。 */
    OK,
    /** 进行中、等待数据。 */
    INFO,
    /** 能用但需要留意。 */
    WARN,
    /** 失败、断开。 */
    DANGER,
    /** 当前选用的方案（跟随主色）。 */
    ACCENT,
    /** 待命、未开始、可选。 */
    NEUTRAL,
}

/**
 * 【T-111】全站唯一的只读状态标签：同色柔底 + 11sp 字，无描边、无圆点，也不可点。
 * 可点的通道胶囊用 [WhaleStatusPill]；正文里顺带提到的状态直接写字，用 [GlassPalette.toneInk]。
 */
@Composable
internal fun WhaleStatusTag(text: String, tone: WhaleTone, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier
            .clip(GlassPalette.PillShape)
            .background(GlassPalette.toneSoft(tone))
            .padding(horizontal = WhaleTokens.Spacing.sm.dp, vertical = 2.dp),
        fontSize = WhaleType.Micro,
        color = GlassPalette.toneInk(tone),
        fontWeight = FontWeight(600),
        style = WhaleType.Tabular,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
