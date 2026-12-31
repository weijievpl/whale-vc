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
        for (canvas in Regex("(?<![\\w.])(?<!fun )(?:Canvas|SlideBar)\\(").findAll(text)) {
            val after = canvas.range.last + text.inside(canvas.range.last).length + 2
            if (text.startsWith(" {", after)) blocks += text.inside(after + 1)
        }
        return blocks
    }

    private val fresh = Regex("Brush\\.|Stroke\\(|(?<!\\w)Path\\(\\)|PathEffect\\.|[lL]istOf\\(|[aA]rrayOf\\(|FloatArray\\(|createOutline\\(|TextStyle\\(|\\.measure\\(|\\.format\\(")

    /** 画笔、路径、描边、文字排版都在建缓存时备好：全站一处例外都没有。 */
    @Test fun nothingIsAllocatedWhileDrawing() {
        val left = sources().mapValues { (_, text) -> drawBlocks(text).sumOf { fresh.findAll(it).count() } }.filterValues { it > 0 }
        assertEquals(emptyMap<String, Int>(), left)
    }

    /** `by animateColorAsState` 等于每一帧都重组读它的那块界面；要么把 State 交给绘制阶段，要么直接切换。 */
    @Test fun fadingColoursAndSizesStayOutOfComposition() {
        val reader = Regex("by animate(?:Color|Dp|Size|Offset)AsState\\(")
        assertEquals(emptySet<String>(), sources().filterValues { reader.containsMatchIn(it) }.keys)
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

    /** 外壳包着五个页面：切页、换外观、键盘升降都不能让它逐帧重组。 */
    @Test fun theShellNeverRecomposesPerFrame() {
        val shell = src("GlassAppShell.kt")
        assertTrue(shell.substringAfter(".graphicsLayer {\n", "").contains("fadeTo(PageFadePolicy.alpha(presence))"))
        assertEquals("切页进度只在图层里读一次", 1, shell.occurrences("turn.presence("))
        assertFalse("换外观的进度不进外壳", Regex("looks\\.(?:progress|old)").containsMatchIn(shell))
        val cover = src("LookFade.kt").substringAfter("internal fun OldLookCover(").substringBefore("\n}\n")
        assertTrue("组合里只问有没有旧画面，没有就整层不存在", cover.contains("val old = fader.old ?: return\n"))
        assertEquals("过渡进度只在旧画面自己的图层里读一次", 1, cover.occurrences("fader.progress"))
        assertTrue(cover.indexOf(".graphicsLayer {") in 0 until cover.indexOf("fader.progress"))
        assertTrue(cover.indexOf("fader.progress") < cover.indexOf(".drawBehind {"))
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
            "FittingRoomSheet.kt" to listOf("private fun TakeStripView("),
            "island/IslandConsole.kt" to listOf("private fun IslandLevelMeter("),
            "WhaleSlider.kt" to listOf("internal fun SlideBar("),
            "EqCanvas.kt" to listOf("internal fun EqCanvas("),
            "VoiceWave.kt" to listOf("internal fun VoiceLine("),
        )
        for ((file, owners) in live) for (owner in owners) {
            assertTrue("$file 的 $owner", src(file).substringAfter(owner, "").substringBefore("\n}\n").contains(".isolateRedraw()"))
        }
        assertEquals("机架三条曲线", 3, src("RackCurves.kt").occurrences("isolateRedraw().drawCached("))
        assertTrue("空图层：不裁切、不改透明度", src("MaterialSurface.kt").contains("private val EmptyLayer: GraphicsLayerScope.() -> Unit = {}"))
    }

    /** 主卡启停时描边、投影、光圈一起渐变：都以 State 传进图层 / 绘制，整张主卡不跟着重组。 */
    @Test fun theHeroCardFadesWithoutRecomposing() {
        val bus = src("GlassBusScreen.kt")
        for (animated in listOf("val heroBorder = animateColorAsState(", "val heroElevation = animateDpAsState(", "val avatarHalo = animateColorAsState(")) assertTrue(animated, bus.contains(animated))
        assertTrue(bus.contains(".fadingRim(heroShape, 1.dp, heroBorder)") && bus.contains("elevation = heroElevation,") && bus.contains("rim = avatarHalo,"))
        for (read in listOf("heroBorder.value", "heroElevation.value", "avatarHalo.value")) assertFalse("组合里不读 $read", bus.contains(read))
        assertTrue(src("RoleAvatar.kt").contains("rim: State<Color>? = null,"))
    }

    /** 去掉声明、赋值和 [leaves] 这些小块的调用以后，[page] 里还有谁在直接读 [live]。 */
    private fun readsOutsideLeaves(page: String, live: List<String>, leaves: List<String>): Set<String> {
        var rest = page
        for (leaf in leaves) {
            while (true) {
                val call = Regex("(?<!fun )\\b$leaf ?[({]").find(rest) ?: break
                val body = rest.inside(call.range.last)
                rest = rest.removeRange(call.range.first, call.range.last + body.length + 2)
            }
        }
        val lines = rest.lines().filterNot { line -> live.any { Regex("^\\s*(?:va[lr] $it by |$it = )").containsMatchIn(line) } }
        return live.filter { name -> lines.any { Regex("(?<![\\w.])$name\\b").containsMatchIn(it) } }.toSet()
    }

    /** 拖滑杆、拖画布上的点：每一格都在变的那份只有画布、读数和这根滑杆自己读；页面和各张卡都看松手以后的。 */
    @Test fun rackDragsMoveOnlyTheirOwnReadouts() {
        val rack = src("GlassRackScreen.kt")
        for (part in listOf("fun GlassRackScreen(", "private fun RackExpertCard(")) {
            assertFalse("$part 不读正在变的那份", rack.substringAfter(part).substringBefore("\n}\n").contains("view.value.rack"))
        }
        val modules = rack.substringAfter("private fun RackExpertModules(").substringBefore("\n}\n")
        assertEquals("只包成一个函数往下传", 1, modules.occurrences("view.value.rack"))
        val direct = modules.lines().filter { "live()" in it && !Regex("summary = \\{|= \\{ live\\(\\)|BandReading \\{").containsMatchIn(it) }
        assertEquals("都在各自的小块里读", emptyList<String>(), direct)
        assertTrue("读数单独一块", rack.substringAfter("private fun ModuleReading(").substringBefore("\n}\n").contains("val summary = read()"))
        for (curve in listOf("cutoffHz: () -> Float", "thresholdDb: () -> Float")) assertTrue(curve, rack.contains(curve))
        for (card in listOf("internal fun RackHeadCard(", "internal fun RackPresetCards(", "internal fun AirTouchSteps(")) {
            assertFalse(card, src("RackProCards.kt").substringAfter(card).substringBefore("\n}\n").contains(".rack }"))
        }
    }

    /** 设置页会自己变的数字各占一行小块；拖「淡化」只重画照片上的那层底色。 */
    @Test fun settingsReadoutsRefreshOnTheirOwn() {
        val page = src("GlassSettingsScreen.kt").substringAfter("fun GlassSettingsScreen(").substringBefore("\n}\n")
        val live = listOf("lastBlockMs", "nativePerf", "downloadProgress", "downloadState", "qnnProgress", "qnnStatus", "audioTelemetryLine", "uiTelemetryLine")
        val leaves = listOf("LiveLine", "LiveProgress", "LatencyTimeline", "LatencyRow")
        assertEquals(emptySet<String>(), readsOutsideLeaves(page, live, leaves))
        assertEquals("这几个值确实在页面里", live.toSet(), readsOutsideLeaves(page, live, emptyList()))
        val shell = src("GlassAppShell.kt")
        assertEquals(1, shell.occurrences("themeOverlay.value"))
        assertTrue(shell.contains(".isolateRedraw().drawBehind { drawRect(GlassPalette.photoVeil(themeOverlay.value)) }"))
    }

    /** 拖动时圆钮的位置只在绘制阶段读；手势被系统收走也会收尾。 */
    @Test fun theSliderThumbIsDrawnNotComposed() {
        val slider = src("WhaleSlider.kt").substringAfter("internal fun SlideBar(").substringBefore("\n}\n")
        val draw = drawBlocks(slider)
        assertEquals("位置只读一次", 1, slider.occurrences("thumb.position("))
        assertEquals("画布里只有这一句", listOf("paint(thumb.position(resting = RackSliderMath.fraction(shown, min, max)), grow.value)"), draw.map { it.trim() })
        assertEquals("滑杆与渐变条的画法都按绘制代码检查", listOf(1, 1), listOf("WhaleSlider.kt", "AccentBar.kt").map { file -> drawBlocks(src(file)).count { it.contains("slideSpot(at, ") } })
        val closing = slider.substringAfter("} finally {").substringBefore("thumb.release()")
        assertTrue("停用、换量程、离开页面都算松手", closing.contains("dragging = false") && closing.contains("notifyDrag(false)"))
    }

    /** 下载时阶段文字一秒能变好几次：音色库整页只问「有没有任务」，文字和百分比留给底部浮条和正在下载的那一张卡。 */
    @Test fun downloadsMoveOnlyTheDockAndTheirOwnCard() {
        val screen = src("GlassRealModelScreen.kt")
        val page = screen.substringAfter("internal fun GlassRealModelScreen(").substringBefore("\n}\n")
        val live = listOf("downloading", "downloadState", "progress", "builtinProgress", "communityProgressText", "communityProgressPercent", "pthImportCancellable", "tail19Building")
        val leaves = listOf("derivedStateOf", "LibraryDock")
        assertEquals(emptySet<String>(), readsOutsideLeaves(page, live, leaves))
        assertEquals("这几个值确实在页面里", live.toSet(), readsOutsideLeaves(page, live, emptyList()))
        assertTrue("浮条自成一个重组范围", screen.contains("@Composable\nprivate fun LibraryDock(content: @Composable () -> Unit) = content()"))
        assertTrue("任务只在浮条里读", page.substringAfter("LibraryDock {").trimStart().startsWith("val task = libraryTask.value"))
    }
}
