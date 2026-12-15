package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/** 液态玻璃浅色多彩雾面背景与半透明白卡的纯数值回归（生产类 [FrostFogTokens]）。 */
class FrostFogTokensTest {
    private fun r(argb: Long) = ((argb shr 16) and 0xFF).toInt()
    private fun g(argb: Long) = ((argb shr 8) and 0xFF).toInt()
    private fun b(argb: Long) = (argb and 0xFF).toInt()

    private fun linear(c: Double): Double {
        val v = c / 255.0
        return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(rgb: DoubleArray) = 0.2126 * linear(rgb[0]) + 0.7152 * linear(rgb[1]) + 0.0722 * linear(rgb[2])
    private fun rgb(argb: Long) = doubleArrayOf(r(argb).toDouble(), g(argb).toDouble(), b(argb).toDouble())
    private fun over(top: DoubleArray, alpha: Double, bottom: DoubleArray) =
        DoubleArray(3) { alpha * top[it] + (1 - alpha) * bottom[it] }

    private fun contrast(a: DoubleArray, b: DoubleArray): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    @Test fun fogOnlyForLiquidGlassWithoutCustomPhoto() {
        assertTrue(FrostFogTokens.enabled("frost", hasCustomPhoto = false))
        assertFalse("自定义照片优先", FrostFogTokens.enabled("frost", hasCustomPhoto = true))
        assertFalse(FrostFogTokens.enabled("clay", hasCustomPhoto = false))
        assertFalse(FrostFogTokens.enabled("eng", hasCustomPhoto = false))
    }

    @Test fun lightFogIsWarmFogWhiteWithCoralIceBlueLavenderMint() {
        val base = FrostFogTokens.LIGHT_BASE_ARGB
        assertTrue("雾白底要足够亮", luminance(rgb(base)) > 0.85)
        assertTrue("暖调：红 > 蓝", r(base) > b(base))
        val blobs = FrostFogTokens.LIGHT_BLOBS
        assertEquals(4, blobs.size)
        val (coral, ice, lavender, mint) = blobs.map { it.argb }
        assertTrue("珊瑚桃：红最强", r(coral) > g(coral) && r(coral) > b(coral))
        assertTrue("天空冰蓝：蓝最强且偏青", b(ice) > r(ice) && b(ice) > g(ice) && g(ice) > r(ice))
        assertTrue("薰衣草：蓝最强且偏紫", b(lavender) > g(lavender) && r(lavender) > g(lavender))
        assertTrue("薄荷：绿最强", g(mint) > r(mint) && g(mint) > b(mint))
    }

    @Test fun darkFogIsDeepSubtleAurora() {
        val blobs = FrostFogTokens.DARK_BLOBS
        assertEquals(4, blobs.size)
        blobs.forEach { blob ->
            assertTrue("深色柔光必须克制：${blob.alpha}", blob.alpha in 0.05f..0.30f)
            assertTrue("深色柔光必须是深色相", luminance(rgb(blob.argb)) < 0.25)
        }
    }

    @Test fun blobsAreStaticAndSpreadAcrossFourQuadrants() {
        listOf(FrostFogTokens.LIGHT_BLOBS, FrostFogTokens.DARK_BLOBS).forEach { blobs ->
            blobs.forEach { blob ->
                assertTrue(blob.cx in -0.05f..1.05f && blob.cy in -0.05f..1.05f)
                assertTrue(blob.radius in 0.30f..0.60f)
                assertTrue(blob.alpha > 0f && blob.alpha <= 0.55f)
            }
            val quadrants = blobs.map { (if (it.cx < 0.5f) 0 else 1) + (if (it.cy < 0.5f) 0 else 2) }.toSet()
            assertEquals("四团柔光各占一个象限，不扎堆", setOf(0, 1, 2, 3), quadrants)
        }
    }

    @Test fun lightFrostCardAlphaWithinSpec() {
        val top = FrostFogTokens.LIGHT_CARD_ALPHA_TOP
        val bottom = FrostFogTokens.LIGHT_CARD_ALPHA_BOTTOM
        assertTrue(bottom >= 0.68f && top <= 0.76f && bottom <= top)
    }

    @Test fun inkStaysReadableOnLightFrostCardOverStrongestGlow() {
        // GlassPalette.applyTheme 浅色正文 Ink / 三级灰 Ink3。
        val ink = rgb(0xFF111521)
        val ink3 = rgb(0xFF636D82)
        val white = doubleArrayOf(255.0, 255.0, 255.0)
        val base = rgb(FrostFogTokens.LIGHT_BASE_ARGB)
        FrostFogTokens.LIGHT_BLOBS.forEach { blob ->
            // 最坏处：柔光圆心（峰值透明度）+ 卡片最透的底部。
            val fog = over(rgb(blob.argb), blob.alpha.toDouble(), base)
            val card = over(white, FrostFogTokens.LIGHT_CARD_ALPHA_BOTTOM.toDouble(), fog)
            assertTrue("正文需 ≥ 7:1", contrast(ink, card) >= 7.0)
            assertTrue("三级灰需 ≥ 4.5:1", contrast(ink3, card) >= 4.5)
        }
    }

    @Test fun bakeSizeKeepsShortSideAt96AndPreservesAspect() {
        assertEquals(96 to 213, FrostFogTokens.bakeSize(1440, 3200))
        assertEquals(213 to 96, FrostFogTokens.bakeSize(3200, 1440))
        val (w, h) = FrostFogTokens.bakeSize(1080, 2400)
        assertEquals(96, w)
        assertEquals(2400.0 / 1080.0, h.toDouble() / w, 0.02)
    }

    @Test fun bakeSizeCapsLongSideAndNeverUpscalesTinyCanvas() {
        assertEquals(96 to 256, FrostFogTokens.bakeSize(1080, 4000))
        assertEquals(50 to 80, FrostFogTokens.bakeSize(50, 80))
        assertEquals(96 to 96, FrostFogTokens.bakeSize(1200, 1200))
    }

    @Test fun bakeSizeClampsDegenerateCanvasToOnePixel() {
        assertEquals(1 to 1, FrostFogTokens.bakeSize(0, 0))
        assertEquals(1 to 1, FrostFogTokens.bakeSize(-5, 1))
        val (w, h) = FrostFogTokens.bakeSize(0, 2400)
        assertTrue(w >= 1 && h >= 1 && h <= FrostFogTokens.BAKE_MAX_LONG_SIDE_PX)
    }
}
