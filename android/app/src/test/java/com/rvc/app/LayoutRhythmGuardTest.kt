/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ui.design.WhaleDynamicPalettePolicy
import com.rvc.app.ui.design.WhaleTokens
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 【T-111】版式节奏守卫：间距刻度、等宽数字、窄屏省略、统一分隔线与按钮。
 * 数值类断言直接跑纯 JVM 策略；排版写法用源码守卫锁定，存量例外只减不增。
 */
class LayoutRhythmGuardTest {

    private val root = File("src/main/java/com/rvc/app")
    private fun src(rel: String): String = File(root, rel).readText().replace("\r\n", "\n")
    private fun sources(): Map<String, String> = root.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText().replace("\r\n", "\n") }

    /** 包着 [marker] 的那一次 [callee] 调用（括号配平），用来断言同一个 Text 上的参数。 */
    private fun callAround(text: String, marker: String, callee: String = "Text("): String {
        val at = text.indexOf(marker)
        assertTrue("找不到 $marker", at >= 0)
        val start = text.lastIndexOf(callee, at)
        assertTrue("$marker 不在 $callee 里", start >= 0)
        var depth = 0
        for (i in start + callee.length - 1 until text.length) {
            if (text[i] == '(') depth++
            if (text[i] == ')' && --depth == 0) {
                assertTrue("$marker 不在同一个 $callee 调用里", i > at)
                return text.substring(start, i + 1)
            }
        }
        error("括号不配平：$marker")
    }

    private fun String.occurrences(part: String): Int = split(part).size - 1

    // ---------- 等宽数字 ----------

    @Test fun tabularFiguresHaveOneTokenAndOneStyle() {
        assertEquals("tnum", WhaleTokens.Type.tabularFigures)
        assertTrue(src("WhaleTypeScale.kt").contains("val Tabular: TextStyle = TextStyle(fontFeatureSettings = WhaleTokens.Type.tabularFigures)"))
        // 录音机的时钟与刻度直接画在绘制阶段，写法由 CalibrationPrompterTest 锁定；其余一律走 WhaleType.Tabular。
        val literal = sources().filterValues { it.contains("fontFeatureSettings = \"") }.keys
        assertEquals(setOf("CalibrationRecorderSheet.kt"), literal)
    }

    /** 会跳动的 dB / Hz / ms / 百分比 / 时长：每一处都必须带等宽数字样式。 */
    @Test fun everyLiveNumberUsesTabularFigures() {
        val sites = mapOf(
            "GlassBusScreen.kt" to listOf("text = if (running) dbText.value else", "latency.bufferNoteText,"),
            "AccentBar.kt" to listOf("text = if (live == 0) status"),
            "BusHomeCards.kt" to listOf("                shown,"),
            "GlassWidgets.kt" to listOf("text = modeLabel ?:", "text = sub,"),
            "GlassRackScreen.kt" to listOf("text = valueText,", "text = summary,", "text = \"门限 "),
            "GlassMicroCapsule.kt" to listOf("fontSize = GlassCapsulePolicy.LabelSp.sp,"),
            "AudioExperiencePanel.kt" to listOf(
                "BackingTrackPolicy.status(view)", "VoiceprintCard.rangeLine(voiceProfile)", "SoundPadPolicy.caption(", "\"\$hz Hz\"",
                "it, fontSize = WhaleType.Micro, color = GlassPalette.Ink2", // 行内说明：下载百分比、模型参考音
            ),
            "GlassModelLibrary.kt" to listOf("\"\$percent%\"", "\"\${task.percent}\"", "task.detail,"),
            "GlassSettingsScreen.kt" to listOf("text = words ?: idle,", "text = valueLabel,"),
            "GlassOfflineConvert.kt" to listOf("text = reelEnd,", "text = detail,", "text = notes.joinToString(", "BusHomeCopy.paramsLine("),
            "FittingRoomSheet.kt" to listOf("FittingCopy.listening(", "FittingCopy.status("),
            "UpdateRow.kt" to listOf("\"下载中 \${"),
        )
        for ((file, markers) in sites) {
            val text = src(file)
            for (marker in markers) {
                assertTrue("$file 的「$marker」要用等宽数字，数值变化时才不会左右抖", callAround(text, marker).contains("style = WhaleType.Tabular"))
            }
        }
        // 设置页会自己变的字都经过 LiveLine（上面第一条已锁定它等宽）。
        val settings = src("GlassSettingsScreen.kt")
        for (live in listOf(
            "\"\$qnnProgress%\"", "{ qnnStatus }", "{ downloadState }", "{ nativePerf }", "{ audioTelemetryLine }", "{ uiTelemetryLine }",
        )) callAround(settings, live, "LiveLine(")
        callAround(settings, "SettingsGeometry.latencySummary(measured, lastBlockMs())", "WhaleRow(")
        assertTrue("行右边的值本身就等宽", src("WhaleGroup.kt").substringAfter("internal fun WhaleRow(").substringAfter("value?.let {").substringBefore("if (onClick != null)").contains("style = WhaleType.Tabular"))
        val readout = src("WhaleReadout.kt")
        assertEquals("两种读数组件的数值都等宽", 2, readout.occurrences("style = WhaleType.Tabular,"))
    }

    /** 等宽数字不靠整段换成等宽字体：中文会回退成另一套字形。只剩调试页与未接入的旧组件。 */
    @Test fun monospaceFontOnlyShrinks() {
        val baseline = mapOf("DebugScreen.kt" to 6, "GlassDesignSystem.kt" to 1)
        val violations = sources().mapNotNull { (path, text) ->
            val n = text.occurrences("FontFamily.Monospace")
            if (n > (baseline[path] ?: 0)) "$path $n" else null
        }
        assertTrue("页面不用等宽字体，改用 WhaleType.Tabular：$violations", violations.isEmpty())
    }

    // ---------- 间距与留白 ----------

    /** 留白只取 0 / 2 / 4 / 8 / 12 / 16 / 24 dp。存量例外逐文件登记，只允许下调，新文件一律为 0。 */
    @Test fun offScaleSpacingOnlyShrinks() {
        val scale = setOf(0f, 2f) + listOf(
            WhaleTokens.Spacing.xs, WhaleTokens.Spacing.sm, WhaleTokens.Spacing.md, WhaleTokens.Spacing.lg, WhaleTokens.Spacing.xl,
        )
        val baseline = mapOf(
            "CalibrationRecorderSheet.kt" to 1, // 与左侧按钮等宽的占位，用来把录音键居中
            "GlassAppShell.kt" to 1, // 状态栏下 6dp，另有守卫锁定
            "GlassDesignSystem.kt" to 1,
            "RvcComposeActivity.kt" to 1,
            "ui/design/WhaleGlassCard.kt" to 1,
            "ui/liquid/WhaleSlidingBottomBar.kt" to 1,
        )
        val args = "((?:[^()]++|\\([^()]*\\))*)"
        val spacing = Regex("\\.(?:padding|absolutePadding)\\($args\\)|PaddingValues\\($args\\)|spacedBy\\($args\\)|Spacer\\(Modifier\\.(?:width|height|size)\\($args\\)\\)")
        val dp = Regex("(?<![\\w.])(\\d*\\.?\\d+)\\.dp\\b")
        val violations = sources().mapNotNull { (path, text) ->
            val off = spacing.findAll(text).flatMap { m -> dp.findAll(m.value).map { it.groupValues[1].toFloat() } }.filter { it !in scale }.toList()
            if (off.size > (baseline[path] ?: 0)) "$path $off" else null
        }
        assertTrue("新的留白请用 WhaleTokens.Spacing 的档位：$violations", violations.isEmpty())
    }

    @Test fun everyCardSharesOneLeftEdge() {
        val padding = WhaleTokens.Spacing.lg
        assertEquals(padding, BusHomeGeometry.CARD_PADDING_DP, 0f)
        assertEquals("主驾驶舱与下面的卡片对齐", padding, BusHomeGeometry.HERO_PADDING_DP, 0f)
        assertEquals(padding, RackGeometry.CARD_PADDING_DP, 0f)
        assertEquals(padding, SettingsGeometry.CARD_PADDING_DP, 0f)
        assertEquals(padding, WhaleGroupPolicy.ROW_PADDING_H_DP, 0f)
        assertEquals(padding.toInt(), AudioPanelTokens.CardPaddingDp)
        val group = src("WhaleGroup.kt").substringAfter("internal fun Modifier.whaleGroupSurface()").substringBefore("\n}\n")
        assertTrue("分组卡圆角跟随皮肤，与总线卡片同源", group.contains("RoundedCornerShape(GlassPalette.cardRadius().dp)"))
    }

    @Test fun dividersComeFromOneHairline() {
        assertEquals(1, sources().values.sumOf { it.occurrences("fun WhaleHairline(") })
        val handMade = Regex("fillMaxWidth\\(\\)\\.height\\((?:0?\\.\\d+|1(?:\\.\\d+)?|WhaleGroupPolicy\\.DIVIDER_THICKNESS_DP)\\.dp\\)")
        val hits = sources().filterKeys { it != "GlassDesignSystem.kt" }.filterValues { handMade.containsMatchIn(it) }.keys
        assertTrue("分隔线一律用 WhaleHairline()，不再各画各的粗细与颜色：$hits", hits.isEmpty())
        assertTrue(src("GlassRackScreen.kt").contains("private fun RackDivider() = WhaleHairline()"))
    }

    // ---------- 悬浮底栏与弹窗的安全区 ----------

    /** T-120：胶囊改为微透。背后卡片上的字只剩一层淡影（对比不超过 1.35:1），不会和底栏自己的标签抢着读。 */
    @Test fun cardTextIsOnlyAFaintTraceBehindTheFloatingBar() {
        val bar = FloatingBarGeometry
        for ((light, card, ink) in listOf(Triple(true, 0xFFFFFFFF.toInt(), 0xFF111521.toInt()), Triple(false, 0xFF141824.toInt(), 0xFFF3F5FA.toInt()))) {
            val alpha = bar.capsuleAlpha(light)
            val trace = WhaleDynamicPalettePolicy.contrastRatio(
                WhaleDynamicPalettePolicy.blendArgb(ink, card, alpha), WhaleDynamicPalettePolicy.blendArgb(card, card, alpha),
            )
            assertTrue("背后的字影太重：${"%.2f".format(trace)}:1", trace <= 1.35)
            assertTrue("也不是实底：背后的卡片要隐约看得见", trace > 1.1)
        }
        for (inset in listOf(0f, 16f, 24f, 48f)) {
            assertTrue(
                "手势条 ${inset}dp 时，最后一张卡片仍完整露在底栏上方",
                bar.contentBottomDp(inset) >= inset + bar.BAR_BOTTOM_GAP_DP + bar.BAR_HEIGHT_DP + WhaleTokens.Spacing.md,
            )
        }
    }

    @Test fun offlineWorkshopScrollsBetweenAFixedTitleAndButton() {
        val page = src("GlassOfflineConvert.kt").substringAfter("// 标题栏（固定）").substringBefore("private fun OfflineActionPill(")
        val scroll = "Modifier.fillMaxWidth().weight(1f).verticalScroll(pageScroll)"
        assertEquals("正文是唯一一层滚动", 1, page.occurrences("verticalScroll("))
        assertTrue(page.contains(scroll))
        assertTrue("标题在滚动区之前", page.indexOf("WhalePageHeader(title = \"变声工坊\", onBack = onBack)") in 0 until page.indexOf(scroll))
        assertTrue("主按钮在滚动区之后，小屏也不会被挤出屏幕", page.indexOf(scroll) < page.indexOf("// 底部主按钮（选文件 / 取消）"))
    }

    // ---------- 360dp 窄屏与长名字 ----------

    @Test fun voiceNamesReadTheSameOnEveryPage() {
        assertEquals("yinlai female bright", voiceDisplayName("yinlai_female_bright"))
        assertEquals("小鲸 01", voiceDisplayName(" 小鲸_01 "))
        assertEquals("全是下划线时保留原名，不显示空白", "__", voiceDisplayName("__"))
        val strays = sources().filterKeys { it != "ModelLibraryState.kt" }.filterValues { it.contains("replace('_', ' ')") }.keys
        assertTrue("名字的显示规则只有 voiceDisplayName 一份：$strays", strays.isEmpty())
        for (file in listOf("GlassBusScreen.kt", "GlassModelLibrary.kt", "GlassOfflineConvert.kt")) {
            assertTrue("$file 要显示整理过的名字", src(file).contains("voiceDisplayName"))
        }
        val shell = src("GlassAppShell.kt")
        assertTrue("灵动岛的当前音色", shell.contains("voiceName = role?.let { voiceDisplayName(it.name) } ?: \"待命\","))
        assertTrue("灵动岛的换音色列表", shell.contains("voiceRoles = roles.map { r -> r.modelId to voiceDisplayName(r.name) },"))
        assertEquals("转换进度里的音色名（入口卡已撤，只剩工坊一处）", 1, src("GlassOfflineConvert.kt").split("voiceDisplayName(state.detail)").size - 1)
    }

    @Test fun longNamesEllipsizeWithoutHidingTheStatusBesideThem() {
        val bus = src("GlassBusScreen.kt")
        val hero = callAround(bus, "?: \"未选择音色\"")
        assertTrue("名字让出位置，状态字永远完整", hero.contains("Modifier.weight(1f, fill = false)") && hero.contains("TextOverflow.Ellipsis"))
        val chip = callAround(bus, "text = voiceDisplayName(role.name)")
        assertTrue("一颗长名字的胶囊不独占整条速切栏", chip.contains("widthIn(max = BusHomeGeometry.ROLE_CHIP_NAME_MAX_DP.dp)") && chip.contains("TextOverflow.Ellipsis"))
        val chipWidth = WhaleTokens.Spacing.md + BusHomeGeometry.ROLE_CHIP_COVER_DP + WhaleTokens.Spacing.sm +
            BusHomeGeometry.ROLE_CHIP_NAME_MAX_DP + WhaleTokens.Spacing.lg
        assertTrue("360dp 宽时至少露出下一颗胶囊的封面",
            BusHomeGeometry.PAGE_SIDE_PADDING_DP + chipWidth + BusHomeGeometry.ROLE_CHIP_SPACING_DP + BusHomeGeometry.ROLE_CHIP_COVER_DP * 2 <= 360f)
    }

    @Test fun soundboardActionsFitANarrowScreen() {
        val panel = src("AudioExperiencePanel.kt")
        // 选中一格后的一行操作：叠加 / 压麦 / 替换 / 清空，四颗等分整行。
        assertTrue(callAround(panel, "selected = mode == target,", "GlassSelectableCapsule(").contains("modifier = Modifier.weight(1f)"))
        for (label in listOf("替换", "清空")) {
            assertTrue("「$label」要等分整行，不能被挤出卡片", callAround(panel, "\"$label\"", "WhaleButton(").contains("Modifier.weight(1f)"))
        }
        // 四颗两字胶囊在 360dp 宽的卡片里放得下（字宽按字号估算）。
        val inner = 360f - 2 * RackGeometry.PAGE_SIDE_PADDING_DP - 2 * AudioPanelTokens.CardPaddingDp
        val cell = (inner - 3 * AudioPanelTokens.InnerGapDp) / 4f
        assertTrue(2 * GlassCapsulePolicy.LabelSp + 2 * GlassCapsulePolicy.HorizontalPaddingDp <= cell)
        assertTrue(2 * WhaleButtonTier.SMALL.fontSp + 2 * WhaleButtonTier.SMALL.horizontalPaddingDp <= cell)
        val base = src("GlassMicroCapsule.kt").substringAfter("private fun GlassCapsuleBase(")
        assertTrue("底色铺满自己的格子、可见高度到 36dp",
            base.contains("propagateMinConstraints = true,") && base.contains(".requiredHeightIn(min = GlassCapsulePolicy.VisualHeightDp.dp)"))
    }

    // ---------- 文案口径与按钮 ----------

    @Test fun voiceParametersHaveOneNameAndOneFormat() {
        assertEquals("+3", BusHomeCopy.signed(3))
        assertEquals("0", BusHomeCopy.signed(0))
        assertEquals("-12", BusHomeCopy.signed(-12))
        assertEquals("75%", BusHomeCopy.percent(0.75f))
        assertEquals("0%", BusHomeCopy.percent(Float.NaN))
        val sheet = src("GlassModelLibrary.kt").substringAfter("internal fun VoiceParamsSheet(").substringBefore("\n}\n")
        for (line in listOf(
            "WhaleParamLine(\"音调\", BusHomeCopy.signed(", "WhaleParamLine(\"音量比\", BusHomeCopy.percent(",
            "WhaleParamLine(\"音色度\", BusHomeCopy.percent(", "WhaleParamLine(\"辅音保护\", VoiceParamText.format(",
        )) assertTrue("参数弹层与总线首页同一套叫法：$line", sheet.contains(line))
        assertTrue("变声工坊也用同一行参数", src("GlassOfflineConvert.kt").contains("BusHomeCopy.paramsLine(pitch, idx, rms)"))
    }

    @Test fun latencyReadoutsKeepTheSpokenSentence() {
        val v = BusStatusProjection.latencyView(true, 182L, 226L, blockBudgetMs = 500, outRingMs = 60)
        assertEquals(listOf("182 ms", "226 ms", "500 ms"), listOf(v.singleBlockValue, v.queueLagValue, v.budgetValue))
        assertEquals("处理用时 182 ms", v.singleBlockText)
        assertEquals("录满到送出 226 ms", v.queueLagText)
        assertEquals("每段时长 500 ms", v.budgetText)
        val idle = BusStatusProjection.latencyView(false, 0L, 0L, blockBudgetMs = 500, outRingMs = 0)
        assertEquals("没测到就写未测，不显示 0", "未测", idle.singleBlockValue)
        val card = src("GlassBusScreen.kt").substringAfter("private fun BusLiveTelemetryCard(").substringBefore("if (developer) {")
        assertEquals("三个读数等分一行", 3, Regex("WhaleMetric\\([^\\n]*Modifier\\.weight\\(1f\\)").findAll(card).count())
    }

    @Test fun actionButtonsShareOneImplementationWith48dpTargets() {
        val small = src("GlassActionButton.kt")
        assertEquals("两种旧按钮都只是 WhaleButton 的档位", 2, small.occurrences("    WhaleButton("))
        assertFalse(small.contains(".clickable(") || small.contains(".background("))
        assertTrue(ModelLibraryGeometry.FILTER_BUTTON_HEIGHT_DP >= ModelLibraryGeometry.TOUCH_TARGET_DP)
        val pill = src("ui/design/WhaleStatusPill.kt")
        assertTrue("右上角通道胶囊可见 36dp、可点 48dp",
            pill.contains(".heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)") && pill.contains(".heightIn(min = WhaleButtonTier.SMALL.visualDp.dp)"))
        val update = src("UpdateRow.kt")
        val height = update.indexOf(".heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)")
        val click = update.indexOf(".clickable(", height)
        assertTrue("检查更新整行可点：先可点、后留白", height >= 0 && click > height && update.indexOf(".padding(vertical = 16.dp)", click) > click)
    }

    @Test fun onboardingShowsOnePrimaryButtonAndNoDeadOne() {
        val page = src("OnboardingScreen.kt")
        val authorize = callAround(page, "\"逐项授权", "WhaleButton(")
        val enter = callAround(page, "\"进入鲸变\" else", "WhaleButton(")
        assertTrue(authorize.contains("style = if (missing > 0) WhaleButtonStyle.PRIMARY else WhaleButtonStyle.SECONDARY,") && authorize.contains("enabled = missing > 0,"))
        assertTrue("没授完时如实置灰，不再是点了没反应的主按钮",
            enter.contains("style = if (missing == 0) WhaleButtonStyle.PRIMARY else WhaleButtonStyle.SECONDARY,") && enter.contains("enabled = missing == 0,"))
    }
}
