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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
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
    // V3 layers: Hero / Card / Inset / Bar. Keep the API FrostLevel so callers remain
    // geometry-only; no coordinate state, RenderEffect, or backdrop redraw is involved.
    val level = when (frostLevel) {
        FrostLevel.Hero -> GlassLevel.Hero
        FrostLevel.Control -> GlassLevel.Inset
        FrostLevel.Card -> GlassLevel.Card
        FrostLevel.Bar -> GlassLevel.Bar
    }
    val fillTop = if (light) Color.White.copy(alpha = level.fillTop) else Color.White.copy(alpha = level.fillTop * .16f)
    val fillBottom = if (light) Color.White.copy(alpha = level.fillBottom) else Color.White.copy(alpha = level.fillBottom * .16f)
    val shadowTint = GlassPalette.shadowIndigo().copy(alpha = if (level == GlassLevel.Hero) .10f else .08f)
    val elevation = when (level) { GlassLevel.Hero -> 6.dp; GlassLevel.Card -> 4.dp; GlassLevel.Bar -> 4.dp; else -> 0.dp }
    return this
        .debugBounds("glass-card", BuildConfig.DEBUG)
        .then(if (elevation > 0.dp) Modifier.shadow(elevation, shape, ambientColor = shadowTint, spotColor = shadowTint) else Modifier)
        .clip(shape)
        .drawBehind {
            val radius = level.radius.toPx()
            if (level == GlassLevel.Inset) {
                // Inset is deliberately dark and quiet: no white card, no plastic bevel.
                drawRect(if (light) GlassPalette.glassInsetShade() else Color.White.copy(alpha = .035f))
                drawRect(Brush.verticalGradient(listOf(GlassPalette.glassInsetTopShade(), Color.Transparent), endY = 7.dp.toPx()))
                drawLine(Color.White.copy(alpha = if (light) .48f else .16f), Offset.Zero, Offset(size.width, 0f), 1.dp.toPx())
            } else {
                drawRect(Brush.verticalGradient(listOf(fillTop, fillBottom)))
                // diagonal highlight, sparse deterministic noise, then directional (not uniform) edge light
                drawRect(Brush.linearGradient(listOf(Color.Transparent, Color.White.copy(alpha = if (light) .12f else .07f), Color.Transparent), Offset.Zero, Offset(size.width, size.height)))
                val step = 12.dp.toPx(); var row = 0; var y = step / 2
                while (y < size.height) { var x = if (row % 2 == 0) step / 2 else step; var col = 0
                    while (x < size.width) { if ((row * 17 + col * 11) % 23 == 0) drawCircle(Color.White.copy(alpha = if (light) .022f else .03f), .4.dp.toPx(), Offset(x, y)); x += step; col++ }; y += step; row++ }
                drawRect(Brush.verticalGradient(listOf(Color.White.copy(alpha = if (light) .16f else .08f), Color.Transparent), endY = 7.dp.toPx()), size = androidx.compose.ui.geometry.Size(size.width, 7.dp.toPx()))
                drawRect(Brush.horizontalGradient(listOf(Color.White.copy(alpha = if (light) .10f else .06f), Color.Transparent), endX = 6.dp.toPx()), size = androidx.compose.ui.geometry.Size(6.dp.toPx(), size.height))
                drawRoundRect(Brush.linearGradient(listOf(Color.White.copy(alpha = if (light) .88f else .30f), Color.Transparent, rimColor.copy(alpha = if (light) .34f else .14f)), Offset.Zero, Offset(size.width, size.height)), cornerRadius = androidx.compose.ui.geometry.CornerRadius(radius), style = Stroke(1.25.dp.toPx()))
            }
        }
}

/** V3 Inset / selected surface. Selection is white 55% + a precise coral 1.5dp rim. */
@Composable
fun Modifier.glassSmall(shape: Shape = GlassPalette.PillShape, selected: Boolean = false): Modifier =
    frostBackdrop(shape, frostLevel = FrostLevel.Control)
        .then(if (selected) Modifier.glassSelected(shape) else Modifier)

fun Modifier.glassSelected(shape: Shape): Modifier =
    background(GlassPalette.selectedGlassFill(), shape)
        .border(1.5.dp, GlassPalette.selectedGlassRim(), shape)

/** 固定珊瑚主操作面：不透明渐变、高光与轻染色外光，禁用态由调用方 alpha 处理。 */
fun Modifier.primaryCoralSurface(shape: Shape): Modifier =
    shadow(6.dp, shape, ambientColor = GlassPalette.Primary.copy(alpha = .12f), spotColor = GlassPalette.Primary.copy(alpha = .10f))
        .clip(shape)
        .background(Brush.verticalGradient(listOf(GlassPalette.Primary.copy(alpha = .94f), GlassPalette.Primary)))
        .drawBehind {
            drawRect(Brush.verticalGradient(listOf(Color.White.copy(alpha = .22f), Color.Transparent), endY = size.height * .52f))
            drawLine(Color.White.copy(alpha = .45f), Offset(12.dp.toPx(), .5.dp.toPx()), Offset(size.width - 12.dp.toPx(), .5.dp.toPx()), 1.dp.toPx())
        }


/** The page viewport fades out before the fixed bar; content never reaches tab labels. */
fun Modifier.fadeBottomEdge(height: Dp = 40.dp): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            drawRect(
                brush = Brush.verticalGradient(
                    listOf(Color.Black, Color.Transparent),
                    startY = (size.height - height.toPx()).coerceAtLeast(0f),
                    endY = size.height,
                ),
                blendMode = BlendMode.DstIn,
            )
        }

/** Top fade preserves a readable status-bar transition while the list scrolls. */
fun Modifier.fadeTopEdge(height: Dp = 24.dp): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            drawRect(
                brush = Brush.verticalGradient(listOf(Color.Transparent, Color.Black), 0f, height.toPx()),
                blendMode = BlendMode.DstIn,
            )
        }

/** Cover typography never inherits the ordinary light-theme ink. */
val CoverTextPrimary: Color = Color.White
val CoverTextSecondary: Color = Color.White.copy(alpha = .82f)
val CoverScrim: Brush get() = Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .55f)))


/** Debug-only safe prototype switch. The actual card image remains static until explicitly enabled. */
object FrostTwinPrototype {
    private const val KEY = "frost_boot_pending"
    private const val ENABLED = "frost_twin_enabled"
    fun enabled(context: android.content.Context): Boolean = context.getSharedPreferences("rvc_prefs", 0).getBoolean(ENABLED, false) &&
        !context.getSharedPreferences("rvc_prefs", 0).getBoolean(KEY, false)
    fun toggle(context: android.content.Context) {
        val p = context.getSharedPreferences("rvc_prefs", 0)
        p.edit().putBoolean(KEY, true).putBoolean(ENABLED, !p.getBoolean(ENABLED, false)).apply()
    }
    fun markFirstFrame(context: android.content.Context) { context.getSharedPreferences("rvc_prefs", 0).edit().putBoolean(KEY, false).apply() }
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
