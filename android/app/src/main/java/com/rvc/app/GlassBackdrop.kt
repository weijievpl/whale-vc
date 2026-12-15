package com.rvc.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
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
    val level = when (frostLevel) {
        FrostLevel.Hero -> GlassLevel.Hero
        FrostLevel.Control -> GlassLevel.Inset
        FrostLevel.Card -> GlassLevel.Card
        FrostLevel.Bar -> GlassLevel.Bar
    }
    val fillTop = if (light) Color.White.copy(alpha = level.fillTop) else Color.White.copy(alpha = level.fillTop * .20f)
    val fillMid = GlassPalette.frostFillMid(level.fillTop, level.fillBottom)
    val fillBottom = if (light) Color.White.copy(alpha = level.fillBottom) else Color.White.copy(alpha = level.fillBottom * .10f)
    val bounceTint = if (light) GlassPalette.Aurora().c2.copy(alpha = .14f) else GlassPalette.Aurora().c3.copy(alpha = .22f)
    val shadowTint = if (light) {
        GlassPalette.shadowIndigo().copy(alpha = if (level == GlassLevel.Hero) .16f else .10f)
    } else {
        Color.Black.copy(alpha = if (level == GlassLevel.Hero) .46f else .30f)
    }
    val elevation = when (level) {
        GlassLevel.Hero -> 10.dp
        GlassLevel.Card -> 4.dp
        GlassLevel.Bar -> 10.dp
        else -> 0.dp
    }
    val effectiveRim = if (level == GlassLevel.Hero && rimColor == GlassPalette.cardBorder) {
        GlassPalette.frostHeroRim()
    } else rimColor
    val outerHairline = GlassPalette.frostOuterOutline()
    return this
        .debugBounds("glass-card", BuildConfig.DEBUG)
        .then(if (elevation > 0.dp) Modifier.shadow(elevation, shape, ambientColor = shadowTint, spotColor = shadowTint) else Modifier)
        .clip(shape)
        .drawBehind {
            val radius = level.radius.toPx()
            val cr = androidx.compose.ui.geometry.CornerRadius(radius)
            if (level == GlassLevel.Inset) {
                drawRect(GlassPalette.wellBackground())
                drawRect(
                    Brush.verticalGradient(
                        listOf(GlassPalette.wellTopShade(), Color.Transparent),
                        endY = 8.dp.toPx(),
                    ),
                )
                drawRoundRect(
                    color = GlassPalette.wellBorder(),
                    cornerRadius = cr,
                    style = Stroke(1.dp.toPx()),
                )
                drawLine(
                    Color.White.copy(alpha = if (light) .62f else .16f),
                    Offset(10.dp.toPx(), size.height - .5.dp.toPx()),
                    Offset(size.width - 10.dp.toPx(), size.height - .5.dp.toPx()),
                    .8.dp.toPx(),
                )
            } else {
                // 深色磨砂玻璃采用通透烟熏基底，让深空极光自然透色而非死黑
                if (!light) {
                    val smoke = when (level) {
                        GlassLevel.Bar -> GlassPalette.FrostBarSmoke
                        GlassLevel.Hero -> GlassPalette.FrostHeroSmoke
                        else -> GlassPalette.FrostSmoke
                    }
                    drawRect(smoke)
                }
                // 主磨砂光学渐变层（三段透光曲线）
                drawRect(Brush.verticalGradient(listOf(fillTop, fillMid, fillBottom)))
                // 斜向磨砂缎面反光带（模拟真实蚀刻磨砂玻璃漫反射）
                drawRect(
                    Brush.linearGradient(
                        0.0f to Color.White.copy(alpha = if (light) .26f else .13f),
                        0.38f to Color.White.copy(alpha = if (light) .06f else .03f),
                        0.68f to Color.Transparent,
                        1.0f to bounceTint.copy(alpha = if (light) .07f else .09f),
                        start = Offset.Zero,
                        end = Offset(size.width, size.height),
                    ),
                )
                // 顶部折射高光带（玻璃切面聚光）
                drawRect(
                    Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = if (light) .46f else .18f), Color.Transparent),
                        endY = 12.dp.toPx(),
                    ),
                    size = androidx.compose.ui.geometry.Size(size.width, 12.dp.toPx()),
                )
                // 顶边 1px 镜面高光折射丝线
                drawLine(
                    brush = Brush.horizontalGradient(
                        listOf(
                            Color.Transparent,
                            Color.White.copy(alpha = if (light) .95f else .46f),
                            Color.White.copy(alpha = if (light) .95f else .46f),
                            Color.Transparent,
                        ),
                    ),
                    start = Offset(radius * .45f, .75.dp.toPx()),
                    end = Offset(size.width - radius * .45f, .75.dp.toPx()),
                    strokeWidth = 1.dp.toPx(),
                )
                // 外层精密对比轮廓 + 方向性折射玻璃内描边
                drawRoundRect(
                    color = outerHairline,
                    cornerRadius = cr,
                    style = Stroke(.9.dp.toPx()),
                )
                drawRoundRect(
                    Brush.linearGradient(
                        0.0f to Color.White.copy(alpha = if (light) .96f else .44f),
                        0.45f to effectiveRim.copy(alpha = if (light) .46f else .20f),
                        1.0f to bounceTint,
                        start = Offset.Zero,
                        end = Offset(size.width, size.height),
                    ),
                    cornerRadius = cr,
                    style = Stroke(if (level == GlassLevel.Hero || level == GlassLevel.Bar) 1.35.dp.toPx() else 1.15.dp.toPx()),
                )
            }
        }
}

