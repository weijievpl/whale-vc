/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.island.IslandConsoleLayout
import com.rvc.app.theme.AccentHue
import com.rvc.app.ui.design.WhaleDynamicPalettePolicy as Policy
import com.rvc.app.ui.liquid.BarLensPolicy
import com.rvc.app.ui.liquid.veilAt
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 【T-111】六套外观（液态玻璃 / 哑光 / 工程 × 浅 / 深）的文字对比度。
 * 基础色从 GlassPalette.applyTheme 的源码里读出来，再跑真实的推导函数：改动任何一个色值都会重新计算。
 */
class ThemeInkContrastTest {

    private val palette = File("src/main/java/com/rvc/app/GlassPalette.kt").readText().replace("\r\n", "\n")

    private inner class Theme(val skin: String, val light: Boolean, private val tokens: Map<String, Int>) {
        val label = "$skin/${if (light) "浅" else "深"}"
        operator fun get(token: String): Int = tokens.getValue(token)
        val primary: Int = ThemeAccentResolver.skinDefaultPrimary(skin, light)
        val surfaces = intArrayOf(this["Surface"], this["Bg"])
        val neutralButton: Int = Policy.blendArgb(this["Surface"], this["Ink"], alphaOf("neutralFill", light))
        /** T-119：总线主卡上会写字的底色，与 GlassPalette.heroTextBacks 同一组。 */
        val heroBacks: List<Int> = heroSurfaces[skin to light] ?: listOf(Policy.blendArgb(this["Surface"], waveEnd(light), GlassPalette.HERO_GLOW_SOFT_ALPHA))
        /** T-119：启动失败恢复卡，以及它上面按钮的中性底。 */
        val failure: Int = Policy.blendArgb(this["Surface"], this["Danger"], failureAlpha)
        val failureButton: Int = Policy.blendArgb(failure, this["Ink"], alphaOf("neutralFill", light))
        val inkSurfaces: IntArray = surfaces + heroBacks
        /** 与 applyTheme 传给推导函数的同一组「只写字」的底。 */
        val plain: IntArray = intArrayOf(neutralButton, failure, failureButton) +
            (if (skin == "frost") FrostFogTokens.peakArgbs(light, this["Bg"]) else IntArray(0))
        val well: Int = over(wells.getValue(skin to light), this["Surface"])
        fun ink(tone: Int): Int = Policy.readableInkArgb(tone, inkSurfaces, plain)
    }

    private val wells: Map<Pair<String, Boolean>, Int> = run {
        val body = palette.substringAfter("fun wellBackground(): Color = when {").substringBefore("\n    }")
        val values = Regex("Color\\(0x([0-9A-F]{8})\\)").findAll(body).map { it.groupValues[1].toLong(16).toInt() }.toList()
        assertEquals("内凹槽应当正好六个色值", 6, values.size)
        listOf("clay" to true, "clay" to false, "eng" to true, "eng" to false, "frost" to true, "frost" to false).zip(values).toMap()
    }

    /** 哑光 / 工程主卡自己的渐变色，从源码读；液态玻璃没有登记，用卡片底叠淡光。 */
    private val heroSurfaces: Map<Pair<String, Boolean>, List<Int>> = listOf("clay" to "claySurfaceColors", "eng" to "engSurfaceColors").flatMap { (skin, name) ->
        val lists = Regex("(?m)listOf\\((.*)\\)$").findAll(palette.substringAfter("fun $name(): List<Color> = ").substringBefore("\n    }\n")).map { m ->
            Regex("Color(?:\\(0x([0-9A-F]{8})\\)|\\.White)").findAll(m.groupValues[1]).map { c -> c.groupValues[1].ifEmpty { "FFFFFFFF" }.toLong(16).toInt() }.toList()
        }.toList()
        assertEquals("$name 应当正好浅 / 深两组", 2, lists.size)
        listOf((skin to true) to lists[0], (skin to false) to lists[1])
    }.toMap()

    private fun waveEnd(light: Boolean): Int =
        checkNotNull(Regex("fun waveOutputEnd\\(\\): Color = if \\([^\\n]*?\\) Color\\(0x([0-9A-F]{8})\\) else Color\\(0x([0-9A-F]{8})\\)").find(palette))
            .groupValues[if (light) 1 else 2].toLong(16).toInt()

