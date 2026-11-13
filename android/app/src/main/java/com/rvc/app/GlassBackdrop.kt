package com.rvc.app

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize

/**
 * Frost 材质的共享背景图层。
 *
 * 网页参考使用 backdrop-filter；普通 Compose alpha 只能“透出背景”，不会把
 * 背景柔化，因此卡片很容易像白色半透明按钮。这里先将背景场景录入一张图层，
 * 再仅创建一次模糊后的图层；每张 frost 卡按照自身在根坐标的位置裁取该图层。
 */
@Stable
class GlassBackdrop(val source: GraphicsLayer, val blurred: GraphicsLayer) {
    val supported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
}

val LocalGlassBackdrop = staticCompositionLocalOf<GlassBackdrop?> { null }

@Composable
fun rememberGlassBackdrop(): GlassBackdrop {
    val source = rememberGraphicsLayer()
    val blurred = rememberGraphicsLayer()
    return remember(source, blurred) { GlassBackdrop(source, blurred) }
}

fun Modifier.recordGlassBackdrop(backdrop: GlassBackdrop, blur: Dp = 20.dp): Modifier =
    drawWithContent {
        val targetSize = IntSize(size.width.toInt(), size.height.toInt())
        backdrop.source.record(this, layoutDirection, targetSize) { this@drawWithContent.drawContent() }
        if (backdrop.supported) {
            val radius = blur.toPx()
            backdrop.blurred.renderEffect = BlurEffect(radius, radius, TileMode.Clamp)
            backdrop.blurred.colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(1.8f) })
            backdrop.blurred.record(this, layoutDirection, targetSize) { drawLayer(backdrop.source) }
        }
        drawLayer(backdrop.source)
    }

private fun Path.addOutline(outline: Outline) {
    when (outline) {
        is Outline.Rectangle -> addRect(outline.rect)
        is Outline.Rounded -> addRoundRect(outline.roundRect)
        is Outline.Generic -> addPath(outline.path)
    }
}

private fun DrawScope.drawOutlineStroke(outline: Outline, color: Color, stroke: Stroke) {
    when (outline) {
        is Outline.Rectangle -> drawRect(color, outline.rect.topLeft, outline.rect.size, style = stroke)
        is Outline.Rounded -> {
            val r = outline.roundRect
            drawRoundRect(
                color = color,
                topLeft = Offset(r.left, r.top),
                size = androidx.compose.ui.geometry.Size(r.width, r.height),
                cornerRadius = r.topLeftCornerRadius,
                style = stroke,
            )
        }
        is Outline.Generic -> drawPath(outline.path, color, style = stroke)
    }
}

/** 在 frost 表面下绘制正确位置的已模糊背景，并加网页对应的烟熏/高光层。 */
@Composable
fun Modifier.frostBackdrop(shape: Shape): Modifier {
    val backdrop = LocalGlassBackdrop.current
    var origin = remember { Offset.Zero }
    return onGloballyPositioned { origin = it.positionInRoot() }
        .drawBehind {
            val outline = shape.createOutline(size, layoutDirection, this)
            val path = Path().apply { addOutline(outline) }
            clipPath(path) {
                if (backdrop?.supported == true) {
                    translate(-origin.x, -origin.y) { drawLayer(backdrop.blurred) }
                } else {
                    drawRect(GlassPalette.Surface.copy(alpha = .72f))
                }
                // 深色 frost 的网页烟熏底；浅色为透明，只保留自然背景和高光。
                if (GlassPalette.themeMode == "dark") drawRect(GlassPalette.FrostSmoke)
            }
            drawOutlineStroke(outline, GlassPalette.cardBorder, Stroke(1.dp.toPx()))
        }
}
