/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.liquid

import android.os.Build
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isUnspecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.BackdropEffectScope
import com.kyant.backdrop.RuntimeShader
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawPlainBackdrop
import com.kyant.backdrop.effects.runtimeShaderEffect
import com.rvc.app.FloatingBarGeometry
import com.rvc.app.GlassPalette
import com.rvc.app.isolateRedraw

/**
 * 底栏的真折射（T-152，老板点名只给底栏）。全站只有这一个文件采样背景。
 *
 * 做法：页面照常画，同一份绘制指令再引用一次，画进底栏那么大的一小块里，由 [LensShader] 弯折、分色、铺底色、描亮边。
 * 不截图、不模糊、不复制整屏；页面没动，这一小块也不重画。采样用的是 Kyant 的 backdrop（Apache-2.0，见 THIRD_PARTY_NOTICES.md）。
 */
internal class BarLens(
    /** 胶囊背后的页面。 */
    val page: LayerBackdrop,
    /** 胶囊上的图标和字：水滴经过时，连它们一起弯。 */
    val tabs: LayerBackdrop,
)

/** 用得上就给一块玻璃，用不上返回 null，底栏照原来的样子画。 */
@Composable
internal fun rememberBarLens(reduceMotion: Boolean): BarLens? {
    if (!BarLensPolicy.enabled(Build.VERSION.SDK_INT, GlassPalette.layeredGlass(), reduceMotion) { LensShader.works }) return null
    val page = rememberLayerBackdrop(onDraw = PageWithItsGround)
    val tabs = rememberLayerBackdrop()
    return remember(page, tabs) { BarLens(page, tabs) }
}

/** 页面自己不带底色，先垫上，玻璃里才不会有透明的洞。 */
private val PageWithItsGround: ContentDrawScope.() -> Unit = {
    drawRect(GlassPalette.Bg)
    drawContent()
}

/** 放在所有页面外面：底栏要透过去看的就是它。 */
internal fun Modifier.seenThroughBar(lens: BarLens?): Modifier = if (lens == null) this else layerBackdrop(lens.page).isolateRedraw()

/** 放在那排图标和字上：水滴要透过去看的是它。 */
internal fun Modifier.seenThroughDroplet(lens: BarLens?): Modifier = if (lens == null) this else layerBackdrop(lens.tabs)

/** 一块玻璃用的颜色。在组合时取好，换主题、换强调色就跟着重画。 */
internal data class LensLook(val tint: Color, val center: Float, val rim: Float, val shine: Color)

internal fun barLook() = LensLook(
    GlassPalette.barLensTint(), FloatingBarGeometry.capsuleAlpha(GlassPalette.isLight()), BarLensPolicy.RIM_VEIL, GlassPalette.materialEdgeBright(),
)

/** 水滴自己不再铺底色：主色垫在字下面（见 [UnderDroplet]），字才不会跟着被染淡。 */
internal fun dropletLook() = LensLook(GlassPalette.Primary, 0f, 0f, GlassPalette.materialEdgeBright())

/** 胶囊本身：页面透过它看过去。 */
internal fun Modifier.barLens(lens: BarLens, look: LensLook, corner: Dp): Modifier {
    val shape = RoundedCornerShape(corner)
    return drawPlainBackdrop(backdrop = lens.page, shape = { shape }, effects = { glass(BarLensPolicy.BAR, look, corner) })
}

/** 选中的那枚水滴：看到的是页面、胶囊的底色、一层淡淡的主色，最上面是图标和字。[squash] 里只放缩放；挪动位置放在它外面那一层。 */
internal fun Modifier.dropletLens(lens: BarLens, bar: LensLook, look: LensLook, corner: Dp, squash: GraphicsLayerScope.() -> Unit): Modifier {
    val shape = RoundedCornerShape(corner)
    return drawPlainBackdrop(
        backdrop = UnderDroplet(lens, bar.tint.copy(alpha = bar.center), look.tint.copy(alpha = BarLensPolicy.DROPLET_WASH)),
        shape = { shape },
        effects = { glass(BarLensPolicy.DROPLET, look, corner) },
        layerBlock = squash,
    )
}

private data class UnderDroplet(val lens: BarLens, val ground: Color, val wash: Color) : Backdrop {
    override val isCoordinatesDependent: Boolean get() = true

