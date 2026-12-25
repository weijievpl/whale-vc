/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.NativeEngineConfig
import com.rvc.app.ui.design.WhaleTokens
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-119 PR 1：默认琉璃插画、总线主卡、「声音调节」三支滑杆与启动失败恢复卡。 */
class BusHomeHybridTest {
    private fun src(rel: String): String = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")
    private fun String.occurrences(part: String): Int = split(part).size - 1

    // ---------- 插画 ----------

    @Test fun elevenArtworksShipAsSmallTransparentWebp() {
        val files = File("src/main/res/drawable-nodpi").listFiles { f -> f.name.startsWith("whale_astra_") }.orEmpty().sortedBy { it.name }
        assertEquals(AstraArt.entries.map { "whale_astra_${it.name.lowercase()}.webp" }.sorted(), files.map { it.name })
        for (f in files) {
            val head = f.inputStream().use { input -> ByteArray(21).also { input.read(it) } }
            assertEquals("${f.name} 是 WebP", "RIFF" to "WEBP", String(head, 0, 4) to String(head, 8, 4))
            assertEquals("${f.name} 是带透明通道的扩展格式", "VP8X", String(head, 12, 4))
            assertTrue("${f.name} 声明了透明通道", head[20].toInt() and 0x10 != 0)
        }
        assertTrue("11 张合计不超过 512 KB", files.sumOf { it.length() } <= 512 * 1024)
        assertEquals("每张图各用各的资源", AstraArt.entries.size, AstraArt.entries.map { it.image }.toSet().size)
    }

    @Test fun oneVoiceAlwaysGetsTheSameArtwork() {
        assertEquals("文件名与整理过的显示名是同一个音色", AstraArt.forVoice("yinlai_female_bright"), AstraArt.forVoice("yinlai female bright"))
        for (blank in listOf("", "  ", "?")) assertEquals("还没选音色时是鲸鱼", AstraArt.Whale, AstraArt.forVoice(blank))
        val marine = setOf(AstraArt.Whale, AstraArt.Jelly, AstraArt.Shell, AstraArt.Star, AstraArt.Ray, AstraArt.Turtle)
        val drawn = (1..200).map { AstraArt.forVoice("音色 $it") }.toSet()
        assertEquals("只在六只海洋插画里取，且都取得到；机架与工坊的插画不会冒充封面", marine, drawn)
    }

    @Test fun artworkDecodesOffTheMainThreadIntoABoundedCache() {
        val art = src("AstraArtwork.kt")
        assertTrue(art.contains("private const val MAX_BYTES = 4 * 1024 * 1024") && art.contains("LruCache<Int, ImageBitmap>(MAX_BYTES)"))
        assertTrue(art.contains("Dispatchers.IO.limitedParallelism(1)") && art.contains("withContext(decoder)"))
        assertFalse("Compose 可能还在画它，淘汰时不能回收", art.contains("recycle()"))
        val avatar = src("RoleAvatar.kt").substringAfter("fun RoleCoverView(")
        assertTrue("确定没有封面才换成插画，不先闪一只鲸鱼再变照片", avatar.contains("} else if (cover.done) {\n        AstraArtwork("))
        assertTrue("换音色时不留上一个音色的封面", avatar.contains("val cover by key(dir?.absolutePath, name) {"))
        val header = src("GlassPageHeader.kt")
        assertTrue("鲸尾标志只在写着应用名的总线页", header.contains("if (title == BRAND_NAME) WhaleTailMark()") && header.contains("BRAND_NAME = \"鲸变\""))
    }

    // ---------- 主卡 ----------

    @Test fun heroGlowNeverReachesTheTextAtFullStrength() {
        for (screen in listOf(320, 359, 360, 393, 430, 840)) {
            val half = BusHomeGeometry.heroGlowRadiusDp(screen) / 2f
            val cover = BusHomeGeometry.heroCoverDp(screen)
            assertTrue("$screen dp：名字与状态在亮的那一半之外", BusHomeGeometry.HERO_PADDING_DP + cover + BusHomeGeometry.HERO_COVER_GAP_DP >= half)
            assertTrue("$screen dp：波形图例也在亮的那一半之外", BusHomeGeometry.HERO_PADDING_DP + cover + BusHomeGeometry.HERO_INNER_SPACING_DP >= half)
        }
        val glow = src("BusHomeCards.kt").substringAfter("private val HeroGlowDraw").substringBefore("\n}\n")
        assertTrue(glow.contains(".5f to GlassPalette.heroGlowSoft(),") && glow.contains("center = Offset(size.width, 0f),"))
    }

