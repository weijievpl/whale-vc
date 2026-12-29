/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** 一段圆弧拆成的折线。角度按屏幕方向：0° 朝右，90° 朝下，270° 朝上。 */
private fun arc(cx: Float, cy: Float, radius: Float, from: Int, to: Int, steps: Int = 12): FloatArray =
    FloatArray((steps + 1) * 2) { i ->
        val angle = (from + (to - from) * (i / 2) / steps.toDouble()) * PI / 180.0
        if (i % 2 == 0) (cx + radius * cos(angle)).toFloat() else (cy + radius * sin(angle)).toFloat()
    }

/**
 * 【第四波 8a】轻量矢量图标：24×24 视口里的折线与圆（纯数据，可单测），替代 ⌕ ✓ ⋯ ▶ ■ ＋ 〰 × ‹ › ⌄ 等
 * 会随 ROM 字体变形、甚至被渲染成彩色 emoji 的 Unicode 字符。
 *
 * - lines：每项是一条折线 [x0, y0, x1, y1, …]；filled = true 时闭合并填充。
 * - circles：每项是 [cx, cy, r]；filled 决定填充还是描边。
 */
enum class WhaleGlyph(
    val replaces: String,
    val lines: List<FloatArray>,
    val circles: List<FloatArray> = emptyList(),
    val filled: Boolean = false,
) {
    SEARCH("⌕", listOf(floatArrayOf(15.4f, 15.4f, 20.5f, 20.5f)), listOf(floatArrayOf(10.5f, 10.5f, 6.5f))),
    CHECK("✓", listOf(floatArrayOf(5f, 12.5f, 10f, 17.5f, 19f, 7f))),
    MORE("⋯", emptyList(), listOf(floatArrayOf(5.5f, 12f, 1.9f), floatArrayOf(12f, 12f, 1.9f), floatArrayOf(18.5f, 12f, 1.9f)), filled = true),
    PLAY("▶", listOf(floatArrayOf(8f, 5.5f, 19f, 12f, 8f, 18.5f)), filled = true),
    STOP("■", listOf(floatArrayOf(7f, 7f, 17f, 7f, 17f, 17f, 7f, 17f)), filled = true),
    PAUSE("⏸", listOf(floatArrayOf(8f, 6.5f, 9.5f, 6.5f, 9.5f, 17.5f, 8f, 17.5f), floatArrayOf(14.5f, 6.5f, 16f, 6.5f, 16f, 17.5f, 14.5f, 17.5f)), filled = true),
    PREVIOUS("⏮", listOf(floatArrayOf(18f, 6.5f, 9.5f, 12f, 18f, 17.5f), floatArrayOf(5.8f, 6.5f, 6.4f, 6.5f, 6.4f, 17.5f, 5.8f, 17.5f)), filled = true),
    NEXT("⏭", listOf(floatArrayOf(6f, 6.5f, 14.5f, 12f, 6f, 17.5f), floatArrayOf(17.6f, 6.5f, 18.2f, 6.5f, 18.2f, 17.5f, 17.6f, 17.5f)), filled = true),
    MUSIC("♫", listOf(floatArrayOf(9f, 17f, 9f, 6.5f, 18.5f, 4.5f, 18.5f, 15f)), listOf(floatArrayOf(6.7f, 17f, 2.3f), floatArrayOf(16.2f, 15f, 2.3f))),
    PLUS("＋", listOf(floatArrayOf(12f, 5f, 12f, 19f), floatArrayOf(5f, 12f, 19f, 12f))),
    WAVE("〰", listOf(floatArrayOf(3f, 12f, 6f, 8.5f, 9f, 15.5f, 12f, 6f, 15f, 18f, 18f, 8.5f, 21f, 12f))),
    CLOSE("×", listOf(floatArrayOf(6.5f, 6.5f, 17.5f, 17.5f), floatArrayOf(17.5f, 6.5f, 6.5f, 17.5f))),
    BACK("‹", listOf(floatArrayOf(14.5f, 5.5f, 8f, 12f, 14.5f, 18.5f))),
    FORWARD("›", listOf(floatArrayOf(9.5f, 5.5f, 16f, 12f, 9.5f, 18.5f))),
    EXPAND("⌄", listOf(floatArrayOf(5.5f, 9f, 12f, 15.5f, 18.5f, 9f))),
    COLLAPSE("⌃", listOf(floatArrayOf(5.5f, 15f, 12f, 8.5f, 18.5f, 15f))),
    STAR("☆", listOf(floatArrayOf(12.0f, 3.4f, 14.5f, 9.2f, 20.7f, 9.8f, 16.0f, 13.9f, 17.4f, 20.0f, 12.0f, 16.8f, 6.6f, 20.0f, 8.0f, 13.9f, 3.3f, 9.8f, 9.5f, 9.2f, 12.0f, 3.4f))),
    STARRED("★", listOf(floatArrayOf(12.0f, 3.4f, 14.5f, 9.2f, 20.7f, 9.8f, 16.0f, 13.9f, 17.4f, 20.0f, 12.0f, 16.8f, 6.6f, 20.0f, 8.0f, 13.9f, 3.3f, 9.8f, 9.5f, 9.2f, 12.0f, 3.4f)), filled = true),
    FILL_IN("↖", listOf(floatArrayOf(17f, 17f, 7f, 7f), floatArrayOf(7f, 15.5f, 7f, 7f, 15.5f, 7f))),
    PERSON("👤", listOf(arc(12f, 20.5f, 7f, 205, 335)), listOf(floatArrayOf(12f, 8f, 3.8f))),
    BOOK("📖", listOf(floatArrayOf(12f, 7f, 5f, 5f, 5f, 17.5f, 12f, 19.5f, 19f, 17.5f, 19f, 5f, 12f, 7f, 12f, 19.5f))),
    CLOCK("🕘", listOf(floatArrayOf(12f, 7f, 12f, 12f, 15.5f, 14f)), listOf(floatArrayOf(12f, 12f, 8.5f))),
    ALERT("⚠", listOf(floatArrayOf(12f, 4.5f, 12f, 14f)), listOf(floatArrayOf(12f, 19f, 1.1f))),
    MIC(
        "🎤",
        listOf(
            arc(12f, 6.4f, 3.1f, 180, 360) + arc(12f, 10.6f, 3.1f, 0, 180) + floatArrayOf(8.9f, 6.4f),
            arc(12f, 10.6f, 6.4f, 0, 180),
            floatArrayOf(12f, 17f, 12f, 20.6f),
            floatArrayOf(8.8f, 20.6f, 15.2f, 20.6f),
        ),
    ),
    HEADPHONES(
        "🎧",
        listOf(
            arc(12f, 12.6f, 8.2f, 180, 360),
            floatArrayOf(3.8f, 12.6f, 7.4f, 13.4f, 7.4f, 19.4f, 5.2f, 19.4f, 3.8f, 17.6f, 3.8f, 12.6f),
            floatArrayOf(20.2f, 12.6f, 16.6f, 13.4f, 16.6f, 19.4f, 18.8f, 19.4f, 20.2f, 17.6f, 20.2f, 12.6f),
        ),
    ),
    ;

    companion object {
        const val VIEWPORT = 24f
        const val STROKE = 2.2f
    }
}

