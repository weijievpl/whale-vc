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

/** 第一波 2：五页页头与通道状态胶囊统一，各页口径一致，不再误报「注入异常」。 */
class PageHeaderUnificationTest {

    private fun source(rel: String): String = File("src/main/java/com/rvc/app/$rel").readText()

    @Test
    fun channelPillDuringStartupIsCalmInsteadOfDanger() {
        fun pill(starting: Boolean, opening: Boolean = false, injecting: Boolean = false) = BusStatusProjection.channelPill(
            running = true,
            injectOpening = opening,
            injectRunning = injecting,
            injectMode = InjectMode.SHIZUKU,
            hasTargets = true,
            starting = starting,
        )
        val startingPill = pill(starting = true)
        assertEquals(BusStatusProjection.STARTING_PILL, startingPill.label)
        assertEquals(WhaleStatusPillPolicy.Health.Warn, startingPill.health)
        // 启动期结束后注入仍未建立，才如实报「注入未就绪」。
        assertEquals(WhaleStatusPillPolicy.Health.Danger, pill(starting = false).health)
        // 已在注入、正在建链都优先于启动中。
        assertEquals("Shizuku 注入中", pill(starting = true, injecting = true).label)
        assertEquals("正在建立通道…", pill(starting = true, opening = true).label)
        // 仅试听模式启动中也不报红。
        val normal = BusStatusProjection.channelPill(
            running = true, injectOpening = false, injectRunning = false,
            injectMode = InjectMode.NORMAL, hasTargets = false, starting = false,
        )
        assertEquals(WhaleStatusPillPolicy.Health.Normal, normal.health)
    }

    @Test
    fun allFivePagesShareHeaderAndHonestChannelPill() {
        for ((file, title) in listOf(
            "GlassBusScreen.kt" to "鲸变",
            "GlassRackScreen.kt" to "机架",
            "GlassOfflineConvert.kt" to "变声工坊",
            "GlassSettingsScreen.kt" to "设置",
        )) {
            assertTrue("$file 必须用共用页头 + 通道胶囊",
                source(file).contains("WhalePageHeader(title = \"$title\") { GlobalChannelPill(vm, onClick = onGoVmic) }"))
        }
        val library = source("GlassModelLibrary.kt")
        assertTrue(library.contains("WhalePageHeader("))
        assertTrue(source("GlassRealModelScreen.kt").contains("GlobalChannelPill(vm, onClick = onGoVmic)"))
        val header = source("GlassPageHeader.kt")
        assertTrue("页头标题统一用 28sp 页标题令牌", header.contains("fontSize = GlassPalette.Compact.PageTitle.sp"))
        assertTrue("页头标题带读屏标题语义", header.contains("Modifier.semantics { heading() }"))
        assertTrue("通道胶囊带启动期口径", header.contains("starting = engineStartStatus != null"))
    }

    @Test
    fun noLivePageInventsItsOwnInjectionFault() {
        for (file in listOf(
            "GlassBusScreen.kt", "GlassRealModelScreen.kt", "GlassModelLibrary.kt",
            "GlassRackScreen.kt", "GlassOfflineConvert.kt", "GlassSettingsScreen.kt", "GlassAppShell.kt",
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
        assertTrue(source("GlassAppShell.kt").contains("MODEL(\"音色\""))
    }

    @Test
    fun shellWiresChannelDrawerAndBusTabDot() {
        val shell = source("GlassAppShell.kt")
        assertEquals("五页的通道胶囊都打开同一个通道抽屉", 5,
            Regex(Regex.escape("onGoVmic = { showVmicDrawer = true }")).findAll(shell).count())
        assertTrue(shell.contains("WORKSHOP(\"工坊\""))
        assertTrue(shell.contains("tabsCount = tabs.size"))
        assertTrue(source("UiAudit.kt").contains("GlassTab.visible[step.tab].auditKey"))
        val barIdx = shell.indexOf("WhaleSlidingBottomBar(")
        val dotIdx = shell.indexOf("BusTabStatusDot(vm", barIdx)
        assertTrue("底栏总线图标必须找回运行点", barIdx >= 0 && dotIdx > barIdx)
        val header = source("GlassPageHeader.kt")
        val dot = header.substring(header.indexOf("fun BusTabStatusDot("))
        assertTrue("运行点启动 / 建链期不误报", dot.contains("BusStatusProjection.heroFault("))
        assertTrue("运行点描边取自 GlassPalette", dot.contains("GlassPalette.bottomNavDotRim()"))
        assertTrue(source("GlassPalette.kt").contains("fun bottomNavDotRim(): Color"))
    }
}