    private val failureAlpha: Float =
        checkNotNull(Regex("fun failureSurface\\(\\): Color = Danger\\.copy\\(alpha = (\\.\\d+)f\\)\\.compositeOver\\(Surface\\)").find(palette)).groupValues[1].toFloat()

    private val themes: List<Theme> = run {
        val body = palette.substringAfter("fun applyTheme(").substringBefore("Primary = Color(accent.primary)")
        val (baseLight, baseDark) = lightAndDark(body)
        val fogBase = assignments(block(body, "if (s == \"frost\" && light) {"))
        listOf("frost", "clay", "eng").flatMap { skin ->
            val (ownLight, ownDark) = if (skin == "frost") fogBase to emptyMap<String, Int>() else lightAndDark(block(body, "if (s == \"$skin\") {"))
            listOf(Theme(skin, true, baseLight + ownLight), Theme(skin, false, baseDark + ownDark))
        }
    }

    private fun lightAndDark(text: String): Pair<Map<String, Int>, Map<String, Int>> {
        val light = block(text, "if (light) {")
        return assignments(light) to assignments(block(text.substringAfter(light), "else {"))
    }

    private fun block(text: String, opening: String): String {
        val at = text.indexOf(opening)
        assertTrue("applyTheme 里找不到 $opening", at >= 0)
        val from = at + opening.length
        var depth = 1
        for (i in from until text.length) {
            if (text[i] == '{') depth++
            if (text[i] == '}' && --depth == 0) return text.substring(from, i)
        }
        error("花括号不配平：$opening")
    }

    private fun assignments(text: String): Map<String, Int> =
        Regex("\\b([A-Z]\\w*) = Color(?:\\(0x([0-9A-F]{8})\\)|(\\.White)|\\(FrostFogTokens\\.LIGHT_BASE_ARGB\\))").findAll(text).associate { m ->
            val (name, hex, white) = m.destructured
            name to when {
                hex.isNotEmpty() -> hex.toLong(16).toInt()
                white.isNotEmpty() -> WHITE
                else -> FrostFogTokens.LIGHT_BASE_ARGB.toInt()
            }
        }

    /** `fun name(): Color = X.copy(alpha = if (浅) .06f else .10f)` 里的两档透明度。 */
    private fun alphaOf(name: String, light: Boolean): Float {
        val m = Regex("fun $name\\(\\): Color = \\w+\\.copy\\(alpha = if \\([^\\n]*?\\) (\\.\\d+)f else (\\.\\d+)f\\)").find(palette)
        return checkNotNull(m) { "GlassPalette 里 $name 的写法变了" }.groupValues[if (light) 1 else 2].toFloat()
    }

    private fun over(argb: Int, base: Int): Int = Policy.blendArgb(base, argb, (argb ushr 24) / 255f)

    private fun assertReads(what: String, ink: Int, back: Int, minimum: Double = Policy.TEXT_CONTRAST) {
        val ratio = Policy.contrastRatio(ink, back)
        assertTrue("$what：${"%08X".format(ink)} 压在 ${"%08X".format(back)} 上只有 ${"%.2f".format(ratio)}:1", ratio >= minimum)
    }

    private fun assertInkReadsEverywhere(theme: Theme, name: String, tone: Int) {
        val ink = theme.ink(tone)
        val washed = theme.inkSurfaces.map { Policy.blendArgb(it, tone, Policy.INK_WASH_ALPHA) }
        (theme.inkSurfaces.toList() + washed + theme.plain.toList()).forEach { assertReads("${theme.label} $name", ink, it) }
    }

    @Test fun allSixAppearancesAreParsed() {
        assertEquals(6, themes.map { it.label }.toSet().size)
        assertEquals("六套页面底色互不相同，说明没有读串", 6, themes.map { it["Bg"] }.toSet().size)
    }

    /** 就绪 / 运行 / 警告 / 失败 / 进行中 / 主色：小字在卡片、页面、雾面柔光、中性按钮、同色柔底和内凹槽上都读得清。 */
    @Test fun smallTonedTextReadsOnEveryBackdrop() {
        for (theme in themes) {
            val tones = mapOf("主色" to theme.primary) + listOf("Ok", "Warn", "Danger", "Info").associateWith { theme[it] }
            for ((name, tone) in tones) {
                assertInkReadsEverywhere(theme, name, tone)
                assertReads("${theme.label} $name（内凹槽）", theme.ink(tone), theme.well)
            }
        }
        // 主色的字色拖着换颜色时要单独重算，写在共用的那个函数里；inkOf 就是 readableInk 带上这一身的底。
        assertEquals("五种字色都走同一个推导", 5, Regex("(Primary|Ok|Warn|Danger|Info)Ink = (?:inkOf|readableInk)\\(").findAll(palette).count())
        assertTrue(palette.contains("fun inkOf(tone: Color): Color = readableInk(tone, surfaces, plain, panes)"))
    }

