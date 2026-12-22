package com.rvc.app

import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.io.File
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.roundToInt

/** 陶土面的倒角：顶部柔光枕面、左上暖白到右下暖暗的一圈，状态变化时再叠一圈强调描边。 */
private data class ClayBevel(val radius: Dp, val pillow: Color, val light: Color, val dark: Color, val accent: Color?)

private val ClayBevelDraw: CacheDrawScope.(ClayBevel) -> DrawResult = { clay ->
    val corner = CornerRadius(clay.radius.toPx())
    val band = Size(size.width, 16.dp.toPx())
    val pillow = Brush.verticalGradient(listOf(clay.pillow, Color.Transparent), endY = band.height)
    val bevel = Brush.linearGradient(listOf(clay.light, Color.Transparent, clay.dark), Offset.Zero, Offset(size.width, size.height))
    val bevelLine = Stroke(1.4.dp.toPx())
    val accentLine = Stroke(1.25.dp.toPx())
    onDrawBehind {
        drawRect(pillow, size = band)
        drawRoundRect(brush = bevel, cornerRadius = corner, style = bevelLine)
        if (clay.accent != null) drawRoundRect(color = clay.accent, cornerRadius = corner, style = accentLine)
    }
}

/**
 * 哑光软质立体陶土表面：柔和双层落影 + 暖陶渐变 + 顶部柔光枕面 + 左上暖象牙倒角高光 + 右下暗部轮廓。
 * 【T-121】画笔与描边按值缓存，重组和重绘都不再新建；纯平档只剩一层实色加一圈细线。
 */
fun Modifier.claySculptedSurface(
    shape: Shape,
    radiusDp: Dp = GlassPalette.RBig.dp,
    elevation: Dp = 8.dp,
    accentRim: Color? = null,
): Modifier {
    if (GlassPalette.flatMaterial()) return flatPanel(shape, accentRim ?: GlassPalette.LineStrong)
    val light = GlassPalette.themeMode == "light"
    val bevelTop = GlassPalette.clayBevelTop()
    val shadowCol = if (light) GlassPalette.ClayShadow.copy(alpha = .40f) else Color.Black.copy(alpha = .58f)
    return this
        .materialShadow(elevation, shape, shadowCol)
        .clip(shape)
        .background(Brush.verticalGradient(GlassPalette.claySurfaceColors()))
        .drawCached(
            ClayBevel(radiusDp, bevelTop.copy(alpha = if (light) .52f else .16f), bevelTop, GlassPalette.clayBevelBottom(), accentRim),
            ClayBevelDraw,
        )
}

/** 工程面板的细节：顶高光线、外框，主机面板再加一根居中刻度条（[scale] 非空时）和两侧微刻。 */
private data class EngPanel(val radius: Dp, val highlight: Color, val rim: Color, val scale: Color?, val tick: Color)

private val EngPanelDraw: CacheDrawScope.(EngPanel) -> DrawResult = { eng ->
    val radius = eng.radius.toPx()
    val hairline = 1.dp.toPx()
    val topY = .8.dp.toPx()
    val rimLine = Stroke(hairline)
    // 工程主机面板顶部居中精密珊瑚刻度条 + 两侧极淡校准微刻
    val bar = Size(36.dp.toPx(), 2.5.dp.toPx())
    val barLeft = (size.width - bar.width) / 2f
    val barCorner = CornerRadius(1.5.dp.toPx())
    val gap = 14.dp.toPx()
    val tick = 4.dp.toPx()
    val tickWidth = 1.2.dp.toPx()
    onDrawBehind {
        drawLine(eng.highlight, Offset(radius, topY), Offset(size.width - radius, topY), hairline)
        if (eng.scale != null) {
            drawRoundRect(color = eng.scale, topLeft = Offset(barLeft, 0f), size = bar, cornerRadius = barCorner)
            drawLine(eng.tick, Offset(barLeft - gap, hairline), Offset(barLeft - gap + tick, hairline), tickWidth)
            drawLine(eng.tick, Offset(barLeft + bar.width + gap - tick, hairline), Offset(barLeft + bar.width + gap, hairline), tickWidth)
        }
        drawRoundRect(color = eng.rim, cornerRadius = CornerRadius(radius), style = rimLine)
    }
}

/**
 * 工程精密仪器面板：收紧机械圆角 + 1dp 精准细线边框 + 阳极氧化金属顶高光（Hero 带顶部珊瑚标尺与精密角标）。
 * 【T-121】几何与描边按值缓存；纯平档只剩一层实色加一圈细线。
 */
