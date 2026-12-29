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

/** T-121 源码守卫：材质档只有一个来源，三档之间只差画多画少，哪一档都不模糊、不离屏。 */
class MaterialTierGuardTest {

    private val BAR_LENS = "ui/liquid/BarLens.kt"
    private val root = File("src/main/java/com/rvc/app")
    private fun src(rel: String): String = File(root, rel).readText().replace("\r\n", "\n")
    private fun sources(): Map<String, String> = root.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText().replace("\r\n", "\n") }

    private fun String.occurrences(part: String): Int = split(part).size - 1
    private fun usersOf(call: String): Set<String> = sources().filterValues { it.contains(call) }.keys

    @Test fun theTierIsDecidedOnceAndLandsWithTheTheme() {
        assertEquals(setOf("GlassAppShell.kt"), usersOf("MaterialTierPolicy.resolve("))
        val shell = src("GlassAppShell.kt")
        assertEquals(1, shell.occurrences("MaterialTierPolicy.resolve(materialDevice, skin, powerSaver, reduceMotion)"))
        assertTrue("和主题同一个快照落位", shell.contains("remember(skin, resolvedThemeMode, themeAccent, material) {\n        GlassPalette.applyTheme(skin, resolvedThemeMode, themeAccent, material)"))
        assertTrue("省电模式只在界面可见时监听", shell.contains("val powerSaver by powerSaverChanges.collectAsStateWithLifecycle(initialValue = powerSaverAtStart)"))
        val palette = src("GlassPalette.kt")
        assertEquals("别处不能改档位", 1, Regex("(?m)^\\s*material = decision$").findAll(palette).count())
        assertTrue(palette.contains("MaterialDecision(MaterialTier.BALANCED, MaterialTierReason.DEVICE))\n        private set"))
        assertEquals("界面问的是「要不要画」，不自己比档位", emptySet<String>(), usersOf("MaterialTier.HIGH") + usersOf("MaterialTier.LOW") - setOf("GlassPalette.kt", "MaterialTierPolicy.kt"))
    }

    /** 投影会多建一层，所以全站只有一个入口，纯平档在那里统一关掉。 */
    @Test fun everyShadowGoesThroughTheTier() {
        val raw = Regex("(?<!\\w)shadow\\(")
        assertEquals(setOf("MaterialSurface.kt"), sources().filterValues { raw.containsMatchIn(it) }.keys)
        assertEquals(1, raw.findAll(src("MaterialSurface.kt")).count())
        assertTrue(src("MaterialSurface.kt").contains("if (elevation <= 0.dp || GlassPalette.flatMaterial()) this else shadow("))
        assertEquals("也不从图层里绕过去", setOf("MaterialSurface.kt"), usersOf("shadowElevation"))
        assertTrue("会渐变的投影同样听档位的", src("MaterialSurface.kt").contains("if (GlassPalette.flatMaterial()) this else graphicsLayer {\n        shadowElevation = elevation.value.toPx()"))
    }

    /**
     * 红线：三档都没有模糊、没有离屏层；许可证页里的库名不算。
     * 背景采样只有一个例外：老板点名（T-152）给底栏那颗胶囊做真折射，全在 BarLens.kt 里，别的文件一律不许用。
     */
    @Test fun nothingBlursOrRendersOffscreen() {
        for (banned in listOf("dev.chrisbanes.haze", "hazeEffect", "rememberHazeState", "layerBackdrop(", "createBlurEffect", "renderEffect =", ".blur(", "CompositingStrategy.Offscreen", "fadeVerticalEdges(", "BlendMode.DstIn")) {
            val allowed = if (banned == "layerBackdrop(") setOf(BAR_LENS) else emptySet()
            assertEquals("全站禁止 $banned", allowed, usersOf(banned))
        }
        assertEquals("采样背景的库只有底栏能用", setOf(BAR_LENS), usersOf("com.kyant.backdrop"))
        assertEquals("折射只由外壳交给底栏", setOf(BAR_LENS, "GlassAppShell.kt"), usersOf("rememberBarLens("))
    }

    /** 画法放在顶层：捕获不到局部变量，引用也永远是同一个，重组时缓存才不会作废；画笔只在建缓存时新建，不在每帧里。 */
    @Test fun cachedDrawingsAreTopLevelAndAllocateOnlyWhileBuilding() {
        val declaration = Regex("(?m)^(?:private|internal) val (\\w+Draw): CacheDrawScope\\.\\(.*\\) -> DrawResult = \\{")
        for ((file, text) in sources()) {
            val drawings = declaration.findAll(text).associate { it.groupValues[1] to text.substring(it.range.last + 1).substringBefore("\n}\n") }
            val calls = text.replace("Modifier.drawCached(key: K", "").split("drawCached(").drop(1)
            for (call in calls) {
                val args = call.substring(0, closing(call))
                val build = args.trimEnd(' ', '\n', ',').substringAfterLast(',').trim()
                assertTrue("$file：drawCached 的画法要写成顶层 val，而不是就地的 lambda：$build", build in drawings.keys)
            }
            for ((name, body) in drawings) {
                val perFrame = body.substring(body.indexOf("onDraw"))
                for (fresh in listOf("Brush.", "Stroke(", "Path()", "PathEffect.", "listOf(", "FloatArray(", "createOutline(")) {
                    assertFalse("$file 的 $name 每帧都在新建 $fresh", perFrame.contains(fresh))
                }
            }
        }
        assertTrue(usersOf("drawCached(").containsAll(setOf("MaterialSurface.kt", "GlassBackdrop.kt", "BusHomeCards.kt")))
    }

    private fun closing(text: String): Int {
        var depth = 1
        for (i in text.indices) {
            if (text[i] == '(') depth++
            if (text[i] == ')' && --depth == 0) return i
        }
        error("括号不配平")
    }

    /** 按压微光：动画值只在绘制阶段读，没按的时候一笔不画，节点回收时把光熄掉。 */
    @Test fun thePressGlowNeverRecomposes() {
        val text = src("MaterialSurface.kt")
        val node = text.substringAfter("private class MaterialPressNode(")
        assertEquals(1, node.occurrences("lit.value"))
        assertTrue(node.indexOf("onDrawWithContent {") in 0 until node.indexOf("lit.value"))
        assertTrue(node.contains("if (strength > 0f) drawOutline("))
        assertTrue(node.substringAfter("override fun onDetach() {").substringBefore("\n    }\n").contains("lit = Animatable(0f)"))
        for (banned in listOf("@Composable", "composed", "collectIsPressedAsState", "animateFloatAsState")) assertFalse(text.contains(banned))
        assertEquals("整张可点的音色卡与材质卡", setOf("CommunityCard.kt", "GlassSettingsScreen.kt", "LocalVoiceCard.kt", "MaterialSurface.kt", "VoiceCard.kt"), usersOf(".materialPress("))
    }

    @Test fun flatTierPaintsNoFog() {
        val backdrop = src("GlassBackdrop.kt")
        val fog = backdrop.substringAfter("private val FrostFogCacheBlock: CacheDrawScope.() -> DrawResult = {\n").substringBefore("\n}\n")
        assertTrue(fog.startsWith("    if (!GlassPalette.flatMaterial()) {"))
        assertTrue("什么都不铺，露出页面底色", fog.substringAfter("} else {").contains("onDrawBehind { }"))
        assertFalse("页面底就是外壳的 Bg，不再叠一层和卡片同色的底", src("GlassAppShell.kt").contains("GlassPalette.Surface"))
    }

    /** 省电模式靠系统通知，不轮询；停止收集时两处监听都注销。 */
    @Test fun powerSaverIsListenedToNotPolled() {
        val monitor = src("MaterialTierMonitor.kt")
        val close = monitor.substringAfter("awaitClose {").substringBefore("\n        }\n")
        assertTrue(close.contains("unregisterReceiver(receiver)") && close.contains("unregisterContentObserver(observer)"))
        assertTrue(monitor.contains("PowerManager.ACTION_POWER_SAVE_MODE_CHANGED") && monitor.contains("ContextCompat.RECEIVER_NOT_EXPORTED"))
        for (banned in listOf("delay(", "while (", "Timer", "ACTION_BATTERY_CHANGED")) assertFalse("不轮询：$banned", monitor.contains(banned))
    }

    @Test fun settingsTellTheTruthAboutTheTier() {
        val settings = src("GlassSettingsScreen.kt")
        val appearance = settings.substringAfter("SettingsSubLabel(\"界面材质\")").substringBefore("SectionLabel2(")
        assertTrue("卡片变成纯色时说一句为什么，平时不多话", appearance.substringAfter("if (developerUnlocked || GlassPalette.flatMaterial()) {")
            .trimStart().startsWith("Text(MaterialTierPolicy.caption(GlassPalette.material), "))
        assertTrue("诊断报告里也写明", src("RvcViewModel.kt").contains(".append(\" material=\").append(GlassPalette.material.tier.name)"))
    }
}
