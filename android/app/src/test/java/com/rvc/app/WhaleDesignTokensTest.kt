/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleTokens
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第四波 8a：字号 7 级、圆角 4 级、.5sp 半档只降不升、WhaleGlyphs 矢量图标、总线首页迁移。 */
class WhaleDesignTokensTest {

    private val root = File("src/main/java")
    private fun source(rel: String) = File(root, "com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun typeAndRadiusScalesAreSevenAndFourLevels() {
        assertEquals(listOf(40f, 28f, 17f, 14f, 13f, 12f, 11f), WhaleTokens.Type.SCALE)
        assertEquals(listOf(10f, 16f, 24f), WhaleTokens.Radius.SCALE.take(3))
        assertEquals(4, WhaleTokens.Radius.SCALE.size)
        assertTrue(WhaleTokens.Radius.pill > WhaleTokens.Radius.large)
        // 旧字号就近收敛：等距取较大一级。
        mapOf(18f to 17f, 16.5f to 17f, 13.5f to 14f, 12.5f to 13f, 11.5f to 12f, 10.5f to 11f, 10f to 11f, 9f to 11f, 64f to 40f)
            .forEach { (old, want) -> assertEquals("$old sp", want, WhaleTokens.Type.snap(old), 0f) }
        WhaleTokens.Type.SCALE.forEach { assertEquals(it, WhaleTokens.Type.snap(it), 0f) }
    }

    /** 存量 .5sp 半档字号基线：只允许下调；新文件一律为 0。 */
    private val halfStepBaseline = mapOf(
        "com/rvc/app/GlassModelHub.kt" to 8,
        "com/rvc/app/GlassModelScreen.kt" to 3,
        "com/rvc/app/GlassOfflineConvert.kt" to 7,
        "com/rvc/app/GlassRackScreen.kt" to 10,
        "com/rvc/app/GlassSettingsScreen.kt" to 21,
        "com/rvc/app/GlassVmicScreen.kt" to 10,
        "com/rvc/app/GlassVoicePlazaSection.kt" to 3,
        "com/rvc/app/GlassWidgets.kt" to 4,
        "com/rvc/app/OnboardingScreen.kt" to 1,
        "com/rvc/app/island/IslandConsole.kt" to 3,
        "com/rvc/app/ui/design/WhaleControlRows.kt" to 3,
        "com/rvc/app/ui/design/WhaleSectionHeader.kt" to 1,
    )

    @Test
    fun halfStepFontSizesOnlyShrink() {
        val halfStep = Regex("\\b\\d+\\.5f?\\.sp\\b")
        val violations = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .mapNotNull { file ->
                val path = file.relativeTo(root).invariantSeparatorsPath
                val count = halfStep.findAll(file.readText()).count()
                val max = halfStepBaseline[path] ?: 0
                if (count > max) "$path $count/$max" else null
            }.toList()
        assertTrue("新代码只用 7 级字号，不得新增 .5sp 半档：$violations", violations.isEmpty())
    }

    @Test
    fun glyphsAreValidVectorsCoveringTheFragileUnicodeCharacters() {
        val view = 0f..WhaleGlyph.VIEWPORT
        WhaleGlyph.values().forEach { glyph ->
            assertTrue("${glyph.name} 不能为空", glyph.lines.isNotEmpty() || glyph.circles.isNotEmpty())
            glyph.lines.forEach { pts ->
                assertTrue("${glyph.name} 折线坐标成对", pts.size % 2 == 0 && pts.size >= (if (glyph.filled) 6 else 4))
                assertTrue("${glyph.name} 坐标在视口内", pts.all { it in view })
            }
            glyph.circles.forEach { c ->
                assertEquals(3, c.size)
                assertTrue(c[2] > 0f && c[0] - c[2] >= 0f && c[0] + c[2] <= WhaleGlyph.VIEWPORT)
            }
        }
        val covered = WhaleGlyph.values().map { it.replaces }.toSet()
        assertEquals("每个图标只替代一个字符", WhaleGlyph.values().size, covered.size)
        assertTrue(covered.containsAll(listOf("⌕", "✓", "⋯", "▶", "■", "＋", "〰")))
        val icon = File(root, "com/rvc/app/ui/design/WhaleGlyphs.kt").readText()
        assertTrue("路径按尺寸缓存", icon.contains(".drawWithCache {") && icon.contains("onDrawBehind {"))
        assertTrue("无说明时对读屏隐藏", icon.contains("Modifier.clearAndSetSemantics { }"))
    }

    @Test
    fun busHomeUsesTheNewTokensGlyphsAndSharedSwitch() {
        val bus = source("GlassBusScreen.kt")
        assertFalse("总线首页不再写字号字面量", Regex("fontSize = \\d").containsMatchIn(bus))
        assertTrue(bus.contains("fontSize = WhaleType."))
        assertFalse(bus.contains("RoundedCornerShape(6.dp)"))
        val ear = bus.substringAfter("// ---- 耳返一键开关 ----").substringBefore("// ---- 横向音色速切条")
        assertTrue("耳返统一用 GlassSwitch", ear.contains("GlassSwitch(on = earbackEnabled, onChange = { toggleEarback() })"))
        assertTrue("开关对读屏隐藏，整行是唯一开关", ear.contains("Box(Modifier.clearAndSetSemantics { }) {"))
        assertFalse("不再用文字「开 / 关」胶囊", ear.contains("GlassPalette.busToggleStateInk("))
        assertTrue(source("GlassPageHeader.kt").contains("trailingGlyph = com.rvc.app.ui.design.WhaleGlyph.FORWARD,"))
        assertFalse(source("GlassPageHeader.kt").contains("trailing = \"›\""))
    }
}
