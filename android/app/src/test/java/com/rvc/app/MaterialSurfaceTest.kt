/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import com.rvc.app.ui.design.WhaleDynamicPalettePolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-121：三档真的各画各的，而且重组时不白白重建。直接在 JVM 上拼出真的修饰符来比。 */
class MaterialSurfaceTest {

    private val skins = listOf("frost", "clay", "eng")
    private val modes = listOf("light", "dark")
    private val shape = RoundedCornerShape(24.dp)

    private fun wear(tier: MaterialTier, skin: String = "frost", mode: String = "light") {
        val accent = ThemeAccentResolver.resolve(ThemeAccentInputs(skin = skin, mode = mode, explicitAccent = null, photoColor = null))
        GlassPalette.applyTheme(skin, mode, accent, MaterialDecision(tier, MaterialTierReason.DEVICE))
    }

    private fun everyLook(check: (String) -> Unit) {
        for (tier in MaterialTier.entries) for (skin in skins) for (mode in modes) {
            wear(tier, skin, mode)
            check("$tier / $skin / $mode")
        }
    }

    @After fun backToDefault() = wear(MaterialTier.BALANCED, mode = "dark")

    /**
     * 重组会把卡片的修饰符从头拼一遍。拼出来的按值相等，Compose 才认得「没变」，沿用上一次的画笔、路径与图层；
     * 只要里面混进一个每次新建的对象，整张卡就会跟着每次重组重画。
     */
    @Test fun rebuildingACardChangesNothing() {
        val source = MutableInteractionSource()
        val fading = mutableStateOf(Color.Black)
        everyLook { look ->
            val pieces: List<() -> Modifier> = listOf(
                { Modifier.whaleGroupSurface() },
                { Modifier.materialEdge(shape, rim = 1.dp) },
                { Modifier.materialPress(shape, source, rim = 1.dp) },
                { Modifier.materialShadow(8.dp, shape, Color.Black) },
                { Modifier.isolateRedraw() },
                { Modifier.fadingRim(shape, 1.dp, fading) },
                { Modifier.primaryCoralSurface(shape) },
                { Modifier.heroCtaSurface(running = true, fault = true, shape = shape) },
                { Modifier.claySculptedSurface(shape, accentRim = GlassPalette.Primary) },
                { Modifier.engPanelSurface(shape, isHero = true) },
                { Modifier.busHeroGlow(240f) },
                { Modifier.frostFogBackground() },
            )
            pieces.forEachIndexed { index, piece -> assertEquals("$look 第 $index 种表面", piece(), piece()) }
        }
    }

    @Test fun aRealChangeStillGetsThrough() {
        wear(MaterialTier.HIGH)
        val light = Modifier.whaleGroupSurface()
        assertNotEquals(Modifier.materialEdge(shape), Modifier.materialEdge(shape, rim = 1.dp))
        assertNotEquals(Modifier.busHeroGlow(240f), Modifier.busHeroGlow(200f))
        assertNotEquals(Modifier.materialPress(shape, MutableInteractionSource()), Modifier.materialPress(shape, MutableInteractionSource()))
        wear(MaterialTier.HIGH, mode = "dark")
        assertNotEquals("切到深色要换一套", light, Modifier.whaleGroupSurface())
    }

    /** 高光与按压微光只有旗舰档有：均衡和纯平原样返回，一个节点都不多挂。 */
    @Test fun onlyTheTopTierAddsLight() {
        val source = MutableInteractionSource()
        everyLook { look ->
            if (GlassPalette.material.tier == MaterialTier.HIGH) {
                assertNotEquals(look, Modifier, Modifier.materialEdge(shape))
                assertNotEquals(look, Modifier, Modifier.materialPress(shape, source))
            } else {
                assertSame(look, Modifier, Modifier.materialEdge(shape))
                assertSame(look, Modifier, Modifier.materialPress(shape, source))
            }
        }
    }