    /** 用户可以自选任何主色：浅黄、薄荷、纯白、近黑都不能让「展开」「保存」这类小字消失。 */
    @Test fun anyAccentTheUserPicksStaysReadable() {
        for (theme in themes) for (accent in CUSTOM_ACCENTS) assertInkReadsEverywhere(theme, "自选主色", accent)
    }

    /** T-129：渐变条上的每一格，再加上旧版本的六种颜色，在六套外观里当小字用都 ≥ 4.5:1；压在上面的按钮字也读得清。 */
    @Test fun everyAccentOnTheSettingsPageReads() {
        val band = (0..AccentHue.SLOTS).map { AccentHue.argbAt(it * AccentHue.STEP) }
        for (accent in band + OLD_PRESETS) {
            for (theme in themes) assertInkReadsEverywhere(theme, "可选强调色", accent)
            val small = Policy.bestOnColorArgb(accent)
            assertReads("主色底上的小字与图标", small, accent)
            val label = Policy.largeTextOnAccentArgb(accent, small)
            assertReads("一键变声顶端", label, accent, Policy.LARGE_TEXT_CONTRAST)
            assertReads("一键变声底端", label, Policy.blendArgb(accent, 0xFF7A1E0A.toInt(), .18f), Policy.LARGE_TEXT_CONTRAST)
        }
        for (accent in band) {
            assertEquals("渐变条上的颜色和珊瑚一样压白字，主按钮不会忽白忽黑", WHITE, Policy.largeTextOnAccentArgb(accent, Policy.bestOnColorArgb(accent)))
            // 浅色哑光的卡片本身偏暗，图形在那里只有 2.6:1 左右；字不受影响，上面已经逐格验过。
            for (theme in themes.filterNot { it.skin == "clay" && it.light }) {
                assertReads("${theme.label} 卡片上的开关、滑杆与图标", accent, theme["Surface"], Policy.LARGE_TEXT_CONTRAST)
            }
        }
        assertTrue(palette.contains("            val surfaces = inkSurfaces()\n            val plain = inkPlain()\n"))
    }

    @Test fun tonesThatAlreadyReadAreLeftExactlyAsDesigned() {
        for (theme in themes.filterNot { it.light }) for (tone in listOf("Ok", "Warn")) {
            assertEquals("${theme.label} $tone 本来就够清楚，不应改动", theme[tone], theme.ink(theme[tone]))
        }
    }

    /** T-119：主卡（音色名、档位、状态标签、波形图例）与启动失败恢复卡，正文 / 二级灰 / 中性标签在六套皮肤里都 ≥ 4.5:1。 */
    @Test fun heroAndFailureCardTextReads() {
        for (theme in themes) {
            for (back in theme.heroBacks + theme["Surface"]) {
                assertReads("${theme.label} 主卡正文", theme["Ink"], back, 7.0)
                assertReads("${theme.label} 主卡二级灰", theme["Ink2"], back)
                assertReads("${theme.label} 主卡中性标签", theme["Ink2"], Policy.blendArgb(back, theme["Ink"], alphaOf("neutralFill", theme.light)))
            }
            for (back in listOf(theme.failure, theme.failureButton)) {
                assertReads("${theme.label} 恢复卡正文", theme["Ink"], back, 7.0)
                assertReads("${theme.label} 恢复卡标题", theme.ink(theme["Danger"]), back)
                for (accent in listOf(theme.primary) + CUSTOM_ACCENTS) assertReads("${theme.label} 恢复卡按钮", theme.ink(accent), back)
            }
        }
        assertTrue("推导用的底与主卡真正画的底同源", palette.contains("intArrayOf(Surface.toArgb(), Bg.toArgb()) + heroTextBacks().map { it.toArgb() }"))
        assertTrue(palette.contains("else -> listOf(heroGlowSoft().compositeOver(Surface))"))
        assertTrue("哑光 / 工程的文字区不染色", palette.contains("copy(alpha = if (skin == \"frost\") HERO_GLOW_SOFT_ALPHA else 0f)"))
        // 主卡上的小字不用三级灰（它在液态玻璃主卡上只有 3.2～4.5:1）；那枚箭头是图形，不是字。
        val bus = File("src/main/java/com/rvc/app/GlassBusScreen.kt").readText().replace("\r\n", "\n")
        val hero = bus.substringAfter("BusFailureCard(").substringBefore("T-119：声音调节")
        assertEquals(1, hero.split("GlassPalette.Ink3").size - 1)
        val scope = File("src/main/java/com/rvc/app/GlassWidgets.kt").readText().substringAfter("fun WaveCanvas(").substringBefore("fun levelToDb(")
        assertEquals("示波区图例不用三级灰", 0, scope.split("GlassPalette.Ink3").size - 1)
    }

