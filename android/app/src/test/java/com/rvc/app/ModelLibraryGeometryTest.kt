/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ModelLibraryGeometryTest {
    private val g = ModelLibraryGeometry

    private fun source(path: String): String =
        listOf(File("src/main/java/com/rvc/app/$path"), File("app/src/main/java/com/rvc/app/$path"))
            .firstOrNull(File::isFile)?.readText() ?: error("Missing source: $path")

    @Test fun bottomPaddingClearsMiniBarGapAndPageBase() {
        val padding = g.gridBottomPaddingDp(miniBarVisible = true)
        assertTrue(padding >= g.MINI_BAR_HEIGHT_DP + g.MINI_BAR_GAP_DP + g.PAGE_BASE_BOTTOM_DP)
    }

    @Test fun withoutMiniBarOnlyPageBaseRemains() {
        assertEquals(g.PAGE_BASE_BOTTOM_DP, g.gridBottomPaddingDp(miniBarVisible = false), 0f)
    }

    @Test fun pageBaseMatchesShellPagePadding() {
        // 【镂空悬浮底栏】页面基础留白改由 Shell 统一给出（胶囊占高 + 手势条 + 安全余量），网格叠加在它之上。
        assertEquals(28f, g.PAGE_BASE_BOTTOM_DP, 0f)
        assertTrue(source("GlassAppShell.kt").contains("PaddingValues(top = safeTop + 6.dp, bottom = FloatingBarGeometry.contentBottomDp(navBottom.value).dp)"))
        val base = FloatingBarGeometry.contentBottomDp(24f)
        assertEquals(base + g.MINI_BAR_HEIGHT_DP + g.MINI_BAR_GAP_DP, g.gridBottomPaddingDp(miniBarVisible = true, baseBottomDp = base), 0f)
        assertEquals(base, g.gridBottomPaddingDp(miniBarVisible = false, baseBottomDp = base), 0f)
    }

    @Test fun coverButtonsKeepAccessibleTouchTargets() {
        assertTrue(g.TOUCH_TARGET_DP >= 48f)
        assertTrue(g.MENU_BUTTON_VISUAL_DP < g.TOUCH_TARGET_DP)
        assertTrue(g.PLAY_BUTTON_VISUAL_DP < g.TOUCH_TARGET_DP)
    }

    @Test fun gridIsTwoSquareColumns() {
        assertEquals(2, g.GRID_COLUMNS)
        assertEquals(1f, g.COVER_ASPECT_RATIO, 0f)
        assertTrue(g.COVER_CORNER_DP in 8f..g.CARD_CORNER_DP)
    }

    @Test fun screenWiresGeometryIntoGridAndMiniBar() {
        val screen = source("GlassRealModelScreen.kt")
        assertTrue(screen.contains("LazyVerticalGrid("))
        assertTrue(screen.contains("GridCells.Fixed(ModelLibraryGeometry.GRID_COLUMNS)"))
        assertTrue(screen.contains("bottom = ModelLibraryGeometry.gridBottomPaddingDp(miniBarVisible, barClearanceDp).dp"))
        // 迷你条 / 任务条落在悬浮胶囊上方，不钻到底栏下面。
        assertEquals(2, Regex(Regex.escape(".padding(bottom = floatingBottom),")).findAll(screen).count())
        // 迷你条只在真的有当前音色时出现，留白与之同源。
        assertTrue(screen.contains("val miniBarVisible = currentRoleInfo != null"))
    }

    @Test fun miniBarHeightComesFromGeometry() {
        val library = source("GlassModelLibrary.kt")
        assertEquals(2, Regex(Regex.escape(".height(G.MINI_BAR_HEIGHT_DP.dp)")).findAll(library).count())
        assertTrue(g.MINI_BAR_HEIGHT_DP >= g.TOUCH_TARGET_DP + 16f)
        assertTrue(library.contains("val key by vm.debugKey.collectAsStateWithLifecycle()"))
        assertTrue(library.contains("style = WhaleType.Tabular"))
        assertEquals(AstraArt.Whale, AstraArt.forVoice("?"))
        assertEquals(AstraArt.forVoice(" 海岸_清亮 "), AstraArt.forVoice("海岸 清亮"))
        assertEquals(6, (0..100).map { AstraArt.forVoice("海岸$it") }.toSet().size)
    }
}
