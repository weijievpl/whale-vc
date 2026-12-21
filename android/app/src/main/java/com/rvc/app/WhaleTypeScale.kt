/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rvc.app.ui.design.WhaleTokens

/** 【第四波 8a】字号 7 级的 Compose 取值（数值唯一来源：[WhaleTokens.Type]）。 */
internal object WhaleType {
    val Display: TextUnit = WhaleTokens.Type.display.sp
    val Title: TextUnit = WhaleTokens.Type.title.sp
    val Headline: TextUnit = WhaleTokens.Type.headline.sp
    val Body: TextUnit = WhaleTokens.Type.body.sp
    val Callout: TextUnit = WhaleTokens.Type.callout.sp
    val Caption: TextUnit = WhaleTokens.Type.caption.sp
    val Micro: TextUnit = WhaleTokens.Type.micro.sp

    /**
     * 【T-111】等宽数字样式，传给 Text 的 style。只启用 tnum，字号 / 颜色 / 字重仍由各处显式给出；
     * 页面不再为了数字对齐整段换成等宽字体（中文会回退成另一套字形，像终端输出）。
     */
    val Tabular: TextStyle = TextStyle(fontFeatureSettings = WhaleTokens.Type.tabularFigures)
}

/** 【第四波 8a】圆角 4 级的 Compose 形状（数值唯一来源：[WhaleTokens.Radius]）。 */
internal object WhaleRadius {
    val Small: Shape = RoundedCornerShape(WhaleTokens.Radius.small.dp)
    val Medium: Shape = RoundedCornerShape(WhaleTokens.Radius.medium.dp)
    val Large: Shape = RoundedCornerShape(WhaleTokens.Radius.large.dp)
    val Pill: Shape = RoundedCornerShape(percent = 50)
}