    override fun DrawScope.drawBackdrop(density: Density, coordinates: LayoutCoordinates?, layerBlock: (GraphicsLayerScope.() -> Unit)?) {
        with(lens.page) { drawBackdrop(density, coordinates, layerBlock) }
        drawRect(ground)
        drawRect(wash)
        with(lens.tabs) { drawBackdrop(density, coordinates, layerBlock) }
    }
}

private fun BackdropEffectScope.glass(cut: LensCut, look: LensLook, corner: Dp) {
    // 还没量出大小；量出来以后会再来一次。
    if (size.isUnspecified) return
    val area = size
    val scale = density
    runtimeShaderEffect(LensShader.NAME, LensShader.SOURCE, LensShader.CONTENT) { LensShader.grind(this, area, corner.value, scale, cut, look) }
}

/** 折射用的着色器（AGSL）：一次画完弯折、分色、底色和亮边。 */
internal object LensShader {
    const val NAME = "WhaleBarLens"
    const val CONTENT = "content"

    /**
     * 离边缘多远决定弯多少：最边上看到的是往里 bend 远的东西，越往里弯得越少，过了 band 就是平的。
     * 只往里看，不会看到这一小块外面去。
     */
    const val SOURCE = """
uniform shader content;
uniform float2 size;
uniform float radius;
uniform float band;
uniform float bend;
uniform float split;
uniform float2 veil;
uniform float glint;
layout(color) uniform half4 tint;
layout(color) uniform half4 shine;

half4 main(float2 p) {
    float2 mid = size * 0.5;
    float2 at = p - mid;
    float2 q = abs(at) - mid + float2(radius);
    float depth = radius - length(max(q, float2(0.0))) - min(max(q.x, q.y), 0.0);
    float edge = clamp(1.0 - depth / band, 0.0, 1.0);
    float2 side = float2(0.0);
    if (q.x > 0.0 && q.y > 0.0) {
        side = normalize(q);
    } else if (q.x > q.y) {
        side = float2(1.0, 0.0);
    } else {
        side = float2(0.0, 1.0);
    }
    float2 normal = side * sign(at);
    float push = edge * edge * edge * bend;
    float2 seen = p - normal * push;
    float2 fringe = normal * push * split;
    half4 glass = content.eval(seen);
    glass.r = content.eval(seen + fringe).r;
    glass.b = content.eval(seen - fringe).b;
    float cover = mix(veil.x, veil.y, edge * edge);
    half3 color = mix(glass.rgb, tint.rgb, half(cover));
    float facing = dot(normal, float2(-0.45, -0.89));
    float lit = max(facing, 0.0) + 0.45 * max(-facing, 0.0);
    float line = 1.0 - smoothstep(0.0, glint, depth);
    color = mix(color, shine.rgb, half(lit * line) * shine.a);
    return half4(color, 1.0);
}
"""

    /** 把一块玻璃的磨法交给着色器。[corner] 是 dp，[scale] 是一个 dp 几个像素。 */
    fun grind(shader: RuntimeShader, area: Size, corner: Float, scale: Float, cut: LensCut, look: LensLook) {
        shader.setFloatUniform("size", area.width, area.height)
        shader.setFloatUniform("radius", minOf(corner * scale, area.width / 2f, area.height / 2f))
        shader.setFloatUniform("band", cut.band * scale)
        shader.setFloatUniform("bend", cut.bend * scale)
        shader.setFloatUniform("split", cut.split)
        shader.setFloatUniform("glint", cut.glint * scale)
        shader.setFloatUniform("veil", look.center, look.rim)
        shader.setColorUniform("tint", look.tint)
        shader.setColorUniform("shine", look.shine)
    }

    /** 这台手机认不认：先编译一次、把每样参数都交一遍。不认就一直用普通胶囊，不会等到画的时候才崩。 */
    val works: Boolean by lazy {
        Build.VERSION.SDK_INT >= BarLensPolicy.MIN_SDK && runCatching {
            grind(RuntimeShader(SOURCE), Size(100f, 60f), 28f, 1f, BarLensPolicy.BAR, LensLook(Color.Transparent, 1f, 0f, Color.Transparent))
        }.isSuccess
    }
}
