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

/** T-119 PR 3：设置页日夜海景双卡、强调色与照片背景，音色库的第一步与迷你条。 */
class SettingsSceneAndLibraryTest {

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")
    private val settings by lazy { src("GlassSettingsScreen.kt") }

    // ---------- 深浅模式 ----------

    @Test fun pickingASceneFixesThatModeAndFollowingTheSystemIsASeparateSwitch() {
        val p = ThemeModePolicy
        assertEquals(listOf("light", "dark"), p.SCENES)
        assertFalse(p.followsSystem("light"))
        assertFalse(p.followsSystem("dark"))
        assertTrue(p.followsSystem(p.AUTO))
        assertTrue("读不懂的旧值按跟随系统", p.followsSystem("dim"))
        for (effective in p.SCENES) {
            assertEquals("跟随系统时，勾打在此刻生效的那一张", effective, p.shown(p.AUTO, effective))
            assertEquals("固定以后不看系统", "light", p.shown("light", effective))
            assertEquals("关掉开关画面不跳变", effective, p.afterToggle(followSystem = false, effective = effective))
            assertEquals(p.AUTO, p.afterToggle(followSystem = true, effective = effective))
        }
        val saved = src("RvcViewModel.kt").substringAfter("fun setGlassThemeMode(value: String) {").substringBefore("\n    }\n")
        for (value in p.SCENES + p.AUTO) assertTrue("ViewModel 认得 $value", saved.contains("\"$value\""))
        assertTrue(settings.contains("vm.setGlassThemeMode(ThemeModePolicy.afterToggle(it, GlassPalette.themeMode))"))
    }

    @Test fun sceneCardsAreRadioButtonsDrawnOnce() {
        val cards = src("ThemeSceneCards.kt")
        assertTrue(cards.contains(".selectableGroup()") && cards.contains(".selectable(selected = selected, interactionSource = interaction, indication = LocalIndication.current, role = Role.RadioButton) {\n                haptics.picked(already = selected)\n                onClick()\n            }"))
        assertTrue("选中时打勾，不只靠颜色", cards.contains("WhaleGlyphIcon(WhaleGlyph.CHECK, tint = GlassPalette.OnPrimary"))
        assertTrue("整张卡都能点，图加名字远高于 48dp", SettingsGeometry.SCENE_HEIGHT_DP + WhaleDialogPolicy.SLOT_DP >= 48f && cards.contains("heightIn(min = WhaleDialogPolicy.SLOT_DP.dp)"))
        val scene = cards.substringAfter("private fun Modifier.seascape(day: Boolean): Modifier = ").substringBefore("\n}\n")
        assertTrue("路径与画笔只建一次", scene.startsWith("drawWithCache {"))
        assertFalse("绘制阶段不再新建路径或画笔", scene.substringAfter("onDrawBehind {").let { it.contains("Path()") || it.contains("Brush.") })
        for (banned in listOf("saveLayer", "BlendMode", ".blur(", "Color(0x", "rememberInfiniteTransition")) assertFalse("海景不用 $banned", cards.contains(banned))
    }

    // ---------- 强调色与照片 ----------

    @Test fun accentStatusTellsWhatIsReallyInEffect() {
        val g = SettingsGeometry
        val blue = 0xFF5B8CFF.toInt()
        assertEquals("海蓝 · 色相 222°", g.accentStatus(chosen = blue, fromPhoto = false, skin = "frost"))
        assertEquals("自己选的优先于照片取色", "玫瑰 · 色相 337°", g.accentStatus(chosen = 0xFFE84C88.toInt(), fromPhoto = true, skin = "clay"))
        assertEquals("旧版本存下的灰没有色相，如实写自选", "自选", g.accentStatus(chosen = 0xFF808080.toInt(), fromPhoto = false, skin = "eng"))
        assertEquals("取自照片", g.accentStatus(chosen = null, fromPhoto = true, skin = "frost"))
        for (skin in listOf("frost", "eng")) {
            assertEquals("默认仍是暖珊瑚", "默认 · 珊瑚", g.accentStatus(chosen = null, fromPhoto = false, skin = skin))
            assertEquals("复位按钮写清楚会回到哪种颜色", "默认珊瑚", g.accentReset(skin))
        }
        assertEquals("默认 · 陶土", g.accentStatus(chosen = null, fromPhoto = false, skin = "clay"))
        assertEquals("默认陶土", g.accentReset("clay"))
        assertEquals(0xFFEC6A4A.toInt(), ThemeAccentResolver.skinDefaultPrimary("frost", light = true))
    }

