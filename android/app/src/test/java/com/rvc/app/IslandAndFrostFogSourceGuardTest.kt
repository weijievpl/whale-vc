package com.rvc.app

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
        assertTrue(host.contains("private fun displayWidthPx(): Int = (laidOutDisplay ?: physicalDisplaySize()).width"))
        val sources = Regex("laidOutDisplay = (\\w+(?:\\(\\))?)").findAll(host).map { it.groupValues[1] }.toSet()
        assertEquals("记下来的也只能是物理屏", setOf("physicalDisplaySize()", "display"), sources)
        assertTrue(host.contains("val display = physicalDisplaySize()\n") || host.contains("val display = physicalDisplaySize()\r\n"))
    }

    @Test fun islandConfigChangeOnlyRecentersWhenThePhysicalDisplayChanges() {
        val host = src("island/FloatingIslandHost.kt")
        val config = body(host, "fun onConfigurationChanged()", "fun resetToSafeAnchor()")
        val gate = config.indexOf("if (!IslandLayoutStabilityPolicy.displayChanged(laidOutDisplay, display)) return")
        val shown = config.indexOf("val window = current ?: return")
        assertTrue("隐藏的岛不得被配置变化重新弹出", gate >= 0 && gate < shown && shown < config.indexOf("attach("))
        assertTrue("物理屏真的变了才重新居中", config.contains("attach(window.kind, window, recenter = true)"))
        assertTrue(body(host, "private fun measureDisplay() {", "private fun measureSafeArea(").contains("laidOutDisplay = physicalDisplaySize()"))
    }

    @Test fun islandLayoutCallbacksUseTheToleranceGate() {
        val host = src("island/FloatingIslandHost.kt")
        val listener = body(host, "addOnLayoutChangeListener {", "return view")
        val sameSize = listener.indexOf("if (right - left == oldRight - oldLeft && bottom - top == oldBottom - oldTop) return@addOnLayoutChangeListener")
        assertTrue("挪窗口也会触发布局回调：大小没变就不理", sameSize in 0 until listener.indexOf("onMeasured(window, "))
        val measured = body(host, "private fun onMeasured(", "private fun onCapsuleMeasured(")
        val canRecenter = measured.indexOf("IslandLayoutStabilityPolicy.canAutoRecenter(anchorWasPersisted, window.moved, collapsed = true)")
        val moved = measured.indexOf("if (!IslandLayoutStabilityPolicy.movedBeyondTolerance(here.x, here.y, target.x, target.y)) return")
        assertTrue(canRecenter in 0 until moved && moved < measured.indexOf("place(window)"))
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

    /** 浅色卡片就是那两档透明度的白雾，页面底色就是暖雾白：直接换上这套外观取颜色来比。 */
    @Test fun lightFrostCardsAreTranslucentWhiteOverTheWarmBase() {
        fun wear(mode: String) {
            val accent = ThemeAccentResolver.resolve(ThemeAccentInputs(skin = "frost", mode = mode, explicitAccent = null, photoColor = null))
            GlassPalette.applyTheme("frost", mode, accent, MaterialDecision(MaterialTier.BALANCED, MaterialTierReason.DEVICE))
        }
        try {
            wear("light")
            assertEquals(Color(FrostFogTokens.LIGHT_BASE_ARGB), GlassPalette.Bg)
            val white = listOf(FrostFogTokens.LIGHT_CARD_ALPHA_TOP, FrostFogTokens.LIGHT_CARD_ALPHA_BOTTOM).map { Color.White.copy(alpha = it) }
            assertEquals(Brush.verticalGradient(white), GlassPalette.liquidGlassCardBrush())
            val day = GlassPalette.liquidGlassRimBrush()
            wear("dark")
            assertNotEquals("深色是另一层雾、另一圈亮边", Brush.verticalGradient(white), GlassPalette.liquidGlassCardBrush())
            assertNotEquals(day, GlassPalette.liquidGlassRimBrush())
        } finally {
            wear("dark")
        }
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
