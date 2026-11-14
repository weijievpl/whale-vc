package com.rvc.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.io.File

/**
 * 单层 Frost 材质。
 *
 * 不再记录或裁取 RenderEffect 图层：渐变背景已经平滑，逐卡 backdrop 模糊不仅
 * 不增加可见细节，还会在部分设备的内容 padding 内生成直角色块。玻璃感由背景
 * 光斑、半透明渐变表面、内高光、细边和外侧柔影共同提供。
 */
@Composable
fun Modifier.frostBackdrop(
    shape: Shape,
    rimColor: Color = GlassPalette.cardBorder,
    frostLevel: FrostLevel = FrostLevel.Card,
): Modifier {
    val light = GlassPalette.themeMode == "light"
    val isHero = frostLevel == FrostLevel.Hero
    val isControl = frostLevel == FrostLevel.Control
    val top = when {
        isControl -> if (light) Color.White.copy(alpha = .56f) else Color.White.copy(alpha = .10f)
        light -> Color.White.copy(alpha = if (isHero) .70f else .66f)
        else -> Color.White.copy(alpha = if (isHero) .13f else .10f)
    }
    val bottom = when {
        isControl -> if (light) Color.White.copy(alpha = .46f) else Color.White.copy(alpha = .06f)
        light -> Color.White.copy(alpha = if (isHero) .54f else .58f)
        else -> Color.White.copy(alpha = if (isHero) .06f else .045f)
    }
    val borderTop = if (light) Color.White.copy(alpha = .92f) else Color.White.copy(alpha = .26f)
    val borderBottom = if (light) rimColor.copy(alpha = .34f) else Color.White.copy(alpha = .055f)
    val shadowColor = if (light) GlassPalette.OverlayBlack80.copy(alpha = .08f) else Color.Black.copy(alpha = .30f)
    val elevation = when (frostLevel) {
        FrostLevel.Control -> 0.dp
        FrostLevel.Card -> 8.dp
        FrostLevel.Hero -> 10.dp
    }
    return this
        .debugBounds("glass-card", BuildConfig.DEBUG)
        .then(if (elevation > 0.dp) Modifier.shadow(elevation, shape, ambientColor = shadowColor, spotColor = shadowColor) else Modifier)
        .clip(shape)
        .drawBehind {
            drawRect(Brush.verticalGradient(listOf(top, bottom)))
            // 左上高光只作用于根节点裁剪后的整张卡。
            drawRect(
                Brush.linearGradient(
                    listOf(Color.White.copy(alpha = if (light) .20f else .12f), Color.Transparent),
                    start = Offset.Zero,
                    end = Offset(size.width, size.height * .72f),
                ),
            )
            // 极淡、确定性颗粒：不使用位图/RenderEffect，避免额外的矩形合成层。
            val step = 11.dp.toPx()
            var y = step * .5f
            var row = 0
            while (y < size.height) {
                var x = if (row % 2 == 0) step * .5f else step
                var col = 0
                while (x < size.width) {
                    if ((row * 13 + col * 7) % 19 == 0) {
                        drawCircle(Color.White.copy(alpha = if (light) .026f else .035f), .45.dp.toPx(), Offset(x, y))
                    }
                    x += step
                    col++
                }
                y += step
                row++
            }
            // 顶部 1px 内高光。
            drawLine(
                Color.White.copy(alpha = if (light) .58f else .24f),
                Offset(14.dp.toPx(), .5.dp.toPx()),
                Offset(size.width - 14.dp.toPx(), .5.dp.toPx()),
                1.dp.toPx(),
            )
            drawRoundRect(
                Brush.linearGradient(listOf(borderTop, borderBottom), Offset.Zero, Offset(size.width, size.height)),
                style = Stroke(1.dp.toPx()),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(22.dp.toPx()),
            )
        }
}

/** 底栏前景渐隐：不裁切滚动页，仅在导航上方建立可读性过渡。 */
@Composable
fun BottomScrim(height: Dp, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .background(
                Brush.verticalGradient(
                    listOf(Color.Transparent, GlassPalette.Bg.copy(alpha = .92f)),
                ),
            ),
    )
}

/** Debug 构建的几何日志；release 不注册回调。 */
fun Modifier.debugBounds(tag: String, enabled: Boolean): Modifier =
    if (!enabled) this else onGloballyPositioned { c ->
        val r = c.boundsInRoot()
        val line = "$tag l=${r.left} t=${r.top} r=${r.right} b=${r.bottom} cx=${r.center.x} cy=${r.center.y}"
        android.util.Log.d("RvcUiBounds", line)
        runCatching {
            File("/data/user/0/com.rvc.app/files").mkdirs()
            File("/data/user/0/com.rvc.app/files/ui_bounds.txt").appendText(line + "\n")
        }
    }