    @Test fun longVoiceNamesStepDownInsteadOfBeingCut() {
        val width = BusHomeGeometry.heroNameWidthDp(360f, 360)
        assertTrue("360dp 屏仍给名字留出 4 个大字以上", width >= 4 * WhaleTokens.Type.title)
        assertTrue(BusHomeGeometry.heroNameUsesTitle("小鲸", width, 1f))
        assertTrue(BusHomeGeometry.heroNameUsesTitle("温柔御姐", width, 1f))
        assertFalse("长名字退到卡片标题字号", BusHomeGeometry.heroNameUsesTitle("yinlai female bright v2 final", width, 1f))
        assertFalse("系统字号调大后同一个名字也会退一档", BusHomeGeometry.heroNameUsesTitle("温柔御姐电台女声", width, 1.6f))
        assertTrue("没有名字时不出错", BusHomeGeometry.heroNameUsesTitle("", width, 1f))
    }

    // ---------- 三支滑杆 ----------

    @Test fun dialsSnapToRealStepsAndKeepFineValues() {
        assertEquals(-12f, VoiceDial.PITCH.snap(0f), 0f)
        assertEquals(0f, VoiceDial.PITCH.snap(.5f), 0f)
        assertEquals(12f, VoiceDial.PITCH.snap(2f), 0f)
        assertEquals("一格一个半音", 25, (0..1000).map { VoiceDial.PITCH.snap(it / 1000f) }.toSet().size)
        assertEquals("一格 5%", 21, (0..1000).map { VoiceDial.TIMBRE.snap(it / 1000f) }.toSet().size)
        assertEquals("+3", VoiceDial.PITCH.text(3f))
        assertEquals("精细值照实显示，不拖就不取整", "72%", VoiceDial.LOUDNESS.text(.72f))
        for (dial in VoiceDial.entries) for (step in 0..dial.steps + 1) {
            val value = dial.snap(step / (dial.steps + 1f))
            assertFalse("${dial.label} 往返不漂移", dial.differs(dial.snap(dial.fraction(value)), value))
        }
        assertEquals("拖出边界停在端点", 1f, VoiceDial.TIMBRE.moved(.9f, 500f, 100f), 0f)
        assertEquals("还没量出宽度时不动", .4f, VoiceDial.TIMBRE.moved(.4f, 30f, 0f), 0f)
        assertEquals(0f, VoiceDial.TIMBRE.fraction(Float.NaN), 0f)
        assertEquals("音调从正中往两边画", VoiceDial.PITCH.fraction(0f), VoiceDial.PITCH.origin, 0f)
    }

    /** 98 Hz 的男声对准女声要 +13，比首页滑杆的 ±12 远：碰一下不能把它改成 +12。 */
    @Test fun aPitchBeyondTheDialSurvivesATouch() {
        val dial = VoiceDial.PITCH
        val width = 240f // 24 格，一格 10 像素
        fun drag(from: Float, px: Float): Float {
            val start = dial.position(from)
            return dial.snap(dial.moved(start, px, width, start), start)
        }
        assertEquals("按住不动还是 +13", 13f, drag(13f, 0f), 0f)
        assertEquals("往外拖不会更远", 13f, drag(13f, 500f), 0f)
        assertEquals("往回一格就是 +12", 12f, drag(13f, -10f), 0f)
        assertEquals(-12f, drag(13f, -900f), 0f)
        assertEquals("女变男的 −16 也一样", -16f, drag(-16f, 0f), 0f)
        assertEquals(-15f, drag(-16f, 10f), 0f)
        assertEquals("本来在范围里的值，拖到头就是头", 12f, drag(9f, 900f), 0f)
        assertEquals("圆钮停在最右端，不画出槽外", 1f, dial.fraction(13f), 0f)
        assertEquals("数字照实写", "+13", dial.text(13f))
        val control = src("BusHomeCards.kt").substringAfter("private fun VoiceDialControl(")
        assertTrue("按下去时记住起点", control.contains("start = dial.position(held)\n                            live.floatValue = start\n"))
        assertTrue("读屏调节也不越界改写", control.contains("dial.snap(dial.position(target), dial.position(value))") &&
            control.contains("ProgressBarRangeInfo(value, minOf(dial.min, value)..maxOf(dial.max, value), dial.steps)"))
    }

    @Test fun dialsWriteTheSameLiveSettingsAsTheSheet() {
        val cards = src("BusHomeCards.kt")
        val deck = cards.substringAfter("internal fun BusVoiceDeck(").substringBefore("\n}\n")
        for (setter in listOf("vm.setDebugKey(", "vm.setDebugIdx(", "vm.setDebugRms(")) assertEquals(1, deck.occurrences(setter))
        assertFalse("滑杆不启停变声", cards.contains("setHalActive"))
        val dial = cards.substringAfter("private fun VoiceDialControl(")
        assertTrue("只在跨过一格时提交，同一格不重复", dial.contains("if (dial.differs(next, sent.floatValue)) {\n                            sent.floatValue = next"))
        assertTrue("横拖才接管，竖滑仍是滚动页面", dial.contains("detectHorizontalDragGestures("))
        val canvas = dial.indexOf("Canvas(")
        assertTrue("拖动中的位置只在绘制阶段读", canvas > 0 && dial.indexOf("if (dragging) live.floatValue else resting") > canvas)
        for (semantic in listOf("contentDescription = dial.label", "stateDescription = shown + dial.unit", "progressBarRangeInfo = ", "setProgress { target ->")) {
            assertTrue("读屏可以听到并调节：$semantic", dial.contains(semantic))
        }
        assertTrue("整支滑杆不小于 48dp", BusHomeGeometry.DIAL_HEIGHT_DP >= BusHomeGeometry.TOUCH_TARGET_DP)
        assertTrue("没有音色时不可拖，点一下去音色库", dial.contains("if (!enabled) Modifier else Modifier.pointerInput(") && deck.contains("val open = if (hasVoice) onOpenAll else onPickVoice"))
    }

