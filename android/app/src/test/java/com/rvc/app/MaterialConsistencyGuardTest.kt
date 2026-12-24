/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ui.design.WhaleSegmentPolicy
import com.rvc.app.ui.design.WhaleTone
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 【T-111】材质一致性守卫：全站一种分段控件、一种状态标签、一层卡片底、一套跟随皮肤的封面圆角。
 * 几何直接跑纯 JVM 策略；「谁可以用哪种材质」用源码守卫锁定，存量例外只减不增。
 */
class MaterialConsistencyGuardTest {

    private val root = File("src/main/java/com/rvc/app")
    private fun src(rel: String): String = File(root, rel).readText().replace("\r\n", "\n")
    private fun sources(): Map<String, String> = root.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText().replace("\r\n", "\n") }

    private fun String.occurrences(part: String): Int = split(part).size - 1
    private fun usersOf(call: String): Set<String> = sources().filterValues { it.contains(call) }.keys

    /** 源码里每一次 `Text(…)` 调用（括号配平）。 */
    private fun textCalls(text: String): List<String> = Regex("(?<![\\w.])Text\\(").findAll(text).mapNotNull { m ->
        var depth = 0
        val end = (m.range.last until text.length).firstOrNull { i ->
            if (text[i] == '(') depth++
            text[i] == ')' && --depth == 0
        }
        end?.let { text.substring(m.range.first, it + 1) }
    }.toList()

    /** 逐文件清点，只报告超过基线的文件；没登记的文件一律为 0。 */
    private fun overBaseline(baseline: Map<String, Int>, count: (String) -> Int): List<String> =
        sources().mapNotNull { (path, text) -> count(text).let { n -> if (n > (baseline[path] ?: 0)) "$path $n" else null } }

    // ---------- 分段控件 ----------

    @Test fun segmentThumbStaysCentredInItsCell() {
        val width = 320f
        val inset = WhaleSegmentPolicy.INSET_DP
        for (count in 1..4) for (index in 0 until count) for (rtl in listOf(false, true)) {
            val cell = width / count
            val slot = if (rtl) count - 1 - index else index
            assertEquals(slot * cell + inset, WhaleSegmentPolicy.thumbLeft(index.toFloat(), width, count, inset, rtl), .01f)
            assertEquals("左右留边相同", cell - 2 * inset, WhaleSegmentPolicy.thumbWidth(width, count, inset), .01f)
        }
        assertEquals("动画走到一半，滑块正好跨在两格之间", 84f, WhaleSegmentPolicy.thumbLeft(.5f, width, 2, inset, rtl = false), .01f)
    }

    @Test fun segmentThumbNeverLeavesTheTrack() {
        val inset = WhaleSegmentPolicy.INSET_DP
        assertEquals(WhaleSegmentPolicy.thumbLeft(2f, 300f, 3, inset, rtl = false), WhaleSegmentPolicy.thumbLeft(2.4f, 300f, 3, inset, rtl = false), 0f)
        assertEquals(inset, WhaleSegmentPolicy.thumbLeft(-.4f, 300f, 3, inset, rtl = false), 0f)
        assertEquals("没有任何一格也不会除以零", 292f, WhaleSegmentPolicy.thumbWidth(300f, 0, inset), 0f)
        assertEquals("窄到放不下就不画，不出现负宽度", 0f, WhaleSegmentPolicy.thumbWidth(12f, 3, inset), 0f)
        assertTrue(WhaleSegmentPolicy.CELL_HEIGHT_DP >= WhaleDialogPolicy.MIN_TOUCH_DP)
        assertEquals("滑块可见高度 40dp", 40f, WhaleSegmentPolicy.CELL_HEIGHT_DP - 2 * inset, 0f)
    }

    /** 机架分段 / 音色来源 / 录音方式 / 降噪档位直接用整套控件；注入方式与目标音高（一格两行字）共用同一条槽与滑块。 */
    @Test fun oneSegmentedControlForTheWholeApp() {
        val control = "ui/design/WhaleSegmentedControl.kt"
        for (token in listOf("segmentTrackBg()", "segmentSelectedBg()", "segmentSelectedRim()", "segmentSelectedShadow()")) {
            assertEquals("$token 只由分段控件使用", setOf("GlassPalette.kt", control), usersOf(token))
        }
        assertEquals(setOf("AudioExperiencePanel.kt", "GlassVmicScreen.kt", control), usersOf(".whaleSegmentTrack("))
        assertEquals(setOf("AudioExperiencePanel.kt", "CalibrationRecorderSheet.kt", "GlassRackScreen.kt", "GlassRealModelScreen.kt", control), usersOf("WhaleSegmentedControl("))
    }

    /** 120Hz：滑块位置只在绘制阶段读，切换时不逐帧重组；选中的索引无效时不假装选中了某一格。 */
    @Test fun segmentThumbMovesInTheDrawPhaseOnly() {
        val text = src("ui/design/WhaleSegmentedControl.kt")
        assertTrue(text.contains("val position = animateFloatAsState("))
        assertEquals(1, text.occurrences("position.value"))
        assertTrue(text.substringAfter(".drawBehind {").contains("position.value"))
        assertTrue(text.contains("if (!visible) return@drawBehind"))
        assertTrue(text.contains(".semantics { selected = active }") && text.contains(".selectableGroup()"))
    }

    // ---------- 状态标签与小字 ----------

    @Test fun statusWordsShareOneTag() {
        val tag = src("ui/design/WhaleStatusTag.kt")
        assertTrue(tag.contains(".background(GlassPalette.toneSoft(tone))") && tag.contains("color = GlassPalette.toneInk(tone),"))
        for (banned in listOf(".border(", ".clickable", "CircleShape")) {
            assertFalse("只读标签不能有 $banned，免得看着像按钮", tag.contains(banned))
        }
        val uses = mapOf(
            "GlassBusScreen.kt" to listOf("WhaleStatusTag(chainProjection.label, ", "WhaleStatusTag(latency.badgeLabel, ", "WhaleStatusTag(badge, tone)", "WhaleStatusTag(text, tone)"),
            "GlassSettingsScreen.kt" to listOf("WhaleStatusTag(if (ready) \"已就绪\" else \"待获取\"", "WhaleStatusTag(badge, WhaleTone.NEUTRAL)"),
            "GlassOfflineConvert.kt" to listOf("WhaleStatusTag(tag.first, tag.second)"),
            "OnboardingScreen.kt" to listOf("WhaleStatusTag(\"已授权\", WhaleTone.OK)", "WhaleStatusTag(\"可选\", WhaleTone.NEUTRAL)", "WhaleStatusTag(\"待授权\", WhaleTone.WARN)"),
        )
        for ((file, calls) in uses) for (call in calls) assertTrue("$file 缺少 $call", src(file).contains(call))
        // 存量例外：机架模块上的参数读数（不是状态）、未接入页面的旧音色广场里可点的许可证。
        val handMade = overBaseline(mapOf("GlassRackScreen.kt" to 1, "GlassVoicePlazaSection.kt" to 1, "ui/design/WhaleStatusTag.kt" to 1)) { text ->
            textCalls(text).count { it.contains(".background(") && it.contains("vertical = 2.dp") }
        }
        assertTrue("状态标签一律用 WhaleStatusTag，不再各页自配底色：$handMade", handMade.isEmpty())
    }

    /** 状态投影的每一档都有明确语气：待命是中性灰，不冒充「正常」的绿色。 */
    @Test fun everyBusToneHasItsOwnMeaning() {
        val expected = mapOf(
            BusStatusProjection.Tone.IDLE to WhaleTone.NEUTRAL,
            BusStatusProjection.Tone.NORMAL to WhaleTone.OK,
            BusStatusProjection.Tone.INFO to WhaleTone.INFO,
            BusStatusProjection.Tone.WARN to WhaleTone.WARN,
            BusStatusProjection.Tone.DANGER to WhaleTone.DANGER,
        )
        assertEquals(expected, BusStatusProjection.Tone.entries.associateWith { it.tag })
    }

    /** 小字不直接用纯状态色 / 主色（浅色主题只有 2.2～3.4:1），改用按底色推导的同名 Ink。 */
    @Test fun smallTextNeverUsesARawTone() {
        val raw = Regex("GlassPalette\\.(?:Primary|Ok|Warn|Danger|Info)\\b(?!\\.copy)")
        // 存量例外：调试用组件页。
        val over = overBaseline(mapOf("GlassDesignSystem.kt" to 1)) { text ->
            textCalls(text).count { raw.containsMatchIn(it) }
        }
        assertTrue("文字请用 PrimaryInk / OkInk / WarnInk / DangerInk / InfoInk：$over", over.isEmpty())
        val faint = sources().filterValues { text -> textCalls(text).any { it.contains("neutralFill()") && it.contains("GlassPalette.Ink3") } }.keys
        assertTrue("中性底上的字至少用二级灰：$faint", faint.isEmpty())
        val rack = src("GlassRackScreen.kt")
        for (preview in listOf("HpfCurvePreview", "GateCurvePreview", "EqCurvePreview", "CompCurvePreview")) {
            val labels = textCalls(rack.substringAfter("private fun $preview(").substringBefore("\n}\n"))
            assertTrue("$preview 的刻度字写在中性槽里", labels.isNotEmpty() && labels.none { it.contains("GlassPalette.Ink3") })
        }
    }

    // ---------- 卡片、封面与抽屉 ----------

    /** 页面卡片只剩 whaleGroupSurface 一层底；旧的镜面卡只留给设置页「液态玻璃」皮肤的缩略图。 */
    @Test fun pagesUseOneCardSurface() {
        assertEquals(setOf("GlassSettingsScreen.kt", "GlassWidgets.kt"), usersOf(".glassMaterialCard("))
        assertEquals(1, src("GlassSettingsScreen.kt").occurrences(".glassMaterialCard("))
        for (page in listOf("GlassBusScreen.kt", "GlassRackScreen.kt", "GlassSettingsScreen.kt", "GlassVmicScreen.kt", "GlassRealModelScreen.kt")) {
            assertTrue("$page 的卡片走统一分组底", src(page).contains(".whaleGroupSurface()"))
        }
        val palette = src("GlassPalette.kt")
        assertTrue("耳返行与下面的卡片同一层底", palette.contains("fun busToggleRowSurface(): Brush = groupSurfaceBrush()"))
        assertTrue("次要控件的边框不用主色", palette.contains("fun busToggleRowRim(on: Boolean): Color = if (on) Primary.copy("))
    }

    /** 封面卡、封面与首页大封面的圆角都来自皮肤：工程皮肤不再混进大圆角。 */
    @Test fun coverCornersFollowTheSkin() {
        assertEquals("卡片与封面圆角同心", ModelLibraryGeometry.CARD_CORNER_DP, ModelLibraryGeometry.COVER_CORNER_DP + 8f, 0f)
        val palette = src("GlassPalette.kt")
        assertTrue(palette.contains("fun coverCardRadius(): Float = minOf(ModelLibraryGeometry.CARD_CORNER_DP, cardRadius().toFloat())"))
        assertTrue(palette.contains("fun coverRadius(): Float = if (skin == \"eng\") 8f else ModelLibraryGeometry.COVER_CORNER_DP"))
        val library = src("GlassModelLibrary.kt")
        assertTrue(library.contains("val cardShape = RoundedCornerShape(GlassPalette.coverCardRadius().dp)"))
        assertTrue(library.contains("val coverShape = RoundedCornerShape(GlassPalette.coverRadius().dp)"))
        assertTrue("封面内缘有一道发丝线，白封面放在白卡上也有边界", library.contains(".border(1.dp, GlassPalette.libraryCoverEdge(), coverShape)"))
        assertTrue(src("GlassBusScreen.kt").contains("minOf(BusHomeGeometry.HERO_COVER_CORNER_DP, GlassPalette.coverRadius())"))
    }

    /** 迷你条只有音色名与状态两行；「当前音色」留给读屏。 */
    @Test fun miniBarShowsNameAndStatusOnly() {
        val bar = src("GlassModelLibrary.kt").substringAfter("internal fun CurrentVoiceMiniBar(").substringBefore("\n}\n")
        val texts = textCalls(bar)
        assertEquals(2, texts.size)
        assertTrue("两行都单行省略，长音色名不顶走右侧按钮", texts.all { it.contains("maxLines = 1") && it.contains("TextOverflow.Ellipsis") })
        assertTrue(bar.contains("contentDescription = \"当前音色：\$name，\$status\""))
    }

    /** 抽屉里放卡片时用页面底色，卡片才浮得出来；直接放控件的抽屉仍是卡片底，能不能滚动与底色无关。 */
    @Test fun groupedSheetsUseThePageTone() {
        val dialog = src("WhaleDialog.kt")
        assertTrue("能滚动的抽屉默认就是放卡片的", dialog.contains("grouped: Boolean = scrollable,"))
        assertTrue(dialog.contains("if (grouped) GlassPalette.sheetGroupedSurface() else GlassPalette.sheetSurface()"))
        val palette = src("GlassPalette.kt")
        assertTrue(palette.contains("fun sheetGroupedSurface(): Color = Bg"))
        assertTrue(palette.contains("fun sheetSurface(): Color = Surface"))
    }

    // ---------- 如实显示 ----------

    /** 系统查不到的权限（厂商自启动）只给入口，不显示「已授权」。 */
    @Test fun unknownPermissionIsNotReportedAsGranted() {
        val page = src("OnboardingScreen.kt")
        assertTrue(page.contains("granted: Boolean?,"))
        assertTrue(page.contains("granted == true -> WhaleStatusTag(\"已授权\""))
        val row = page.lineSequence().single { it.contains("PermissionRow(\"应用权限与后台自启动\"") }
        assertTrue("应当传 null（未知），而不是 true", row.contains(", null, \"打开\", optional = true)"))
    }
}