    /**
     * T-120：底栏胶囊微透。就算背后正好是纯黑（浅色）或纯白（深色）的内容，标签仍 ≥ 4.5:1、图标 ≥ 3:1；
     * 选中项还压着一枚水滴，任何强调色也一样。位置按 58dp 胶囊里图标（11–30dp）与标签（33–47dp）的真实高度取。
     */
    @Test fun translucentBarKeepsItsIconsAndLabelsReadable() {
        for (theme in themes) {
            val behind = if (theme.light) BLACK else WHITE
            val alpha = FloatingBarGeometry.capsuleAlpha(theme.light)
            val top = when {
                theme.skin != "frost" -> theme["Surface"]
                theme.light -> WHITE
                else -> Policy.blendArgb(theme["Surface"], WHITE, .10f)
            }
            fun capsule(y: Int): Int = Policy.blendArgb(behind, Policy.blendArgb(top, theme["Surface"], y / FloatingBarGeometry.BAR_HEIGHT_DP), alpha)
            for (y in BAR_LABEL) assertReads("${theme.label} 底栏标签", theme["Ink2"], capsule(y))
            for (y in BAR_ICON) assertReads("${theme.label} 底栏图标", theme["Ink2"], capsule(y), Policy.LARGE_TEXT_CONTRAST)
            for (accent in listOf(theme.primary) + CUSTOM_ACCENTS) {
                val ink = Policy.readableInkArgb(accent, theme.inkSurfaces + Policy.blendArgb(behind, top, alpha), theme.plain)
                for (y in BAR_LABEL) assertReads("${theme.label} 底栏选中标签", ink, lens(theme, accent, y, capsule(y)))
                for (y in BAR_ICON) assertReads("${theme.label} 底栏选中图标", ink, lens(theme, accent, y, capsule(y)), Policy.LARGE_TEXT_CONTRAST)
            }
        }
        assertTrue("选中色与这里用同一个推导", palette.contains("BarInk = Color(WhaleDynamicPalettePolicy.readableInkArgb(Primary.toArgb(), surfaces + behindBar.toArgb(), plain))"))
        assertTrue(palette.contains("capsuleTop().copy(alpha = FloatingBarGeometry.capsuleAlpha(light)).compositeOver(if (light) Color.Black else Color.White)"))
        assertTrue(palette.contains("fun bottomNavSelectedTint(): Color = BarInk"))
        assertTrue("水滴的两组渐变与这里一致", palette.contains("listOf(Color(0xB8FFFFFF), Primary.copy(alpha = 0.18f), primarySoft())") &&
            palette.contains("listOf(Color(0x38FFFFFF), Primary.copy(alpha = WhaleDynamicPalettePolicy.INK_WASH_ALPHA), primarySoft())"))
    }

    /** T-152：真折射的玻璃靠边更薄。背后正好是纯黑或纯白时，标签和图标照样清楚；水滴的主色垫在字下面，不染字。 */
    @Test fun refractingBarKeepsItsIconsAndLabelsReadable() {
        for (theme in themes.filter { it.skin == "frost" }) {
            val behind = if (theme.light) BLACK else WHITE
            val center = FloatingBarGeometry.capsuleAlpha(theme.light)
            val tint = if (theme.light) WHITE else Policy.blendArgb(theme["Surface"], WHITE, .10f)
            val ground = Policy.blendArgb(behind, tint, center)
            for (y in BAR_ICON + BAR_LABEL) {
                val minimum = if (y in BAR_LABEL) Policy.TEXT_CONTRAST else Policy.LARGE_TEXT_CONTRAST
                val depth = minOf(y.toFloat(), FloatingBarGeometry.BAR_HEIGHT_DP - y)
                val glass = Policy.blendArgb(behind, tint, BarLensPolicy.BAR.veilAt(depth, center, BarLensPolicy.RIM_VEIL))
                assertReads("${theme.label} 折射底栏 $y", theme["Ink2"], glass, minimum)
                for (accent in listOf(theme.primary) + CUSTOM_ACCENTS) {
                    val ink = Policy.readableInkArgb(accent, theme.inkSurfaces + ground, theme.plain)
                    assertReads("${theme.label} 折射水滴 $y", ink, Policy.blendArgb(glass, accent, BarLensPolicy.DROPLET_WASH), minimum)
                }
            }
        }
    }