    // ---------- 启动失败恢复卡 ----------

    @Test fun onlyTheKnownTierMismatchOffersTheStandardTier() {
        val known = EngineStartFailure.notice(
            PlainWords.reason(EngineStartFailure.tierPreflight(NativeEngineConfig.Tier.STANDARD.len, NativeEngineConfig.Tier.POWER_SAVE)),
        )
        assertTrue("就是缺省电档这一种，说的是人话：$known", known.contains("没有省电档的版本") && PlainWords.isPlain(known))
        assertTrue(EngineStartFailure.suggestsStandardTier(known, "power_save"))
        val quality = EngineStartFailure.notice(
            PlainWords.reason(EngineStartFailure.tierPreflight(NativeEngineConfig.Tier.STANDARD.len, NativeEngineConfig.Tier.LONG_CONTEXT)),
        )
        assertTrue("高音质档缺图也是这一种", quality.contains("高音质档") && EngineStartFailure.suggestsStandardTier(quality, "long_context"))
        assertFalse("说的不是正在用的档位", EngineStartFailure.suggestsStandardTier(quality, "power_save"))
        assertFalse("已经是标准档就不再建议", EngineStartFailure.suggestsStandardTier(known, "standard"))
        assertFalse(EngineStartFailure.suggestsStandardTier(known, "advanced"))
        for (other in listOf(null, "", "变声启动失败：麦克风被占用", known.replace("标准档", "高级档"), "$known。", known.removePrefix("变声启动失败："))) {
            assertFalse("看不准就不替用户改档位：$other", EngineStartFailure.suggestsStandardTier(other, "power_save"))
        }
    }

    @Test fun recoveryCardHasRealButtonsAndNeverOpensTheMicrophone() {
        val card = src("BusHomeCards.kt").substringAfter("internal fun BusFailureCard(").substringBefore("\n}\n")
        assertTrue(card.contains("WhaleButton(\"切换标准档\", onClick = onSwitchStandard,") && card.contains("WhaleButton(\"换音色\", onClick = onGoModel,"))
        assertTrue("换档位救不了的失败给设置入口", card.contains("WhaleButton(\"查看设置\", onClick = onGoSettings,"))
        assertTrue("读屏会主动读出失败", card.contains("liveRegion = LiveRegionMode.Polite"))
        assertFalse("占自己的一行，不浮在页头上", card.contains("Popup") || card.contains("zIndex") || card.contains("offset("))
        val bus = src("GlassBusScreen.kt")
        val action = bus.substringAfter("onSwitchStandard = {").substringBefore("onGoSettings = onGoSettings,")
        assertTrue("点下去再核对一次", action.contains("!vm.halActive.value") && action.contains("EngineStartFailure.suggestsStandardTier(vm.engineStartError.value, vm.nativeTierSetting.value)"))
        assertTrue(action.contains("vm.setNativeTier(\"standard\")"))
        assertFalse("切回标准档不自动开麦", action.contains("setHalActive(") || action.contains("micPermissionLauncher"))
        assertTrue("恢复卡在主卡上方", bus.indexOf("BusFailureCard(") in 0 until bus.indexOf(".busHeroGlow("))
        assertTrue("失败时回到页面顶部", bus.contains("if (startFailure != null) pageScroll.scrollTo(0)"))
        assertTrue("「查看设置」真的去设置页", src("GlassAppShell.kt").contains("onGoSettings = { openTab(GlassTab.SETTINGS) },"))
    }

    @Test fun earbackAndReplayShareOneCard() {
        val bus = src("GlassBusScreen.kt")
        val listen = bus.substringAfter("// ---- 「听」：耳返监听开关").substringBefore("// ---- 横向音色速切条")
        assertEquals("一层底", 1, listen.occurrences(".background(GlassPalette.busToggleRowSurface())"))
        assertTrue("开关、分隔线、回听依次排列", listen.indexOf("GlassSwitch(") in 0 until listen.indexOf("WhaleHairline(") &&
            listen.indexOf("WhaleHairline(") < listen.indexOf("BusReplayRow(vm = vm, running = running)"))
        val row = src("GlassReplayCard.kt").substringAfter("internal fun BusReplayRow(").substringBefore("private fun ReplayExportDialog(")
        assertFalse("回听行不再自带卡片底", row.contains(".whaleGroupSurface()"))
        for (kept in listOf("保存", "分享", "清空")) assertTrue("T-117 的「$kept」还在", src("GlassReplayCard.kt").contains(kept))
    }
}