    /** 投影要多建一层，雾面要多铺一整屏：纯平档都不要。 */
    @Test fun theFlatTierBuildsNoShadowAndNoGlow() {
        val lift = mutableStateOf(8.dp)
        everyLook { look ->
            assertSame("高度为零就不投影：$look", Modifier, Modifier.materialShadow(0.dp, shape, Color.Black))
            if (GlassPalette.material.tier == MaterialTier.LOW) {
                assertSame(look, Modifier, Modifier.materialShadow(8.dp, shape, Color.Black))
                assertSame("会渐变的投影也一样：$look", Modifier, Modifier.materialShadow(lift, shape, Color.Black))
                assertSame(look, Modifier, Modifier.busHeroGlow(240f))
                assertEquals("三套材质都是同一种实色卡", Modifier.flatPanel(shape, GlassPalette.LineStrong), Modifier.claySculptedSurface(shape))
                assertEquals(Modifier.flatPanel(shape, GlassPalette.LineStrong), Modifier.engPanelSurface(shape))
            } else {
                assertNotEquals(look, Modifier, Modifier.materialShadow(8.dp, shape, Color.Black))
                assertNotEquals(look, Modifier, Modifier.materialShadow(lift, shape, Color.Black))
                assertNotEquals(look, Modifier, Modifier.busHeroGlow(240f))
            }
        }
    }

    /** 均衡档就是升级前的样子：液态玻璃仍是渐变卡面，只有纯平档才退成实色。 */
    @Test fun balancedKeepsTheGlass() {
        wear(MaterialTier.BALANCED)
        assertEquals(GlassPalette.liquidGlassCardBrush(), GlassPalette.groupSurfaceBrush())
        wear(MaterialTier.HIGH)
        assertEquals(GlassPalette.liquidGlassCardBrush(), GlassPalette.groupSurfaceBrush())
        wear(MaterialTier.LOW)
        assertNotEquals(GlassPalette.liquidGlassCardBrush(), GlassPalette.groupSurfaceBrush())
        wear(MaterialTier.LOW, mode = "dark")
        val flat = GlassPalette.liquidCapsuleBaseBrush()
        wear(MaterialTier.BALANCED, mode = "dark")
        assertNotEquals("底栏的提亮顶沿也收掉", flat, GlassPalette.liquidCapsuleBaseBrush())
    }

    /** 页面底与卡片底在每套外观里都不是同一个颜色，浅色卡片不描边也看得出边界。 */
    @Test fun cardsStandOutFromThePageInEverySkin() = everyLook { look ->
        assertNotEquals(look, GlassPalette.Bg, GlassPalette.Surface)
    }

    // ---------------------------------------------------------------- 字还看得清

    private fun assertReads(what: String, ink: Color, back: Color, rounding: Double = 0.0) {
        val ratio = WhaleDynamicPalettePolicy.contrastRatio(ink.toArgb(), back.toArgb())
        assertTrue("$what 只有 ${"%.3f".format(ratio)}:1", ratio >= WhaleDynamicPalettePolicy.TEXT_CONTRAST - rounding)
    }

    /** 柔光带落在内边距里；就算字正好压在最浓的那一行，三级灰也还读得清。 */
    @Test fun textReadsEvenOnTheBrightestLineOfTheEdge() {
        for (mode in modes) {
            wear(MaterialTier.HIGH, mode = mode)
            for (band in listOf(GlassPalette.materialSheen(), GlassPalette.materialShade())) {
                val back = band.compositeOver(GlassPalette.Surface)
                for (ink in listOf(GlassPalette.Ink, GlassPalette.Ink2, GlassPalette.Ink3)) assertReads("$mode 卡片边上的字", ink, back)
            }
        }
    }

    /**
     * 纯平档的底栏没有提亮顶沿：背后就算正好是纯黑或纯白的内容，选中与未选中的标签也都读得清。
     * 选中色是压着 4.5:1 推导出来的，两层半透明各取整一次会差出 0.01 左右，这里给它留 0.02。
     */
    @Test fun flatBarLabelsRead() {
        for (skin in skins) for (mode in modes) {
            wear(MaterialTier.LOW, skin, mode)
            val light = mode == "light"
            val bar = GlassPalette.Surface.copy(alpha = FloatingBarGeometry.capsuleAlpha(light)).compositeOver(if (light) Color.Black else Color.White)
            assertReads("$skin $mode 底栏标签", GlassPalette.Ink2, bar)
            assertReads("$skin $mode 底栏选中标签", GlassPalette.bottomNavSelectedTint(), GlassPalette.primarySoft().compositeOver(bar), rounding = 0.02)
        }
    }
}
