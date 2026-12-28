/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawModifierNode
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * T-121 画笔只建一次的绘制修饰符：[key] 按值相等，重组多少次都沿用上一次建好的画笔与路径；
 * 只有 key、尺寸、密度，或 [build] 里读到的状态变了才重建。
 * [build] 请放在顶层 `private val` 里，要用的数值全部从 key 传进去。就地写的 lambda 每次重组可能都是新对象，
 * 缓存会跟着作废——`drawWithCache { }` 直接写在普通扩展函数里就是这样。
 */
internal fun <K : Any> Modifier.drawCached(key: K, build: CacheDrawScope.(K) -> DrawResult): Modifier =
    this then DrawCachedElement(key, build)

private data class DrawCachedElement<K : Any>(
    val key: K,
    val build: CacheDrawScope.(K) -> DrawResult,
) : ModifierNodeElement<DrawCachedNode<K>>() {
    override fun create(): DrawCachedNode<K> = DrawCachedNode(key, build)
    override fun update(node: DrawCachedNode<K>) = node.update(key, build)
    override fun InspectorInfo.inspectableProperties() {
        name = "drawCached"
        properties["key"] = key
    }
}

private class DrawCachedNode<K : Any>(
    private var key: K,
    private var build: CacheDrawScope.(K) -> DrawResult,
) : DelegatingNode() {
    private val cache = delegate(CacheDrawModifierNode { build.invoke(this, key) })

    fun update(key: K, build: CacheDrawScope.(K) -> DrawResult) {
        this.key = key
        this.build = build
        cache.invalidateDrawCache()
    }
}

private val EmptyLayer: GraphicsLayerScope.() -> Unit = {}

/**
 * 自成一层：每秒要重画几十次的小块（波形、刻度、滑块、连线）单独录制，数值一变只重录这一小块，
 * 不带着整张卡片上的字和图一起重录。这一层不裁切、不改透明度，所以不会离屏。
 */
internal fun Modifier.isolateRedraw(): Modifier = graphicsLayer(EmptyLayer)

/**
 * 整块淡入淡出。有投影的两档整层合成，投影才会跟着一起淡；纯平档没有投影，透明度直接乘到每一笔上，不为它开离屏缓冲。
 */
internal fun GraphicsLayerScope.fadeTo(alpha: Float) {
    this.alpha = alpha
    if (GlassPalette.flatMaterial()) compositingStrategy = CompositingStrategy.ModulateAlpha
}

/** 全站唯一的投影入口：纯平档一律不投影，也就不多建那一层；裁切仍由调用方自己的 clip 负责。 */
internal fun Modifier.materialShadow(elevation: Dp, shape: Shape, ambient: Color, spot: Color = ambient): Modifier =
    if (elevation <= 0.dp || GlassPalette.flatMaterial()) this else shadow(elevation, shape, ambientColor = ambient, spotColor = spot)

/** 高度会渐变的投影：高度只在图层里读，渐变期间不重组、不重录卡片内容。 */
internal fun Modifier.materialShadow(elevation: State<Dp>, shape: Shape, ambient: Color, spot: Color = ambient): Modifier =
    if (GlassPalette.flatMaterial()) this else graphicsLayer {
        shadowElevation = elevation.value.toPx()
        this.shape = shape
        ambientShadowColor = ambient
        spotShadowColor = spot
    }

/** 写在图层里、跟着手势涨落的投影：给按住会鼓起来的那枚水滴用，同样听档位的。 */
internal fun GraphicsLayerScope.materialLift(elevation: Dp, shape: Shape, color: Color) {
    if (GlassPalette.flatMaterial()) return
    shadowElevation = elevation.toPx()
    this.shape = shape
    ambientShadowColor = color
    spotShadowColor = color
}

/** 颜色会渐变的描边。 */
private data class FadingRim(val shape: Shape, val width: Dp, val color: State<Color>)

private val FadingRimDraw: CacheDrawScope.(FadingRim) -> DrawResult = { rim ->
    val outline = rim.shape.createOutline(size, layoutDirection, this)
    // 以轮廓为中线画双倍宽，外面一半由前面的 clip 收掉。
    val stroke = Stroke(rim.width.toPx() * 2f)
    onDrawWithContent {
        drawContent()
        drawOutline(outline, rim.color.value, style = stroke)
    }
}

/**
 * 颜色会渐变的描边，放在同一个形状的 `clip` 之后。颜色只在绘制阶段读，渐变期间不重组；
 * 连续圆角也直接描路径——`border` 遇到这种形状会先画进一张和卡片一样大的位图，颜色每变一次就重画、重新上传一次。
 */
internal fun Modifier.fadingRim(shape: Shape, width: Dp, color: State<Color>): Modifier =
    drawCached(FadingRim(shape, width, color), FadingRimDraw)

/** 纯平档的卡面：一层纯色加一条细线。 */
internal fun Modifier.flatPanel(shape: Shape, rim: Color): Modifier =
    clip(shape).background(GlassPalette.Surface).border(1.dp, rim, shape)

/**
 * 液态玻璃的轻磨砂卡面（T-163）：一层半透明的雾、一圈内缘高光、顶上一线 1dp 亮边。
 * 模糊只在页面背景上做过一次，这里不采样、不离屏，列表里放多少张都一样便宜。只在 [GlassPalette.layeredGlass] 时用。
 */
internal fun Modifier.frostPane(shape: Shape): Modifier =
    clip(shape).background(GlassPalette.liquidGlassCardBrush(), shape).materialEdge(shape, rim = 1.dp).border(1.dp, GlassPalette.liquidGlassRimBrush(), shape)