fun Modifier.engPanelSurface(
    shape: Shape,
    radiusDp: Dp = 14.dp,
    rimColor: Color = GlassPalette.LineStrong,
    isHero: Boolean = false,
): Modifier {
    if (GlassPalette.flatMaterial()) return flatPanel(shape, rimColor)
    val light = GlassPalette.themeMode == "light"
    val elevation = if (!light) 0.dp else if (isHero) 3.dp else 1.dp
    val panel = EngPanel(
        radius = radiusDp,
        highlight = if (light) Color.White else Color.White.copy(alpha = .11f),
        rim = rimColor,
        scale = if (isHero) GlassPalette.Primary.copy(alpha = if (light) .76f else .88f) else null,
        tick = rimColor.copy(alpha = if (light) .55f else .42f),
    )
    return this
        .materialShadow(elevation, shape, GlassPalette.EngLightShadow)
        .clip(shape)
        .background(Brush.verticalGradient(GlassPalette.engSurfaceColors()))
        .drawCached(panel, EngPanelDraw)
}

fun Modifier.glassSelected(shape: Shape): Modifier =
    background(GlassPalette.selectedGlassFill(), shape)
        .border(1.5.dp, GlassPalette.selectedGlassRim(), shape)

/** 主按钮顶上的光泽：往下隐去的高光，加顶沿一道细亮线。 */
private data class ButtonGloss(val sheen: Color, val depth: Float, val line: Color, val inset: Dp, val width: Dp)

private val ButtonGlossDraw: CacheDrawScope.(ButtonGloss) -> DrawResult = { gloss ->
    val sheen = Brush.verticalGradient(listOf(gloss.sheen, Color.Transparent), endY = size.height * gloss.depth)
    val y = .75.dp.toPx()
    val from = Offset(gloss.inset.toPx(), y)
    val to = Offset(size.width - gloss.inset.toPx(), y)
    val width = gloss.width.toPx()
    onDrawBehind {
        drawRect(sheen)
        drawLine(gloss.line, from, to, width)
    }
}

/** 固定珊瑚主操作面：不透明渐变、高光与轻染色外光，禁用态由调用方 alpha 处理；纯平档是一整块主色。 */
fun Modifier.primaryCoralSurface(shape: Shape): Modifier = if (GlassPalette.flatMaterial()) {
    clip(shape).background(GlassPalette.heroStartTop())
} else {
    materialShadow(8.dp, shape, GlassPalette.Primary.copy(alpha = .24f), GlassPalette.Primary.copy(alpha = .28f))
        .clip(shape)
        .background(Brush.verticalGradient(listOf(GlassPalette.heroStartTop(), GlassPalette.heroStartBottom())))
        .drawCached(ButtonGloss(Color.White.copy(alpha = .24f), .48f, Color.White.copy(alpha = .48f), inset = 16.dp, width = 1.dp), ButtonGlossDraw)
}

/** 总线启停主操作面：待命态为光泽珊瑚渐变，运行态切换为高对比深曜石玻璃条（故障态叠危险色细边）。 */
fun Modifier.heroCtaSurface(
    running: Boolean,
    fault: Boolean = false,
    shape: Shape = GlassPalette.PillShape,
): Modifier {
    if (!running) return primaryCoralSurface(shape)
    val rim = if (fault) GlassPalette.Danger.copy(alpha = .75f) else GlassPalette.heroStopRim()
    if (GlassPalette.flatMaterial()) return clip(shape).background(GlassPalette.heroStopTop()).border(1.dp, rim, shape)
    val shadowCol = if (fault) GlassPalette.Danger.copy(alpha = .28f) else Color.Black.copy(alpha = .32f)
    return materialShadow(8.dp, shape, shadowCol)
        .clip(shape)
        .background(Brush.verticalGradient(listOf(GlassPalette.heroStopTop(), GlassPalette.heroStopBottom())))
        .drawCached(ButtonGloss(Color.White.copy(alpha = .11f), .45f, Color.White.copy(alpha = .26f), inset = 18.dp, width = .9.dp), ButtonGlossDraw)
        .border(1.dp, rim, shape)
}

/** Debug-only safe prototype switch. The actual card image remains static until explicitly enabled. */
object FrostTwinPrototype {
    private const val KEY = "frost_boot_pending"
    private const val ENABLED = "frost_twin_enabled"
    fun enabled(context: android.content.Context): Boolean = AppPrefs.of(context, PrefStore.MAIN).getBoolean(ENABLED, false) &&
        !AppPrefs.of(context, PrefStore.MAIN).getBoolean(KEY, false)
    fun toggle(context: android.content.Context) {
        val p = AppPrefs.of(context, PrefStore.MAIN)
        p.edit().putBoolean(KEY, true).putBoolean(ENABLED, !p.getBoolean(ENABLED, false)).apply()
    }
    fun markFirstFrame(context: android.content.Context) { AppPrefs.of(context, PrefStore.MAIN).edit().putBoolean(KEY, false).apply() }
}

