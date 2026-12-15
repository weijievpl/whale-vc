package com.rvc.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 源码守卫：小窗下灵动岛防跳位闪烁、液态玻璃浅色静态多彩雾面背景。 */
class IslandAndFrostFogSourceGuardTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }

    private fun body(text: String, start: String, end: String): String {
        assertTrue("缺少锚点：$start", text.contains(start))
        return text.substringAfter(start).substringBefore(end)
    }

    @Test fun islandHostMeasuresThePhysicalDisplayNotTheSmallWindow() {
        val host = src("island/FloatingIslandHost.kt")
        val size = body(host, "private fun physicalDisplaySize()", "private fun displayWidthPx()")
        assertTrue(size.contains("wm.maximumWindowMetrics.bounds"))
        assertTrue(size.contains("getRealSize(real)"))
        assertFalse("小窗下 currentWindowMetrics 是小窗尺寸", host.contains("currentWindowMetrics.bounds"))
        assertFalse(host.contains("displayMetrics.widthPixels") || host.contains("displayMetrics.heightPixels"))
        assertTrue(host.contains("private fun displayWidthPx(): Int = physicalDisplaySize().width"))
    }

    @Test fun islandConfigChangeOnlyRecentersWhenThePhysicalDisplayChanges() {
        val host = src("island/FloatingIslandHost.kt")
        val config = body(host, "fun onConfigurationChanged()", "/** Resize/reposition")
        val gate = config.indexOf("if (!IslandLayoutStabilityPolicy.displayChanged(laidOutDisplay, display)) return")
        assertTrue(gate >= 0 && gate < config.indexOf("initialAnchor("))
        assertTrue("隐藏的岛不得被配置变化重新弹出", config.contains("if (view != null) relayoutForExpanded("))
        assertTrue(body(host, "fun show(", "val hasV2X").contains("laidOutDisplay = physicalDisplaySize()"))
    }

    @Test fun islandLayoutCallbacksUseTheToleranceGate() {
        val host = src("island/FloatingIslandHost.kt")
        val listener = body(host, "addOnLayoutChangeListener {", "setOnTouchListener")
        val canRecenter = listener.indexOf("IslandLayoutStabilityPolicy.canAutoRecenter(")
        val moved = listener.indexOf("IslandLayoutStabilityPolicy.movedBeyondTolerance(lp.x, lp.y, target.x, target.y)")
        val update = listener.indexOf("wm.updateViewLayout(v, lp)")
        assertTrue(canRecenter in 0 until moved && moved < update)
        val post = body(host, "compose.post {", "catch (_: SecurityException)")
        assertTrue(post.contains("IslandLayoutStabilityPolicy.canAutoRecenter("))
        assertTrue(post.indexOf("IslandLayoutStabilityPolicy.movedBeyondTolerance(") < post.indexOf("wm.updateViewLayout(compose, lp)"))
    }

    @Test fun shellPaintsStaticFogOnlyForFrostWithoutCustomPhoto() {
        val shell = src("GlassAppShell.kt")
        assertTrue(shell.contains("if (FrostFogTokens.enabled(skin, hasCustomPhoto = photo != null))"))
        assertTrue(shell.contains("Box(Modifier.fillMaxSize().frostFogBackground())"))
        val backdrop = src("GlassBackdrop.kt")
        assertTrue(backdrop.contains("fun Modifier.frostFogBackground(): Modifier = graphicsLayer(FrostFogLayerBlock).drawWithCache(FrostFogCacheBlock)"))
        val fog = body(backdrop, "private val FrostFogCacheBlock", "@Composable")
        assertTrue(fog.contains("GlassPalette.frostFogBlobs()"))
        assertTrue(fog.contains("onDrawBehind {"))
        val banned = listOf("rememberInfiniteTransition", "animate", "layerBackdrop", "Haze", "RenderEffect", ".blur(", "Color(0x")
        banned.forEach { assertFalse("雾面背景禁止 $it", fog.contains(it)) }
    }

    @Test fun lightFrostCardsAreTranslucentWhiteWithTopHighlightRim() {
        val palette = src("GlassPalette.kt")
        val card = body(palette, "fun liquidGlassCardBrush(): Brush", "} else {")
        assertTrue(card.contains("FrostFogTokens.LIGHT_CARD_ALPHA_TOP"))
        assertTrue(card.contains("FrostFogTokens.LIGHT_CARD_ALPHA_BOTTOM"))
        val rim = body(palette, "fun liquidGlassRimBrush(): Brush", "} else {")
        assertTrue("浅色描边是顶部柔白高光", rim.contains("Brush.verticalGradient(") && rim.contains("Color(0xF2FFFFFF)"))
        assertTrue("浅色液态玻璃底色即暖雾白", palette.contains("Bg = Color(FrostFogTokens.LIGHT_BASE_ARGB)"))
    }

    @Test fun frostFogIsBakedOnceIntoSmallBitmapAndEachFrameOnlySamplesOneTexture() {
        val backdrop = src("GlassBackdrop.kt")
        val cache = body(backdrop, "private val FrostFogCacheBlock: CacheDrawScope.() -> DrawResult = {", "/** 在 [w]×[h] 的小位图上画一次雾面")
        val beforeDraw = cache.substringBefore("onDrawBehind {")
        val perFrame = cache.substringAfter("onDrawBehind {")
        assertTrue("烘焙只能在缓存块（尺寸 / 深浅色变化时）进行", beforeDraw.contains("bakeFrostFog(bakeW, bakeH, GlassPalette.frostFogBase(), GlassPalette.frostFogBlobs())"))
        assertTrue(beforeDraw.contains("FrostFogTokens.bakeSize(dstW, dstH)"))
        assertTrue(perFrame.contains("drawImage(baked, srcSize = srcSize, dstSize = dstSize, filterQuality = FilterQuality.Low)"))
        listOf("radialGradient", "drawCircle", "drawRect", "bakeFrostFog(", "ImageBitmap(").forEach {
            assertFalse("每帧回放禁止 $it（只允许 1 次纹理采样）", perFrame.contains(it))
        }
        val bake = body(backdrop, "private fun bakeFrostFog(", "@Composable")
        assertTrue(bake.contains("ImageBitmap(w, h, ImageBitmapConfig.Argb8888)"))
        assertTrue(bake.contains("CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(image), bakeSize)"))
        assertTrue(bake.contains("Brush.radialGradient("))
    }

    @Test fun frostFogLayerIsIsolatedWithoutOffscreenOrBlur() {
        val backdrop = src("GlassBackdrop.kt")
        assertTrue("图层块必须是单例空块（不读状态、不设 alpha）", backdrop.contains("private val FrostFogLayerBlock: GraphicsLayerScope.() -> Unit = {}"))
        val fog = body(backdrop, "fun Modifier.frostFogBackground()", "@Composable")
        listOf("CompositingStrategy.Offscreen", "RenderEffect", "layerBackdrop", "Haze", ".blur(", "fadeVerticalEdges", "rememberInfiniteTransition").forEach {
            assertFalse("雾面图层禁止 $it", fog.contains(it))
        }
    }
}