    /** 胶囊里选中项的那枚水滴（上下各内缩 3dp）：液态玻璃是「白高光 → 主色 → 主色柔底」三段渐变，其余皮肤是一层主色柔底。 */
    private fun lens(theme: Theme, accent: Int, y: Int, base: Int): Int {
        val soft = alphaOf("primarySoft", theme.light)
        if (theme.skin != "frost") return Policy.blendArgb(base, accent, soft)
        val shine = (if (theme.light) 0xB8 else 0x38) / 255f
        val inset = FloatingBarGeometry.DROPLET_INSET_DP
        val at = ((y - inset) / (FloatingBarGeometry.BAR_HEIGHT_DP - inset * 2)).coerceIn(0f, 1f) * 2f
        return if (at < 1f) {
            Policy.blendArgb(base, Policy.blendArgb(WHITE, accent, at), shine + (Policy.INK_WASH_ALPHA - shine) * at)
        } else {
            Policy.blendArgb(base, accent, Policy.INK_WASH_ALPHA + (soft - Policy.INK_WASH_ALPHA) * (at - 1f))
        }
    }

    /** 灰阶：二级灰到处可用；三级灰只写在卡片、内凹槽和输入框里，直接写在雾面页面上的说明用二级灰。 */
    @Test fun greyTextReadsWhereItIsUsed() {
        for (theme in themes) {
            val fields = listOf(theme["Surface"], theme["Bg"], theme["SurfaceAlt"], theme.well)
            (fields + theme.plain.toList()).forEach { assertReads("${theme.label} 二级灰", theme["Ink2"], it) }
            fields.forEach { assertReads("${theme.label} 三级灰", theme["Ink3"], it) }
        }
        val rack = File("src/main/java/com/rvc/app/GlassRackScreen.kt").readText()
        assertTrue("机架旁路时不整块压暗，否则上面推导的对比度全部作废", !Regex("graphicsLayer \\{ alpha =").containsMatchIn(rack))
        val library = File("src/main/java/com/rvc/app/GlassRealModelScreen.kt").readText()
        assertEquals("音色库里直接写在页面上的三处说明", 3, library.split("GlassPalette.groupFooterInk()").size - 1)
        assertTrue(palette.contains("fun groupFooterInk(): Color = pageInk2()"))
    }

    /** 一键变声：主色顶端到底端，17sp 粗体都 ≥ 3:1；品牌珊瑚仍是白字，浅色系主色自动换深字。 */
    @Test fun mainButtonLabelReadsOnAnyAccent() {
        for (accent in themes.map { it.primary } + CUSTOM_ACCENTS) {
            val ink = Policy.largeTextOnAccentArgb(accent, Policy.bestOnColorArgb(accent))
            assertReads("一键变声顶端", ink, accent, Policy.LARGE_TEXT_CONTRAST)
            assertReads("一键变声底端", ink, Policy.blendArgb(accent, 0xFF7A1E0A.toInt(), .18f), Policy.LARGE_TEXT_CONTRAST)
        }
        val coral = ThemeAccentResolver.DEFAULT_PRIMARY_ARGB
        assertEquals(WHITE, Policy.largeTextOnAccentArgb(coral, Policy.bestOnColorArgb(coral)))
        assertNotEquals(WHITE, Policy.largeTextOnAccentArgb(CUSTOM_ACCENTS[0], Policy.bestOnColorArgb(CUSTOM_ACCENTS[0])))
        assertTrue("渐变顶端就是主色，不再提亮", palette.contains("fun heroStartTop(): Color = Primary\n"))
        assertTrue(palette.contains("fun heroStartBottom(): Color = lerp(Primary, Color(0xFF7A1E0A), .18f)"))
    }