/** 底栏前景渐隐：不裁切滚动页，仅在导航上方建立可读性过渡。 */
/**
 * 液态玻璃（frost）无自定义照片时的静态多彩雾面背景：暖雾白底 + 4 团柔光
 * （浅色 珊瑚桃 / 天空冰蓝 / 薰衣草 / 薄荷；深色为深邃微极光）。
 *
 * 120Hz（PR B 帧耗回归修复：#121 后 draw p95 2.05→4.48ms、gpuIssue p95 2.26→5.63ms）：
 *  - 旧实现每次父层重录都回放「1 矩形 + 4 枚全屏大半径 radialGradient」，首页 20ms 波形刷新
 *    让 GPU 每帧做 4 次全屏渐变着色与叠加；
 *  - 现在只在画布尺寸或深浅色（缓存块里读取的 GlassPalette 状态）变化时，把雾面**一次性烘焙**成
 *    短边 [FrostFogTokens.BAKE_SHORT_SIDE_PX] px 的小位图，每帧只做 1 次双线性放大的纹理采样
 *    （放大本身就是天然柔雾）；
 *  - 独立 graphicsLayer（单例空块、无 alpha / 无 Offscreen、零离屏模糊）：兄弟节点逐帧失效时本层显示列表不重录。
 * 零动画、零 RenderEffect；缓存块与图层块都是单例，外壳重组时 modifier 元素相等，缓存不会被无谓作废。
 */
fun Modifier.frostFogBackground(): Modifier = graphicsLayer(FrostFogLayerBlock).drawWithCache(FrostFogCacheBlock)

private val FrostFogLayerBlock: GraphicsLayerScope.() -> Unit = {}

private val FrostFogCacheBlock: CacheDrawScope.() -> DrawResult = {
    if (!GlassPalette.flatMaterial()) {
        val dstW = size.width.roundToInt().coerceAtLeast(1)
        val dstH = size.height.roundToInt().coerceAtLeast(1)
        val (bakeW, bakeH) = FrostFogTokens.bakeSize(dstW, dstH)
        val baked = bakeFrostFog(bakeW, bakeH, GlassPalette.frostFogBase(), GlassPalette.frostFogBlobs())
        val srcSize = IntSize(bakeW, bakeH)
        val dstSize = IntSize(dstW, dstH)
        onDrawBehind {
            drawImage(baked, srcSize = srcSize, dstSize = dstSize, filterQuality = FilterQuality.Low)
        }
    } else {
        // 【T-121】纯平档：不烘焙也不铺，露出外壳的页面底色。
        onDrawBehind { }
    }
}

/** 在 [w]×[h] 的小位图上画一次雾面（与旧版同一组几何比例），只在缓存块重建时调用。 */
private fun bakeFrostFog(w: Int, h: Int, base: Color, blobs: List<FrostFogTokens.Blob>): ImageBitmap {
    val image = ImageBitmap(w, h, ImageBitmapConfig.Argb8888)
    val bakeSize = Size(w.toFloat(), h.toFloat())
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(image), bakeSize) {
        drawRect(base)
        val span = bakeSize.maxDimension
        blobs.forEach { blob ->
            val color = GlassPalette.frostFogColor(blob)
            val center = Offset(bakeSize.width * blob.cx, bakeSize.height * blob.cy)
            val radius = (span * blob.radius).coerceAtLeast(1f)
            val brush = Brush.radialGradient(
                0f to color,
                0.55f to color.copy(alpha = color.alpha * 0.42f),
                1f to color.copy(alpha = 0f),
                center = center,
                radius = radius,
            )
            drawCircle(brush = brush, radius = radius, center = center)
        }
    }
    return image
}

/** Debug 构建的几何日志；release 不注册回调。 */
fun Modifier.debugBounds(tag: String, enabled: Boolean): Modifier =
    if (!enabled) this else onGloballyPositioned { c ->
        val r = c.boundsInRoot()
        val line = "$tag l=${r.left} t=${r.top} r=${r.right} b=${r.bottom} cx=${r.center.x} cy=${r.center.y}"
        android.util.Log.d("RvcUiBounds", line)
        runCatching {
            val base = File("/data/user/0/${BuildConfig.APPLICATION_ID}/files")
            base.mkdirs()
            File(base, "ui_bounds.txt").appendText(line + "\n")
        }
    }