/**
 * 画一个 [WhaleGlyph]。路径在 drawWithCache 里按尺寸缓存，颜色只在绘制阶段使用；
 * 有 contentDescription 时按图片朗读，否则对读屏隐藏（由外层控件的文字 / 动作说明负责）。
 */
@Composable
fun WhaleGlyphIcon(
    glyph: WhaleGlyph,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp,
    contentDescription: String? = null,
) {
    val label = contentDescription
    Spacer(
        modifier
            .size(size)
            .then(
                if (label != null) {
                    Modifier.semantics {
                        this.contentDescription = label
                        role = Role.Image
                    }
                } else {
                    Modifier.clearAndSetSemantics { }
                },
            )
            .drawWithCache {
                val k = this.size.minDimension / WhaleGlyph.VIEWPORT
                val paths = glyph.lines.map { pts ->
                    Path().apply {
                        moveTo(pts[0] * k, pts[1] * k)
                        var i = 2
                        while (i + 1 < pts.size) {
                            lineTo(pts[i] * k, pts[i + 1] * k)
                            i += 2
                        }
                        if (glyph.filled) close()
                    }
                }
                val stroke = Stroke(width = WhaleGlyph.STROKE * k, cap = StrokeCap.Round, join = StrokeJoin.Round)
                onDrawBehind {
                    paths.forEach { path ->
                        if (glyph.filled) drawPath(path, tint, style = Fill)
                        drawPath(path, tint, style = stroke)
                    }
                    glyph.circles.forEach { c ->
                        drawCircle(tint, radius = c[2] * k, center = Offset(c[0] * k, c[1] * k), style = if (glyph.filled) Fill else stroke)
                    }
                }
            },
    )
}