    /** 分段滑块：任何皮肤都比它躺着的槽亮，不会反过来陷进去；选中的字压在滑块上、未选的字压在槽上都清楚。 */
    @Test fun selectedSegmentIsLighterThanItsTrack() {
        val lift = Regex("fun segmentSelectedBg\\(\\): Color = if \\(isLight\\(\\)\\) Surface else Ink\\.copy\\(alpha = (\\.\\d+)f\\)\\.compositeOver\\(Surface\\)").find(palette)
        val alpha = checkNotNull(lift) { "滑块底色的写法变了" }.groupValues[1].toFloat()
        for (theme in themes) {
            val thumb = if (theme.light) theme["Surface"] else Policy.blendArgb(theme["Surface"], theme["Ink"], alpha)
            val pages = theme.surfaces + if (theme.skin == "frost") FrostFogTokens.peakArgbs(theme.light, theme["Bg"]) else IntArray(0)
            for (page in pages) {
                val track = Policy.blendArgb(page, theme["Ink"], alphaOf("neutralFill", theme.light))
                assertTrue("${theme.label} 滑块比槽亮", Policy.relativeLuminance(thumb) > Policy.relativeLuminance(track))
                assertReads("${theme.label} 滑块与槽", thumb, track, if (theme.light) 1.1 else 1.25)
                assertReads("${theme.label} 未选中的分段字", theme["Ink2"], track)
            }
            assertReads("${theme.label} 选中的分段字", theme["Ink"], thumb, 7.0)
        }
    }

    /** T-120：滑杆的空槽在卡片上看得见有多长，又明显弱于彩色的一段，不会看成「已经拉满」。 */
    @Test fun sliderGrooveIsVisibleButQuiet() {
        for (theme in themes) {
            val card = theme["Surface"]
            val groove = Policy.blendArgb(card, theme["Ink"], alphaOf("sliderGroove", theme.light))
            val seen = Policy.contrastRatio(groove, card)
            assertTrue("${theme.label} 空槽 ${"%.2f".format(seen)}:1", seen in 1.2..2.0)
            for (accent in listOf(theme.primary) + CUSTOM_ACCENTS.filter { Policy.contrastRatio(it, card) >= Policy.LARGE_TEXT_CONTRAST }) {
                assertTrue("${theme.label} 彩色一段压得住空槽", Policy.contrastRatio(accent, card) > seen)
            }
        }
    }

    /**
     * T-120：灵动岛恒为深底，不随主题翻转。主色字、次要字、警示字压在岛底、同色柔底和按钮底上都 ≥ 4.5:1；
     * 岛底留了一点点透明，按后面正好是一页白的最坏情况算。
     */
    @Test fun islandTextReadsOnItsOwnDarkShell() {
        fun token(name: String): Int =
            checkNotNull(Regex("val $name: Color = Color\\(0x([0-9A-F]{8})\\)").find(palette)) { "GlassPalette 里没有 $name" }.groupValues[1].toLong(16).toInt()
        val backs = listOf("IslandDarkTop", "IslandDarkMid", "IslandDarkBottom", "IslandCollapsedBg").map { over(token(it), WHITE) }
        val pills = backs.map { over(token("IslandConsolePillBg"), it) }
        val amber = token("IslandDotBypass")
        val live = token("IslandDotLive")
        // T-129：选中的音色与开着的状态块不再垫一大片同色柔底，改成亮圆盘加一圈光；光照到字下面时也不比推导字色用的柔底浓。
        val glow = GlassPalette.ISLAND_GLOW_ALPHA * IslandConsoleLayout.glowAtLabel()
        assertTrue("字下面的光太浓：$glow", glow <= GlassPalette.ISLAND_WASH_ALPHA)
        for (accent in themes.map { it.primary } + CUSTOM_ACCENTS) {
            val ink = Policy.readableInkArgb(accent, backs.toIntArray(), pills.toIntArray(), washAlpha = GlassPalette.ISLAND_WASH_ALPHA)
            (backs + pills).forEach { assertReads("岛上的主色字、选中的音色", ink, it) }
            backs.forEach { assertReads("「耳返」开着时的字", token("IslandConsoleText"), Policy.blendArgb(it, accent, glow)) }
        }
        for (name in listOf("IslandConsoleText", "IslandConsoleText2", "IslandDotBypass", "IslandDotLive")) {
            (backs + pills).forEach { assertReads(name, token(name), it) }
        }
        backs.forEach { back ->
            assertReads("「原声」开着时的字", token("IslandConsoleText"), Policy.blendArgb(back, amber, glow))
            assertReads("运行中的停止方块", live, Policy.blendArgb(back, live, GlassPalette.ISLAND_RUNNING_ALPHA), Policy.LARGE_TEXT_CONTRAST)
        }
        assertReads("琥珀圆盘上的图标", token("IslandOnBypass"), amber)
        assertTrue("主色圆盘上的图标与主按钮同一条规则（mainButtonLabelReadsOnAnyAccent 已验）", palette.contains("fun islandOnAccent(): Color = busCtaInk(running = false)\n"))
        for (dot in listOf("IslandHandle", "IslandHandleHeld")) backs.forEach { assertReads("拖动圆点", over(token(dot), it), it, Policy.LARGE_TEXT_CONTRAST) }
        val derive = palette.substringAfter("private fun islandAccentInk(accent: Color): Color {").substringBefore("\n    }\n")
        assertTrue("推导用的就是上面这组底", derive.contains("listOf(IslandDarkTop, IslandDarkMid, IslandDarkBottom, IslandCollapsedBg).map { it.compositeOver(Color.White) }") &&
            derive.contains("shells.map { IslandConsolePillBg.compositeOver(it).toArgb() }.toIntArray(),") && derive.contains("washAlpha = ISLAND_WASH_ALPHA,"))
        assertTrue("换主色时岛跟着换", palette.contains("IslandAccentInk = islandAccentInk(Primary)\n"))
    }

