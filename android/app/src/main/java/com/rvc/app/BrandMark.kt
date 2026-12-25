/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.dp

/** 总线页头的鲸尾标志，配色与桌面图标同一组蓝，不随强调色变化。名字由旁边的标题说明，这里不重复朗读。 */
@Composable
internal fun WhaleTailMark(modifier: Modifier = Modifier) {
    Spacer(modifier.size(32.dp).drawWithCache {
        val unit = size.minDimension / 40f
        val fin = Path().apply {
            moveTo(unit, 9 * unit)
            cubicTo(10 * unit, 9 * unit, 17 * unit, 12 * unit, 20 * unit, 21 * unit)
            cubicTo(22 * unit, 13 * unit, 27 * unit, 7 * unit, 39 * unit, 5 * unit)
            cubicTo(38 * unit, 16 * unit, 33 * unit, 23 * unit, 25 * unit, 24 * unit)
            cubicTo(19 * unit, 25 * unit, 16 * unit, 34 * unit, 8 * unit, 34 * unit)
            cubicTo(14 * unit, 29 * unit, 15 * unit, 25.5f * unit, 14 * unit, 24 * unit)
            cubicTo(7 * unit, 23 * unit, 2 * unit, 18 * unit, unit, 9 * unit)
            close()
        }
        val crest = Path().apply {
            moveTo(20 * unit, 21 * unit)
            cubicTo(22 * unit, 13 * unit, 27 * unit, 7 * unit, 39 * unit, 5 * unit)
            cubicTo(37 * unit, 14.5f * unit, 29 * unit, 19 * unit, 20 * unit, 21 * unit)
            close()
        }
        val blue = GlassPalette.brandBlue()
        val teal = GlassPalette.brandTeal()
        onDrawBehind {
            drawPath(fin, blue)
            drawPath(crest, teal)
            drawCircle(blue, 3 * unit, Offset(17.5f * unit, 8 * unit))
            drawCircle(teal, 1.6f * unit, Offset(23.8f * unit, 3.6f * unit))
        }
    })
}