    /** T-129：色带的画笔只建一次；T-173：拖着时全站的颜色跟着变但不写盘，设置页自己不重组，松手才存下来。 */
    @Test fun draggingTheAccentPreviewsWithoutSaving() {
        val file = src("AccentBar.kt")
        val bar = file.substringAfter("internal fun AccentBar(").substringBefore("\n}\n")
        assertTrue("拖动中只预览", bar.contains("preview.intValue = AccentHue.argbAt(at)\n                if (dragging) onPreview(preview.intValue) else onPick(preview.intValue)"))
        assertTrue("松手才写回，没动过就不写", bar.contains("dragging = down\n                if (!down && preview.intValue != 0) onPick(preview.intValue)"))
        assertTrue("新颜色落定后读数自己换过去，不会闪回旧名字", bar.contains("val preview = remember(chosen) { mutableIntStateOf(0) }"))
        val composed = bar.substringBefore("        SlideBar(")
        assertFalse("组合里不读预览值", composed.contains("preview.intValue"))
        assertTrue(composed.contains("AccentReadout(preview, resting, status)"))
        assertTrue("停着时画真正在用的颜色，动起来才取色带上的那一格", bar.contains("Color(if (at == place) resting else AccentHue.argbAt(at))"))
        val band = file.substringAfter("private val accentBandDraw: CacheDrawScope.(AccentBand) -> DrawResult = { band ->").substringBefore("\n}\n")
        assertTrue(band.substringBefore("onDrawBehind {").contains("Brush.horizontalGradient("))
        assertTrue(bar.contains("Modifier.drawCached(AccentBand(GlassPalette.accentBandRim(), rtl), accentBandDraw)"))
        for (banned in listOf("Color(0x", ".blur(", "saveLayer", "rememberInfiniteTransition", "!!")) assertFalse("渐变条不用 $banned", file.contains(banned))
    }

    @Test fun removingThePhotoKeepsTheAccentTheUserPicked() {
        val store = src("theme/CustomThemeStore.kt")
        val remove = store.substringAfter("fun removePhoto(){").substringBefore("}\n")
        assertTrue(remove.contains("imageFile.delete()") && remove.contains("remove(\"photo_color\")") && remove.contains("changed()"))
        assertFalse("自选强调色不能被顺手清掉", remove.contains("\"accent\""))
        assertTrue("还原默认色有单独的按钮，只在真的选过时出现",
            src("AccentBar.kt").contains("if (chosen != null) {\n                WhaleButton(SettingsGeometry.accentReset(skin), onClick = onReset,"))
        assertTrue(settings.contains("chosen = chosenAccent,") && settings.contains("onReset = { themeStore.setAccent(Color.Transparent.toArgb()) },"))
        assertTrue("透明色就是「不指定」", store.contains("if ((color ushr 24) == 0) { prefs.edit().remove(\"accent\").apply(); changed(); return }"))
    }

    @Test fun photoControlsAppearOnlyWhenTheyDoSomething() {
        val photo = settings.substringAfter("visible = photoOpen,").substringBefore("title = \"减弱动效\"")
        val gated = photo.substringAfter("if (customBackground) {")
        assertTrue("没有照片时没有淡化滑杆", gated.contains("WhaleSlider(\"淡化\", fade,") && !photo.substringBefore("if (customBackground) {").contains("WhaleSlider("))
        assertTrue(gated.contains("GlassActionButton(\"移除照片\""))
        assertTrue("导入完成会自己刷新，不靠重进页面", settings.contains("val customBackground = remember(themeStore, appearanceVersion) { themeStore.image() != null }"))
        val row = src("WhaleGroup.kt").substringAfter("internal fun WhaleRow(").substringBefore("internal fun WhaleSwitchRow(")
        assertTrue("可展开的行报告展开状态", row.contains("if (expanded) \"已展开\" else \"已收起\"") && row.contains("WhaleGlyphIcon(WhaleGlyph.EXPAND"))
    }

    @Test fun allThreeMaterialsStaySelectable() {
        val group = settings.substringAfter("SettingsSubLabel(\"界面材质\")").substringBefore("// ===== 2.")
        for (skin in listOf("eng", "frost", "clay")) assertTrue("缺少 $skin", group.contains("SkinCard(\"$skin\", ") && group.contains("skin, vm::setGlassSkin)"))
        assertTrue(group.contains("Modifier.selectableGroup()"))
    }

    // ---------- 音色库 ----------

    @Test fun anEmptyLibraryOffersARealFirstStep() {
        val screen = src("GlassRealModelScreen.kt")
        assertTrue(screen.contains("FirstVoiceCard(onStarters = { showStarters = true }, onCommunity = { sourceTab = ModelSearchPolicy.COMMUNITY })"))
        val card = screen.substringAfter("private fun FirstVoiceCard(").substringBefore("\n}\n")
        assertTrue(card.contains("WhaleButton(\"试机音色\", onClick = onStarters,") && card.contains("WhaleButton(\"社区广场\", onClick = onCommunity,"))
        assertTrue("导入在「我的音色」顶部就够得着", screen.contains("ModelActionPill(\"导入\", onClick = { showImportChooser = true })"))
        assertTrue("大格子只在一个音色都没有时才摆，不和顶上的「导入」重复", screen.contains("if (roles.isEmpty()) gridItem(\"import-tile\") { ImportModelTile(onClick = { showImportChooser = true }) }"))
    }

    @Test fun miniBarShowsTheLivePitchAndKeepsBothActions() {
        val bar = src("GlassModelLibrary.kt").substringAfter("internal fun CurrentVoiceMiniBar(").substringBefore("\n}\n")
        assertTrue("音调与参数弹层同源", bar.contains("val key by vm.debugKey.collectAsStateWithLifecycle()") && bar.contains("BusHomeCopy.signed(VoiceParamText.parseKey(key))"))
        assertTrue("数字等宽，不左右跳", bar.contains("style = WhaleType.Tabular"))
        assertTrue(bar.contains("onClickLabel = \"调节音色参数\", onClick = onOpenParams)") && bar.contains("contentDescription = \"音色参数\""))
        assertTrue(bar.contains("onClick = onTogglePreview)"))
        assertEquals("两个动作都是 48dp 热区", 2, bar.split("Modifier.size(G.TOUCH_TARGET_DP.dp)").size - 1)
    }
}