/** 内凹仪器槽：WaveScope、DSP 曲线、延迟时间轴与微参数芯片共用的三材质内凹面板。 */
@Composable
fun Modifier.glassWell(shape: Shape = androidx.compose.foundation.shape.RoundedCornerShape(GlassPalette.wellRadius().dp)): Modifier {
    val light = GlassPalette.themeMode == "light"
    val clay = GlassPalette.skin == "clay"
    val bg = GlassPalette.wellBackground()
    val borderCol = GlassPalette.wellBorder()
    val topShade = GlassPalette.wellTopShade()
    val botHighlight = GlassPalette.wellBottomHighlight()
    return this
        .clip(shape)
        .background(bg)
        .drawBehind {
            drawRect(
                Brush.verticalGradient(
                    listOf(topShade, Color.Transparent),
                    endY = 10.dp.toPx(),
                ),
            )
            drawLine(
                botHighlight,
                Offset(12.dp.toPx(), size.height - .5.dp.toPx()),
                Offset(size.width - 12.dp.toPx(), size.height - .5.dp.toPx()),
                .8.dp.toPx(),
            )
        }
        .border(1.dp, borderCol, shape)
}

/** 哑光软质立体陶土表面：柔和双层落影 + 暖陶渐变 + 顶部柔光枕面 + 左上暖象牙倒角高光 + 右下暗部轮廓。 */
@Composable
fun Modifier.claySculptedSurface(
    shape: Shape,
    radiusDp: Dp = GlassPalette.RBig.dp,
    elevation: Dp = 8.dp,
    accentRim: Color? = null,
): Modifier {
    val light = GlassPalette.themeMode == "light"
    val clayColors = GlassPalette.claySurfaceColors()
    val bevelTop = GlassPalette.clayBevelTop()
    val bevelBot = GlassPalette.clayBevelBottom()
    val shadowCol = if (light) GlassPalette.ClayShadow.copy(alpha = .40f) else Color.Black.copy(alpha = .58f)
    return this
        .shadow(elevation, shape, ambientColor = shadowCol, spotColor = shadowCol)
        .clip(shape)
        .background(Brush.verticalGradient(clayColors))
        .drawBehind {
            val cr = androidx.compose.ui.geometry.CornerRadius(radiusDp.toPx())
            // 顶部柔光枕面（塑造温润陶瓷弧度）
            drawRect(
                Brush.verticalGradient(
                    listOf(bevelTop.copy(alpha = if (light) .52f else .16f), Color.Transparent),
                    endY = 16.dp.toPx(),
                ),
                size = androidx.compose.ui.geometry.Size(size.width, 16.dp.toPx()),
            )
            // 左上暖白高光 -> 右下暖暗边
            drawRoundRect(
                brush = Brush.linearGradient(
                    listOf(bevelTop, Color.Transparent, bevelBot),
                    Offset.Zero,
                    Offset(size.width, size.height),
                ),
                cornerRadius = cr,
                style = Stroke(1.4.dp.toPx()),
            )
            if (accentRim != null && accentRim != Color.Transparent) {
                drawRoundRect(color = accentRim, cornerRadius = cr, style = Stroke(1.25.dp.toPx()))
            }
        }
}

