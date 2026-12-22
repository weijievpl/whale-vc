/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真机验收：收起态改回左右对称（I1 的非对称分栏让胶囊外轮廓中心偏左约 24dp）。
 * 胶囊外轮廓几何中心 == 留空区中心 == 挖孔中心；名字仍关闭 softWrap，不会被截成「科…」。
 */
class IslandCapsuleSymmetryTest {

    private val L = IslandCapsuleLayout
    private fun source(rel: String) = File("src/main/java/com/rvc/app/island/$rel").readText().replace("\r\n", "\n")

    /** 小米 15 Pro 量级：约 411dp 宽、挖孔居中、留空约 28.6dp。 */
    private val screen = 411.4f
    private val center = 205.7f
    private val gap = 28.6f

    @Test
    fun capsuleCenterIsTheGapCenterForEveryWidth() {
        for (g in listOf(4f, 28.6f, 40f)) {
            for (side in listOf(L.SIDE_MIN_DP, 60f, L.SIDE_MAX_DP)) {
                assertEquals("留空区中心恒为胶囊宽度的一半", L.widthDp(g, side) / 2f, L.gapCenterDp(g, side), 1e-4f)
            }
        }
    }

    @Test
    fun onXiaomi15ProTheOutlineCenterSitsOnThePunchHoleWithinTwoPixels() {
        val density = 3.5f
        val displayWidthPx = 1440
        val hole = CutoutAnchorCalculator.RectPx(670, 0, 770, 100)
        val g = L.gapDp(hole.width, density)
        val side = L.sideDp(displayWidthPx / density, hole.centerX / density, g)
        val pillWidthPx = (L.widthDp(g, side) * density).toInt()
        // 宿主不再传非对称偏移：直接以胶囊自身中心对准挖孔中心。
        val anchor = CutoutAnchorCalculator.initialCollapsedAnchor(displayWidthPx, pillWidthPx, 100, listOf(hole), fallbackTopPx = 21)
        val outlineCenter = anchor.x + pillWidthPx / 2f
        assertTrue("外轮廓中心 = 挖孔中心（2px 容差）：$outlineCenter", kotlin.math.abs(outlineCenter - hole.centerX) <= 2f)
        assertTrue("外轮廓中心 = 屏幕正中（2px 容差）", kotlin.math.abs(outlineCenter - displayWidthPx / 2f) <= 2f)
    }

    @Test
    fun sideColumnsFitTheNameAndMoveClearOfTheStatusBarClock() {
        val side = L.sideDp(screen, center, gap)
        assertTrue("两栏落在 58..62dp：$side", side in 58f..62f)
        assertTrue("「科比man」约 48dp，完整显示", L.nameRoomDp(side) >= 48f)
        val leftEdge = center - L.widthDp(gap, side) / 2f
        val safeLine = screen * L.STATUS_SAFE_LEFT_FRACTION
        assertTrue("胶囊左缘离开状态栏时间与图标：$leftEdge", leftEdge >= safeLine + 15f)
        val rightEdge = center + L.widthDp(gap, side) / 2f
        assertEquals("左右外缘到挖孔中心的距离相等", center - leftEdge, rightEdge - center, 1e-3f)
    }

    @Test
    fun sideColumnClampsOnNarrowAndWideScreens() {
        assertEquals(L.SIDE_MIN_DP, L.sideDp(320f, 160f, gap), 0f)
        assertEquals(L.SIDE_MAX_DP, L.sideDp(800f, 400f, gap), 0f)
        assertEquals("宽度未知按最小栏宽", L.SIDE_MIN_DP, L.sideDp(0f, null, gap), 0f)
        assertEquals("没有挖孔按屏幕中线", L.sideDp(screen, screen / 2f, gap), L.sideDp(screen, null, gap), 1e-4f)
    }

    @Test
    fun anchorCalculatorStillHonoursAnExplicitOffset() {
        val rects = listOf(CutoutAnchorCalculator.RectPx(500, 0, 580, 80))
        val offset = 150
        val anchor = CutoutAnchorCalculator.initialCollapsedAnchor(1080, 260, 80, rects, fallbackTopPx = 6, anchorOffsetPx = offset)
        assertEquals("显式偏移：该点 = 挖孔中心 540", 540 - offset, anchor.x)
        val centered = CutoutAnchorCalculator.initialCollapsedAnchor(1080, 260, 80, rects, fallbackTopPx = 6)
        assertEquals("不传偏移时以胶囊中心居中", 540 - 130, centered.x)
        val snapped = CutoutAnchorCalculator.magnetToTopCutout(
            CutoutAnchorCalculator.AnchorPx(30, 10), 1080, 260, 80, rects, magnetBandPx = 48, minimumTopPx = 6,
        )
        assertEquals("拖拽磁吸同样以胶囊中心对准挖孔", 540 - 130, snapped.x)
        val clamped = CutoutAnchorCalculator.initialCollapsedAnchor(1080, 260, 80, rects, anchorOffsetPx = 9999)
        assertTrue("偏移超出胶囊宽也不会越界", clamped.x in 0..(1080 - 260))
    }

    @Test
    fun capsuleAndHostWireTheSymmetricLayoutAndKeepTheStabilityGuards() {
        val console = source("IslandConsole.kt")
        val capsule = console.substringAfter("fun IslandCollapsedCapsule(").substringBefore("private fun ActionPill(")
        val name = capsule.substringAfter("Row(Modifier.width(sideColumnDp.dp)").substringBefore("Spacer(Modifier.width(holeGapDp.dp))")
        assertTrue("根治「科…」：关闭 softWrap", name.contains("softWrap = false") && name.contains("maxLines = 1"))
        assertTrue("右栏与左栏等宽", capsule.contains("Box(Modifier.width(sideColumnDp.dp)"))
        assertTrue("内边距与间距和几何同源", capsule.contains("IslandCapsuleLayout.PADDING_DP.dp") &&
            capsule.contains("Arrangement.spacedBy(IslandCapsuleLayout.SPACING_DP.dp)"))
        val host = source("FloatingIslandHost.kt")
        assertTrue(host.contains("val side = capsuleSideDp\n"))
        assertEquals("胶囊与控制台底下那一份同宽", 2, Regex("sideColumnDp = side,").findAll(host).count())
        val measure = host.substringAfter("private fun measureDisplay() {").substringBefore("\n    }\n")
        assertTrue("每次挂窗口（含旋转 / 折叠之后）都重算栏宽", measure.contains("capsuleSideDp = capsuleSideColumnDp()") &&
            host.substringAfter("private fun attach(").substringBefore("\n    }\n").contains("measureDisplay()"))
        assertFalse("不再传非对称偏移", host.contains("anchorOffsetPx = anchorOffsetPx("))
        assertTrue("栏宽按物理屏宽计算", host.substringAfter("private fun capsuleSideColumnDp()").substringBefore("\n    }").contains("displayWidthPx()"))
        assertTrue("锚点升级到 v7 重新居中一次", host.contains("prefs.edit().putInt(KEY_X_V7, anchor.x)") &&
            host.contains("KEY_X_V6, KEY_Y_V6)"))
        // #107 / #121：物理屏、配置变化闸门、2px 容差防抖、首次自动居中保持不变。
        for (kept in listOf("maximumWindowMetrics", "IslandLayoutStabilityPolicy.displayChanged(laidOutDisplay, display)",
            "movedBeyondTolerance", "canAutoRecenter", "IslandStagePolicy.step(window?.kind, target)")) {
            assertTrue("缺少 $kept", host.contains(kept))
        }
        assertFalse(host.contains("displayMetrics.widthPixels"))
    }
}
