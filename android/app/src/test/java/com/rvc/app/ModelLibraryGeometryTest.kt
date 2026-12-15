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
        assertEquals(28f, g.PAGE_BASE_BOTTOM_DP, 0f)
        assertTrue(source("GlassAppShell.kt").contains("PaddingValues(top = safeTop + 6.dp, bottom = 28.dp)"))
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
        assertTrue(screen.contains("bottom = ModelLibraryGeometry.gridBottomPaddingDp(miniBarVisible).dp"))
        assertTrue(screen.contains(".padding(bottom = ModelLibraryGeometry.MINI_BAR_GAP_DP.dp)"))
        // 迷你条只在真的有当前音色时出现，留白与之同源。
        assertTrue(screen.contains("val miniBarVisible = currentRoleInfo != null"))
    }

    @Test fun miniBarHeightComesFromGeometry() {
        assertTrue(source("GlassModelLibrary.kt").contains(".height(G.MINI_BAR_HEIGHT_DP.dp)"))
    }
}