/** 工程精密仪器面板：收紧机械圆角 + 1dp 精准细线边框 + 阳极氧化金属顶高光（Hero 带顶部珊瑚标尺与精密角标）。 */
@Composable
fun Modifier.engPanelSurface(
    shape: Shape,
    radiusDp: Dp = 14.dp,
    rimColor: Color = GlassPalette.LineStrong,
    isHero: Boolean = false,
): Modifier {
    val light = GlassPalette.themeMode == "light"
    val engColors = GlassPalette.engSurfaceColors()
    val topHighlight = if (light) Color.White else Color.White.copy(alpha = .11f)
    val accent = GlassPalette.Primary
    val elevation = if (isHero) (if (light) 3.dp else 0.dp) else (if (light) 1.dp else 0.dp)
    val shadowCol = GlassPalette.EngLightShadow
    return this
        .then(if (elevation > 0.dp) Modifier.shadow(elevation, shape, ambientColor = shadowCol, spotColor = shadowCol) else Modifier)
        .clip(shape)
        .background(Brush.verticalGradient(engColors))
        .drawBehind {
            val cr = androidx.compose.ui.geometry.CornerRadius(radiusDp.toPx())
            drawLine(
                color = topHighlight,
                start = Offset(radiusDp.toPx(), .8.dp.toPx()),
                end = Offset(size.width - radiusDp.toPx(), .8.dp.toPx()),
                strokeWidth = 1.dp.toPx(),
            )
            if (isHero) {
                // 工程主机面板顶部居中精密珊瑚刻度条 + 两侧极淡校准微刻
                val barW = 36.dp.toPx()
                val left = (size.width - barW) / 2f
                drawRoundRect(
                    color = accent.copy(alpha = if (light) .76f else .88f),
                    topLeft = Offset(left, 0f),
                    size = androidx.compose.ui.geometry.Size(barW, 2.5.dp.toPx()),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(1.5.dp.toPx()),
                )
                val tickCol = rimColor.copy(alpha = if (light) .55f else .42f)
                val tickGap = 14.dp.toPx()
                val tickLen = 4.dp.toPx()
                drawLine(tickCol, Offset(left - tickGap, 1.dp.toPx()), Offset(left - tickGap + tickLen, 1.dp.toPx()), 1.2.dp.toPx())
                drawLine(tickCol, Offset(left + barW + tickGap - tickLen, 1.dp.toPx()), Offset(left + barW + tickGap, 1.dp.toPx()), 1.2.dp.toPx())
            }
            drawRoundRect(
                color = rimColor,
                cornerRadius = cr,
                style = Stroke(1.dp.toPx()),
            )
        }
}

/** V3 Inset / selected surface. Selection is skin-aware fill + a precise coral 1.5dp rim. */
@Composable
fun Modifier.glassSmall(shape: Shape = GlassPalette.PillShape, selected: Boolean = false): Modifier =
    frostBackdrop(shape, frostLevel = FrostLevel.Control)
        .then(if (selected) Modifier.glassSelected(shape) else Modifier)

fun Modifier.glassSelected(shape: Shape): Modifier =
    background(GlassPalette.selectedGlassFill(), shape)
        .border(1.5.dp, GlassPalette.selectedGlassRim(), shape)

