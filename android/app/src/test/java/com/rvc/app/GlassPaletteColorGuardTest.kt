/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 色值统一收口（PR-D2a）：所有 UI 颜色只能定义在 GlassPalette.kt。
 *  1. GlassPalette.kt 之外 `Color(0x` 必须为 0（硬红线）。
 *  2. 存量的 ARGB 整数字面量与 Color.White/Black 按文件基线计数，只减不增（棘轮）。
 *  3. 主题只有一个写入口：GlassPalette.applyTheme 仅由 GlassAppShell 调用一次。
 */
class GlassPaletteColorGuardTest {
    private fun javaRoot(): File = listOf(File("src/main/java"), File("app/src/main/java"), File("android/app/src/main/java"))
        .firstOrNull { it.isDirectory } ?: error("missing src/main/java")

    private fun composeSources(): Map<String, String> = javaRoot().walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .associate { it.relativeTo(javaRoot()).invariantSeparatorsPath to it.readText() }

    private val palettePath = "com/rvc/app/GlassPalette.kt"

    /** 存量基线（hex 字面量数 to Color.White/Black 数）。只允许下调，任何上调或新文件都会失败。 */
    private val baseline: Map<String, Pair<Int, Int>> = mapOf(
        "com/rvc/app/AudioExperiencePanel.kt" to (0 to 0),
        "com/rvc/app/GlassActionButton.kt" to (0 to 0),
        "com/rvc/app/GlassAppShell.kt" to (0 to 0),
        "com/rvc/app/GlassBackdrop.kt" to (0 to 8),
        "com/rvc/app/GlassBusScreen.kt" to (0 to 0),
        "com/rvc/app/GlassDesignSystem.kt" to (0 to 1),
        "com/rvc/app/GlassOfflineConvert.kt" to (0 to 0),
        "com/rvc/app/GlassRackScreen.kt" to (0 to 0),
        "com/rvc/app/GlassSettingsScreen.kt" to (0 to 0),
        "com/rvc/app/GlassVmicScreen.kt" to (0 to 0),
        "com/rvc/app/GlassWidgets.kt" to (0 to 3),
        "com/rvc/app/island/IslandConsole.kt" to (0 to 0),
        "com/rvc/app/ui/design/WhaleDynamicPalette.kt" to (10 to 0),
        "com/rvc/app/ui/design/WhaleGlassCard.kt" to (0 to 7),
        "com/rvc/app/ui/design/WhaleStatusPill.kt" to (4 to 0),
        "com/rvc/app/ui/design/WhaleTitaniumEasterEgg.kt" to (0 to 1),
    )

    private val hexLiteral = Regex("0x[0-9A-Fa-f]{8}")
    private val whiteBlack = Regex("Color\\.(White|Black)\\b")

    @Test fun noRawColorConstructorOutsideGlassPalette() {
        val hits = composeSources().filterKeys { it != palettePath }
            .filterValues { it.contains("Color(0x") }.keys
        assertTrue("GlassPalette.kt 之外禁止裸 Color(0x...)：$hits", hits.isEmpty())
    }

    @Test fun rawArgbLiteralsAndWhiteBlackOnlyShrink() {
        val violations = composeSources()
            .filterKeys { it != palettePath }
            .filterValues { it.contains("androidx.compose.ui.graphics") }
            .mapNotNull { (path, text) ->
                val hex = hexLiteral.findAll(text).count()
                val wb = whiteBlack.findAll(text).count()
                val (maxHex, maxWb) = baseline[path] ?: (0 to 0)
                if (hex > maxHex || wb > maxWb) "$path hex=$hex/$maxHex white|black=$wb/$maxWb" else null
            }
        assertTrue("新增颜色必须定义在 GlassPalette.kt 并适配深浅色：$violations", violations.isEmpty())
    }

    @Test fun themeHasExactlyOneWriter() {
        val src = composeSources()
        val callers = src.filterValues { it.contains("GlassPalette.applyTheme(") }.keys
        assertEquals(setOf("com/rvc/app/GlassAppShell.kt"), callers)
        assertEquals(1, Regex(Regex.escape("GlassPalette.applyTheme(")).findAll(src.getValue("com/rvc/app/GlassAppShell.kt")).count())
        val legacy = src.filterValues { t -> listOf("applySkin(", "setThemePrimary(", "GlassPalette.updateAccent(").any { t.contains(it) } }.keys
        assertTrue("旧的多处主色写口不得复活：$legacy", legacy.isEmpty())
        assertEquals("只换强调色也只有外壳的过渡在用", setOf("com/rvc/app/LookFade.kt"), src.filterValues { it.contains("GlassPalette::tint") || it.contains("GlassPalette.tint(") }.keys)
    }

    /** T-121：换音色不改任何控件的颜色。跟着角色渐变的那支取色早就没有画面在用，却让整个外壳每次换音色都重组 700ms，已撤掉。 */
    @Test fun roleColoursNeverReachTheControls() {
        val src = composeSources()
        for (gone in listOf("CoverAccent", "animatedAccent", "Aurora(", "accentForRole(", "accentSwatches(")) {
            assertEquals("撤掉的角色取色与固定色板不得复活：$gone", emptySet<String>(), src.filterValues { it.contains(gone) }.keys)
        }
        assertEquals(
            "渐变条的颜色只由它自己、取名的地方、换色的过渡和色板用，不会流到别的控件上",
            setOf("com/rvc/app/AccentBar.kt", "com/rvc/app/AccentTide.kt", "com/rvc/app/SettingsLayout.kt", "com/rvc/app/GlassPalette.kt"),
            src.filterValues { it.contains("import com.rvc.app.theme.AccentHue\n") || it.contains("import com.rvc.app.theme.AccentHue\r\n") }.keys,
        )
        assertEquals("色板从色带上取的只有徽章色，也只有徽章在用", setOf("com/rvc/app/VoiceBadge.kt"), src.filterValues { it.contains("GlassPalette.badgeTone(") }.keys)
    }

    @Test fun shellResolvesAccentThroughResolverOnly() {
        val shell = composeSources().getValue("com/rvc/app/GlassAppShell.kt")
        assertTrue(shell.contains("ThemeAccentResolver.resolve("))
        assertTrue(!shell.contains("rememberWhaleDynamicPalette("))
        assertTrue(!shell.contains("0xFFEC6A4A"))
    }
}
