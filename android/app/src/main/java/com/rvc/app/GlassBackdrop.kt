package com.rvc.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
    val hero = frostLevel == FrostLevel.Hero
    val control = frostLevel == FrostLevel.Control
    // V2-safe glass: no coordinate state, no RenderEffect and no background redraw.
    val fillTop = if (light) Color.White.copy(alpha = if (hero) .62f else if (control) .52f else .56f) else Color.White.copy(alpha = if (hero) .15f else .11f)
    val fillBottom = if (light) Color.White.copy(alpha = if (hero) .44f else if (control) .35f else .40f) else Color.White.copy(alpha = if (hero) .07f else .045f)
    val shadowTint = if (light) GlassPalette.Primary.copy(alpha = if (hero) .15f else .10f) else Color.Black.copy(alpha = .32f)
    val elevation = when (frostLevel) { FrostLevel.Control -> 0.dp; FrostLevel.Card -> 8.dp; FrostLevel.Hero -> 10.dp }
    return this
        .debugBounds("glass-card", BuildConfig.DEBUG)
        .then(if (elevation > 0.dp) Modifier.shadow(elevation, shape, ambientColor = shadowTint, spotColor = shadowTint) else Modifier)
        .clip(shape)
        .drawBehind {
            // V2 items 3–6: translucent fill, diagonal sheen, deterministic noise, inner glow and two-tone rim.
            drawRect(Brush.verticalGradient(listOf(fillTop, fillBottom)))
            drawRect(Brush.linearGradient(listOf(Color.Transparent, Color.White.copy(alpha = if (light) .13f else .08f), Color.Transparent), Offset.Zero, Offset(size.width, size.height)))
            val step = 12.dp.toPx()
            var row = 0; var y = step / 2
            while (y < size.height) { var x = if (row % 2 == 0) step / 2 else step
                var col = 0
                while (x < size.width) { if ((row * 17 + col * 11) % 23 == 0) drawCircle(Color.White.copy(alpha = if (light) .022f else .03f), .4.dp.toPx(), Offset(x,y)); x += step; col++ }
                y += step; row++
            }
            val radius = when (frostLevel) { FrostLevel.Hero -> 28.dp.toPx(); FrostLevel.Control -> 16.dp.toPx(); FrostLevel.Card -> 22.dp.toPx() }
            drawRoundRect(Color.White.copy(alpha = if (light) .09f else .055f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(radius), style = Stroke(7.dp.toPx()))
            drawRoundRect(Brush.linearGradient(listOf(Color.White.copy(alpha = if (light) .88f else .30f), Color.Transparent, rimColor.copy(alpha = if (light) .34f else .14f)), Offset.Zero, Offset(size.width,size.height)), cornerRadius = androidx.compose.ui.geometry.CornerRadius(radius), style = Stroke(1.25.dp.toPx()))
            drawLine(Color.White.copy(alpha = if (light) .58f else .22f), Offset(14.dp.toPx(), .5.dp.toPx()), Offset(size.width - 14.dp.toPx(), .5.dp.toPx()), 1.dp.toPx())
        }
}

/** Frost 小块：统一经玻璃根节点绘制，不叠实色 Surface。 */
@Composable
fun Modifier.glassSmall(shape: Shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp), selected: Boolean = false): Modifier =
    frostBackdrop(shape, frostLevel = FrostLevel.Control)
        .drawBehind {
            if (selected) drawRoundRect(GlassPalette.selectedGlassFill(), cornerRadius = androidx.compose.ui.geometry.CornerRadius(16.dp.toPx()))
        }
        .then(if (selected) Modifier.border(1.dp, GlassPalette.selectedGlassRim(), shape) else Modifier)

/** 固定珊瑚主操作面：不透明渐变、高光与轻染色外光，禁用态由调用方 alpha 处理。 */
fun Modifier.primaryCoralSurface(shape: Shape): Modifier =
    shadow(8.dp, shape, ambientColor = GlassPalette.Primary.copy(alpha = .22f), spotColor = GlassPalette.Primary.copy(alpha = .20f))
        .clip(shape)
        .background(Brush.verticalGradient(listOf(GlassPalette.Primary.copy(alpha = .94f), GlassPalette.Primary)))
        .drawBehind {
            drawRect(Brush.verticalGradient(listOf(Color.White.copy(alpha = .22f), Color.Transparent), endY = size.height * .52f))
            drawLine(Color.White.copy(alpha = .45f), Offset(12.dp.toPx(), .5.dp.toPx()), Offset(size.width - 12.dp.toPx(), .5.dp.toPx()), 1.dp.toPx())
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