/** 固定珊瑚主操作面：不透明渐变、高光与轻染色外光，禁用态由调用方 alpha 处理。 */
fun Modifier.primaryCoralSurface(shape: Shape): Modifier =
    shadow(8.dp, shape, ambientColor = GlassPalette.Primary.copy(alpha = .24f), spotColor = GlassPalette.Primary.copy(alpha = .28f))
        .clip(shape)
        .background(Brush.verticalGradient(listOf(GlassPalette.heroStartTop(), GlassPalette.heroStartBottom())))
        .drawBehind {
            drawRect(Brush.verticalGradient(listOf(Color.White.copy(alpha = .24f), Color.Transparent), endY = size.height * .48f))
            drawLine(Color.White.copy(alpha = .48f), Offset(16.dp.toPx(), .75.dp.toPx()), Offset(size.width - 16.dp.toPx(), .75.dp.toPx()), 1.dp.toPx())
        }

/** 总线启停主操作面：待命态为光泽珊瑚渐变，运行态切换为高对比深曜石玻璃条（故障态叠危险色细边）。 */
fun Modifier.heroCtaSurface(
    running: Boolean,
    fault: Boolean = false,
    shape: Shape = GlassPalette.PillShape,
): Modifier = if (!running) {
    primaryCoralSurface(shape)
} else {
    val rim = if (fault) GlassPalette.Danger.copy(alpha = .75f) else GlassPalette.heroStopRim()
    val shadowCol = if (fault) GlassPalette.Danger.copy(alpha = .28f) else Color.Black.copy(alpha = .32f)
    shadow(8.dp, shape, ambientColor = shadowCol, spotColor = shadowCol)
        .clip(shape)
        .background(Brush.verticalGradient(listOf(GlassPalette.heroStopTop(), GlassPalette.heroStopBottom())))
        .drawBehind {
            drawRect(Brush.verticalGradient(listOf(Color.White.copy(alpha = .11f), Color.Transparent), endY = size.height * .45f))
            drawLine(Color.White.copy(alpha = .26f), Offset(18.dp.toPx(), .75.dp.toPx()), Offset(size.width - 18.dp.toPx(), .75.dp.toPx()), .9.dp.toPx())
        }
        .border(1.dp, rim, shape)
}


/** 单次离屏通道同时完成顶/底边缘柔隐，相比叠用两个 Offscreen 渲染目标减少一半全屏 GPU 过绘。 */
fun Modifier.fadeVerticalEdges(topHeight: Dp = 24.dp, bottomHeight: Dp = 40.dp): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val h = size.height.coerceAtLeast(1f)
            val topFrac = (topHeight.toPx() / h).coerceIn(0f, .25f)
            val botFrac = (1f - (bottomHeight.toPx() / h)).coerceIn(.75f, 1f)
            drawRect(
                brush = Brush.verticalGradient(
                    0f to Color.Transparent,
                    topFrac to Color.Black,
                    botFrac to Color.Black,
                    1f to Color.Transparent,
                ),
                blendMode = BlendMode.DstIn,
            )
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

/** 横向右侧柔隐，避免横向滚动胶囊栏在右边缘生硬裁切箭头。 */
fun Modifier.fadeHorizontalEnd(width: Dp = 24.dp): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            drawRect(
                brush = Brush.horizontalGradient(
                    listOf(Color.Black, Color.Transparent),
                    startX = (size.width - width.toPx()).coerceAtLeast(0f),
                    endX = size.width,
                ),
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
    val dstW = size.width.roundToInt().coerceAtLeast(1)
    val dstH = size.height.roundToInt().coerceAtLeast(1)
    val (bakeW, bakeH) = FrostFogTokens.bakeSize(dstW, dstH)
    val baked = bakeFrostFog(bakeW, bakeH, GlassPalette.frostFogBase(), GlassPalette.frostFogBlobs())
    val srcSize = IntSize(bakeW, bakeH)
    val dstSize = IntSize(dstW, dstH)
    onDrawBehind {
        drawImage(baked, srcSize = srcSize, dstSize = dstSize, filterQuality = FilterQuality.Low)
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
            val base = File("/data/user/0/${BuildConfig.APPLICATION_ID}/files")
            base.mkdirs()
            File(base, "ui_bounds.txt").appendText(line + "\n")
        }
    }