    /** 流程节点右上角的 ✓ / !：浅色用白，深色的绿和红本身是亮色，改用卡片底色。 */
    @Test fun statusGlyphReadsOnItsBadge() {
        for (theme in themes) for (tone in listOf("Ok", "Danger")) {
            assertReads("${theme.label} $tone 角标", if (theme.light) WHITE else theme["Surface"], theme[tone], Policy.LARGE_TEXT_CONTRAST)
        }
        val widgets = File("src/main/java/com/rvc/app/GlassWidgets.kt").readText()
        assertTrue(widgets.contains("val badgeInk = if (light) Color.White else GlassPalette.Surface"))
    }

    /** 用户放的图片可能是纯白的：垫在播放键底下时压暗，图标 ≥ 3:1。 */
    @Test fun thePlayGlyphSurvivesAPureWhitePicture() {
        val black = 0xFF000000.toInt()
        assertReads("播放图标", WHITE, Policy.blendArgb(WHITE, black, GlassPalette.COVER_MENU_ALPHA), Policy.LARGE_TEXT_CONTRAST)
        assertTrue(palette.contains("fun libraryMenuButtonBg(): Color = Color.Black.copy(alpha = COVER_MENU_ALPHA)"))
    }

    /** 字色是按「最浓的同色柔底」推导的，任何一种柔底都不能比它更浓。 */
    @Test fun softFillsNeverExceedTheWashInksAreDerivedFor() {
        for (soft in listOf("okSoft", "warnSoft", "dangerSoft", "primarySoft")) for (light in listOf(true, false)) {
            assertTrue("$soft 太浓", alphaOf(soft, light) <= Policy.INK_WASH_ALPHA)
        }
        val info = Regex("WhaleTone\\.INFO -> Info\\.copy\\(alpha = if \\([^\\n]*?\\) (\\.\\d+)f else (\\.\\d+)f\\)").find(palette)
        assertTrue("进行中标签的柔底", checkNotNull(info).groupValues.drop(1).all { it.toFloat() <= Policy.INK_WASH_ALPHA })
    }

    private companion object {
        const val WHITE: Int = -1
        const val BLACK: Int = 0xFF shl 24
        val BAR_ICON = 11..30
        val BAR_LABEL = 33..47
        /** 渐变条之前的六颗圆点：老用户存下的就是这几个值。 */
        val OLD_PRESETS: List<Int> = listOf(0xFFFF5A3C, 0xFF5B8CFF, 0xFF2FD3A6, 0xFFD56BFF, 0xFFFFB020, 0xFFE84C88).map { it.toInt() }
        val CUSTOM_ACCENTS: List<Int> = listOf(0xFFFFF4C2, 0xFF2FD3A6, 0xFFFFB020, 0xFF5B7CF0, 0xFF101820, 0xFFFFFFFF, 0xFF000000).map { it.toInt() }
    }
}