/** 只要磨砂卡片的那圈亮边：给底和描边都自己画的卡片用。其余皮肤原样返回。 */
internal fun Modifier.frostRim(shape: Shape): Modifier =
    if (GlassPalette.layeredGlass()) border(1.dp, GlassPalette.liquidGlassRimBrush(), shape) else this

/** 一圈内缘高光要画的全部数值；[rim] 是卡片自己的描边已经占掉的宽度，高光落在描边以内。 */
private data class MaterialEdge(val shape: Shape, val rim: Dp, val bright: Color, val dim: Color, val sheen: Color, val shade: Color)

private val MaterialEdgeDraw: CacheDrawScope.(MaterialEdge) -> DrawResult = { edge ->
    val outline = edge.shape.createOutline(size, layoutDirection, this)
    val line = Brush.linearGradient(
        0f to edge.bright,
        .42f to edge.bright.copy(alpha = 0f),
        .62f to edge.dim.copy(alpha = 0f),
        1f to edge.dim,
        start = Offset.Zero,
        end = Offset(size.width, size.height),
    )
    // 描边以轮廓为中线画双倍宽，外面一半被卡片自己的裁切收掉，连续圆角也一样贴合。
    val stroke = Stroke((edge.rim + MaterialTierPolicy.EDGE_DP.dp).toPx() * 2f)
    val band = Size(size.width, minOf(MaterialTierPolicy.SHEEN_DP.dp.toPx(), size.height / 2f))
    val foot = Offset(0f, size.height - band.height)
    val sheen = Brush.verticalGradient(listOf(edge.sheen, edge.sheen.copy(alpha = 0f)), startY = 0f, endY = band.height)
    val shade = Brush.verticalGradient(listOf(edge.shade.copy(alpha = 0f), edge.shade), startY = foot.y, endY = size.height)
    onDrawBehind {
        drawRect(sheen, size = band)
        drawRect(shade, topLeft = foot, size = band)
        drawOutline(outline, line, style = stroke)
    }
}

/**
 * 旗舰档的内缘高光：左上迎光、沿对角线隐去、右下再收回一点，上下各渗出一条柔光带。
 * 直接画在卡片自己的绘制里，不采样背景、不模糊、不离屏；均衡与纯平档原样返回，一笔都不多画。
 * 放在 `clip` 与底色之后、卡片自己的描边之前。
 */
internal fun Modifier.materialEdge(shape: Shape, rim: Dp = 0.dp): Modifier = if (!GlassPalette.richMaterial()) this else drawCached(
    MaterialEdge(
        shape = shape,
        rim = rim,
        bright = GlassPalette.materialEdgeBright(),
        dim = GlassPalette.materialEdgeDim(),
        sheen = GlassPalette.materialSheen(),
        shade = GlassPalette.materialShade(),
    ),
    MaterialEdgeDraw,
)

/**
 * 旗舰档的按压微光：手指按住整张卡片时内缘亮起一圈，松开渐隐。
 * 节点自己听按压、动画值只在绘制阶段读：按下和松开都不触发重组，没按的时候一笔不画。
 */
internal fun Modifier.materialPress(shape: Shape, source: InteractionSource, rim: Dp = 0.dp): Modifier =
    if (GlassPalette.richMaterial()) this then MaterialPressElement(shape, source, rim, GlassPalette.materialPressGlow()) else this

private data class MaterialPressElement(
    val shape: Shape,
    val source: InteractionSource,
    val rim: Dp,
    val glow: Color,
) : ModifierNodeElement<MaterialPressNode>() {
    override fun create(): MaterialPressNode = MaterialPressNode(this)
    override fun update(node: MaterialPressNode) = node.update(this)
    override fun InspectorInfo.inspectableProperties() {
        name = "materialPress"
    }
}

private class MaterialPressNode(private var spec: MaterialPressElement) : DelegatingNode() {
    private var lit = Animatable(0f)
    private var listening: Job? = null
    private val cache = delegate(
        CacheDrawModifierNode {
            val outline = spec.shape.createOutline(size, layoutDirection, this)
            val stroke = Stroke((spec.rim + MaterialTierPolicy.PRESS_EDGE_DP.dp).toPx() * 2f)
            onDrawWithContent {
                drawContent()
                val strength = lit.value
                if (strength > 0f) drawOutline(outline, spec.glow, alpha = strength, style = stroke)
            }
        },
    )

    override fun onAttach() = listen()

    override fun onDetach() {
        // 列表里的卡片会被回收再用：带着没熄灭的光换到别的音色上就错了。
        listening = null
        lit = Animatable(0f)
    }

    fun update(next: MaterialPressElement) {
        val sourceChanged = next.source !== spec.source
        spec = next
        cache.invalidateDrawCache()
        if (sourceChanged) listen()
    }

    private fun listen() {
        listening?.cancel()
        val source = spec.source
        listening = coroutineScope.launch {
            var fingers = 0
            source.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> fingers++
                    is PressInteraction.Release, is PressInteraction.Cancel -> fingers = (fingers - 1).coerceAtLeast(0)
                    else -> return@collect
                }
                val target = if (fingers > 0) 1f else 0f
                launch { lit.animateTo(target, tween(if (target > 0f) PRESS_IN_MS else PRESS_OUT_MS)) }
            }
        }
    }

    private companion object {
        const val PRESS_IN_MS = 90
        const val PRESS_OUT_MS = 260
    }
}
