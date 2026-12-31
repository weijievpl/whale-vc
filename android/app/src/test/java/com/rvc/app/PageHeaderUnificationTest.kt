/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.inject.InjectMode
import com.rvc.app.ui.design.WhaleStatusPillPolicy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第一波 2：各页页头与通道状态胶囊统一，各页口径一致，不再误报「注入异常」。 */
class PageHeaderUnificationTest {

    private fun source(rel: String): String = File("src/main/java/com/rvc/app/$rel").readText()

    @Test
    fun channelPillDuringStartupIsCalmInsteadOfDanger() {
        fun pill(starting: Boolean, opening: Boolean = false, reach: MicCheck.Reach? = MicCheck.Reach.BROKEN) =
            BusStatusProjection.channelPill(running = true, injectOpening = opening, injectMode = InjectMode.SHIZUKU, reach = reach, starting = starting)
        val startingPill = pill(starting = true)
        assertEquals(BusStatusProjection.STARTING_PILL, startingPill.label)
        assertEquals("还没有结论，和底栏的点一样是灰的", WhaleStatusPillPolicy.Health.Idle, startingPill.health)
        // 启动期结束后通道仍没接上，才如实报出来。
        assertEquals(WhaleStatusPillPolicy.Health.Danger, pill(starting = false).health)
        assertEquals("正在打开通道…", pill(starting = true, opening = true).label)
        assertEquals("还没查清时不先报喜", BusStatusProjection.CHECKING_PILL, pill(starting = false, reach = null).label)
    }

    @Test
    fun allPagesShareHeaderAndHonestChannelPill() {
        // 没有底栏席位的两页要给返回，有席位的不给。
        for ((file, args) in listOf(
            "GlassBusScreen.kt" to "title = \"鲸变\"",
            "GlassSettingsScreen.kt" to "title = \"设置\"",
            "GlassRackScreen.kt" to "title = \"机架\", onBack = onBack",
            "GlassOfflineConvert.kt" to "title = \"变声工坊\", onBack = onBack",
        )) {
            assertTrue("$file 必须用共用页头 + 通道胶囊",
                source(file).contains("WhalePageHeader($args) { GlobalChannelPill(vm, onClick = onGoVmic) }"))
        }
        val library = source("GlassModelLibrary.kt")
        assertTrue(library.contains("WhalePageHeader("))
        assertTrue(source("GlassRealModelScreen.kt").contains("GlobalChannelPill(vm, onClick = onGoVmic)"))
        val header = source("GlassPageHeader.kt")
        assertTrue("页头标题统一用 24sp 页标题令牌", header.contains("fontSize = GlassPalette.Compact.PageTitle.sp"))
        assertTrue("页头标题带读屏标题语义", header.contains("Modifier.semantics { heading() }"))
        assertTrue("通道胶囊带启动期口径", header.contains("starting = engineStartStatus != null"))
    }

    @Test
    fun noLivePageInventsItsOwnInjectionFault() {
        for (file in listOf(
            "GlassBusScreen.kt", "GlassRealModelScreen.kt", "GlassModelLibrary.kt",
            "GlassRackScreen.kt", "GlassSettingsScreen.kt", "GlassAppShell.kt",
        )) {
            val text = source(file)
            assertFalse("$file 不得自拼 halActive && !injectRunning（仅试听会误报注入异常）", text.contains("halActive && !injectRunning"))
            assertFalse("$file 不得再用旧 GlobalEnginePill", text.contains("GlobalEnginePill("))
        }
    }

    @Test
    fun voicePageTitleMatchesItsTab() {
        val library = source("GlassModelLibrary.kt")
        assertTrue("页标题与底栏「音色」对应", library.contains("title = \"音色库\""))
        assertFalse("旧标题「模型库」不再作为页标题", library.contains("\"模型库\","))
        assertFalse("不再单独使用 26sp 页标题", library.contains("fontSize = 26.sp"))
        assertEquals("音色", GlassTab.MODEL.label)
    }

    @Test
    fun shellWiresChannelDrawerAndBusTabDot() {
        val shell = source("GlassAppShell.kt")
        assertEquals("五页的通道胶囊都打开同一个通道抽屉", 5,
            Regex(Regex.escape("onGoVmic = { showVmicDrawer = true }")).findAll(shell).count())
        val barIdx = shell.indexOf("WhaleSlidingBottomBar(")
        val dotIdx = shell.indexOf("BusTabStatusDot(vm", barIdx)
        assertTrue("底栏总线图标必须找回运行点", barIdx >= 0 && dotIdx > barIdx)
        val header = source("GlassPageHeader.kt")
        val dot = header.substring(header.indexOf("fun BusTabStatusDot("))
        assertTrue("运行点启动 / 建链期不误报", dot.contains("vm.micCheck.collectAsStateWithLifecycle()"))
        assertTrue("运行点描边取自 GlassPalette", dot.contains("GlassPalette.bottomNavDotRim()"))
        assertTrue(source("GlassPalette.kt").contains("fun bottomNavDotRim(): Color"))
    }
}
