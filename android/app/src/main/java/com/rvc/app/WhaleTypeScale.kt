/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rvc.app.ui.design.WhaleTokens

/** 【第四波 8a】字号 7 级的 Compose 取值（数值唯一来源：[WhaleTokens.Type]）。 */
internal object WhaleType {
    val Tabular = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum")
    val Reading = 22.sp
    val Control = 16.sp
    val Display: TextUnit = WhaleTokens.Type.display.sp
    val Title: TextUnit = WhaleTokens.Type.title.sp
    val Headline: TextUnit = WhaleTokens.Type.headline.sp
    val Body: TextUnit = WhaleTokens.Type.body.sp
    val Callout: TextUnit = WhaleTokens.Type.callout.sp
    val Caption: TextUnit = WhaleTokens.Type.caption.sp
    val Micro: TextUnit = WhaleTokens.Type.micro.sp
}

/** 【第四波 8a】圆角 4 级的 Compose 形状（数值唯一来源：[WhaleTokens.Radius]）。 */
internal object WhaleRadius {
    val Small: Shape = RoundedCornerShape(WhaleTokens.Radius.small.dp)
    val Medium: Shape = RoundedCornerShape(WhaleTokens.Radius.medium.dp)
    val Large: Shape = RoundedCornerShape(WhaleTokens.Radius.large.dp)
    val Pill: Shape = RoundedCornerShape(percent = 50)
}
