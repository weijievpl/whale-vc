/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-121 源码守卫：每帧都会执行的代码里不新建对象；渐变中的颜色、尺寸、透明度只在图层与绘制阶段读。 */
class RenderHotPathGuardTest {

    private val root = File("src/main/java/com/rvc/app")
    private fun src(rel: String): String = File(root, rel).readText().replace("\r\n", "\n")
    private fun sources(): Map<String, String> = root.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText().replace("\r\n", "\n") }

    private fun String.occurrences(part: String): Int = split(part).size - 1

    /** 从 [open] 处的左括号起，到配对的右括号为止（不含两端）。 */
    private fun String.inside(open: Int): String {
        val left = this[open]
        val right = if (left == '(') ')' else '}'
        var depth = 0
        for (i in open until length) {
            if (this[i] == left) depth++
            if (this[i] == right && --depth == 0) return substring(open + 1, i)
        }
        error("括号不配平")
    }

    /** 每帧都会执行的绘制代码块。 */
    private fun drawBlocks(text: String): List<String> {
        val blocks = Regex("(?:\\.drawBehind|\\.drawWithContent|onDrawBehind|onDrawWithContent) \\{").findAll(text).map { text.inside(it.range.last) }.toMutableList()
        for (canvas in Regex("(?<![\\w.])Canvas\\(").findAll(text)) {
            val after = canvas.range.last + text.inside(canvas.range.last).length + 2
            if (text.startsWith(" {", after)) blocks += text.inside(after + 1)
        }
        return blocks
    }

    private val fresh = Regex("Brush\\.|Stroke\\(|(?<!\\w)Path\\(\\)|PathEffect\\.|[lL]istOf\\(|[aA]rrayOf\\(|FloatArray\\(|createOutline\\(|TextStyle\\(|\\.measure\\(|\\.format\\(")

    /** 画笔、路径、描边、文字排版都在建缓存时备好。表里是还没改到的存量，改一处就得同时往下调。 */
    @Test fun nothingIsAllocatedWhileDrawing() {
        val left = sources().mapValues { (_, text) -> drawBlocks(text).sumOf { fresh.findAll(it).count() } }.filterValues { it > 0 }
        assertEquals(mapOf("GlassModelLibrary.kt" to 5, "GlassRackScreen.kt" to 29, "GlassSettingsScreen.kt" to 8, "WhaleSlider.kt" to 1), left)
    }

    /** `by animateColorAsState` 等于每一帧都重组读它的那块界面；要么把 State 交给绘制阶段，要么直接切换。 */
    @Test fun fadingColoursAndSizesStayOutOfComposition() {
        val reader = Regex("by animate(?:Color|Dp|Size|Offset)AsState\\(")
        assertEquals(mapOf("GlassRackScreen.kt" to 4), sources().mapValues { (_, text) -> reader.findAll(text).count() }.filterValues { it > 0 })
    }

    /** 图层默认会把半透明的内容先画进一块离屏缓冲。每一处淡入淡出都要选好：直接乘到每一笔上，或者走 fadeTo（纯平档不离屏）。 */
    @Test fun noFadeOpensAnOffscreenBufferByAccident() {
        val fades = Regex("(?<![\\w.])(?:this\\.)?alpha = ")
        for ((file, text) in sources()) for (layer in Regex("graphicsLayer \\{").findAll(text)) {
            val block = text.inside(layer.range.last)
            if (fades.containsMatchIn(block)) assertTrue("$file：$block", block.contains("compositingStrategy = CompositingStrategy.ModulateAlpha"))
        }
        assertEquals("有投影的整块才用 fadeTo", setOf("GlassAppShell.kt", "MaterialSurface.kt", "WhaleDialog.kt"), sources().filterValues { it.contains("fadeTo(") }.keys)
        assertTrue(src("MaterialSurface.kt").contains("if (GlassPalette.flatMaterial()) compositingStrategy = CompositingStrategy.ModulateAlpha"))
    }

    /** 外壳包着五个页面：切页、切主题、键盘升降都不能让它逐帧重组。 */
    @Test fun theShellNeverRecomposesPerFrame() {
        val shell = src("GlassAppShell.kt")
        assertTrue(shell.contains("fadeTo(PageFadePolicy.alpha(presence.value))"))
        assertTrue("组合里只问要不要这一层", shell.contains("val revealing by remember { derivedStateOf { revealProgress.value < 0.999f } }"))
        assertEquals("过渡进度只在那一问和图层里各读一次", 2, shell.occurrences("revealProgress.value"))
        for (banned in listOf("animateColorAsState", "updateCoverAccent", "vm.roles.collectAs", "vm.currentRoleId.collectAs", "WindowInsets.ime.getBottom(")) {
            assertFalse("外壳里不能有 $banned", shell.contains(banned))
        }
    }

    /** 一秒重画几十次的小块各占一层：只重录自己，不带着整张卡片上的字和封面一起重录。 */
    @Test fun liveDrawingsSitInTheirOwnLayer() {
        val live = mapOf(
            "GlassWidgets.kt" to listOf("fun WaveCanvas(", "fun FlowConnector("),
            "BusHomeCards.kt" to listOf("fun VoiceDialControl("),
            "GlassOfflineConvert.kt" to listOf("private fun ReelProgressScale("),
            "CalibrationRecorderSheet.kt" to listOf("internal fun CalibrationRecorderSheet(", "private fun RecorderWaveform("),
            "island/IslandConsole.kt" to listOf("private fun IslandLevelMeter("),
        )
        for ((file, owners) in live) for (owner in owners) {
            assertTrue("$file 的 $owner", src(file).substringAfter(owner, "").substringBefore("\n}\n").contains(".isolateRedraw()"))
        }
        assertTrue("空图层：不裁切、不改透明度", src("MaterialSurface.kt").contains("private val EmptyLayer: GraphicsLayerScope.() -> Unit = {}"))
    }

    /** 主卡启停时描边、投影、光圈一起渐变：都以 State 传进图层 / 绘制，整张主卡不跟着重组。 */
    @Test fun theHeroCardFadesWithoutRecomposing() {
        val bus = src("GlassBusScreen.kt")
        for (animated in listOf("val heroBorder = animateColorAsState(", "val heroElevation = animateDpAsState(", "val avatarHalo = animateColorAsState(")) assertTrue(animated, bus.contains(animated))
        assertTrue(bus.contains(".fadingRim(heroShape, 1.dp, heroBorder)") && bus.contains("elevation = heroElevation,") && bus.contains("photoRim = avatarHalo,"))
        for (read in listOf("heroBorder.value", "heroElevation.value", "avatarHalo.value")) assertFalse("组合里不读 $read", bus.contains(read))
        assertTrue(src("RoleAvatar.kt").contains("photoRim: State<Color>? = null,"))
    }
}
