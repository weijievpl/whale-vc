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

/** 去 AI 味 I1：收起态非对称分栏、名字不再被折行截成「科…」、留空区中心对准物理挖孔。 */
class IslandCapsuleAsymmetryTest {

    private val L = IslandCapsuleLayout
    private fun source(rel: String) = File("src/main/java/com/rvc/app/island/$rel").readText().replace("\r\n", "\n")

    /** 小米 15 Pro 量级：约 411dp 宽、挖孔居中、留空约 28.6dp。 */
    private val screen = 411.4f
    private val center = 205.7f
    private val gap = 28.6f

    @Test
    fun leftColumnFitsFiveCharactersWithoutCrossingTheStatusBarClock() {
        val left = L.leftDp(screen, center, gap)
        assertTrue("左栏落在 76..84dp：$left", left in 76f..84f)
        assertTrue("至少放下 5 个 13sp 汉字（「科比man」完整显示）", L.nameRoomDp(left) >= 5 * 13f)
        val leftEdge = center - L.gapCenterDp(gap, left)
        assertTrue("胶囊左缘不越过左侧时间与图标（约 22% 屏宽）", leftEdge >= screen * L.STATUS_SAFE_LEFT_FRACTION - 0.5f)
        val rightEdge = center - L.gapCenterDp(gap, left) + L.widthDp(gap, left)
        assertTrue("右侧给系统图标留出更多空间", rightEdge - center < L.gapCenterDp(gap, left))
    }

    @Test
    fun leftColumnClampsOnNarrowAndWideScreens() {
        assertEquals(L.LEFT_MIN_DP, L.leftDp(320f, 160f, gap), 0f)
        assertEquals(L.LEFT_MAX_DP, L.leftDp(800f, 400f, gap), 0f)
        assertEquals("宽度未知按最小栏宽", L.LEFT_MIN_DP, L.leftDp(0f, null, gap), 0f)
        assertEquals("没有挖孔按屏幕中线", L.leftDp(screen, screen / 2f, gap), L.leftDp(screen, null, gap), 1e-4f)
        assertTrue("右栏只给 3 柱电平留够余量", L.RIGHT_DP in 34f..36f)
    }

    @Test
    fun anchorAlignsTheGapCenterWithThePunchHole() {
        val rects = listOf(CutoutAnchorCalculator.RectPx(500, 0, 580, 80))
        val offset = 150
        val anchor = CutoutAnchorCalculator.initialCollapsedAnchor(1080, 260, 80, rects, fallbackTopPx = 6, anchorOffsetPx = offset)
        assertEquals("留空区中心 = 挖孔中心 540", 540 - offset, anchor.x)
        val legacy = CutoutAnchorCalculator.initialCollapsedAnchor(1080, 260, 80, rects, fallbackTopPx = 6)
        assertEquals("不传偏移时仍以胶囊中心居中（旧行为不变）", 540 - 130, legacy.x)
        val snapped = CutoutAnchorCalculator.magnetToTopCutout(
            CutoutAnchorCalculator.AnchorPx(30, 10), 1080, 260, 80, rects, magnetBandPx = 48, minimumTopPx = 6, anchorOffsetPx = offset,
        )
        assertEquals(540 - offset, snapped.x)
        val clamped = CutoutAnchorCalculator.initialCollapsedAnchor(1080, 260, 80, rects, anchorOffsetPx = 9999)
        assertTrue("偏移超出胶囊宽也不会越界", clamped.x in 0..(1080 - 260))
    }

    @Test
    fun capsuleAndHostWireTheAsymmetricLayoutAndKeepTheStabilityGuards() {
        val console = source("IslandConsole.kt")
        val capsule = console.substringAfter("fun IslandCollapsedCapsule(").substringBefore("private fun ActionPill(")
        val name = capsule.substringAfter("Row(Modifier.width(leftColumnDp.dp)").substringBefore("Spacer(Modifier.width(holeGapDp.dp))")
        assertTrue("根治「科…」：关闭 softWrap", name.contains("softWrap = false") && name.contains("maxLines = 1"))
        assertTrue("内边距与间距和几何同源", capsule.contains("IslandCapsuleLayout.PADDING_DP.dp") &&
            capsule.contains("Arrangement.spacedBy(IslandCapsuleLayout.SPACING_DP.dp)"))
        val host = source("FloatingIslandHost.kt")
        assertTrue(host.contains("leftColumnDp = capsuleLeftDp,"))
        assertEquals("show 与配置变化都重算左栏", 2, Regex(Regex.escape("capsuleLeftDp = capsuleLeftColumnDp()")).findAll(host).count())
        assertEquals("初次居中与磁吸都按留空区中心对准挖孔", 2, Regex(Regex.escape("anchorOffsetPx = anchorOffsetPx(")).findAll(host).count())
        assertTrue("左栏按物理屏宽计算", host.substringAfter("private fun capsuleLeftColumnDp()").substringBefore("\n    }").contains("displayWidthPx()"))
        assertTrue("旧的居中锚点升级重置", host.contains("prefs.edit().putInt(KEY_X_V6, anchor.x)") && host.contains("KEY_X_V5, KEY_Y_V5)"))
        // #107 / #121：物理屏、配置变化闸门、2px 容差防抖、首次自动居中保持不变。
        for (kept in listOf("maximumWindowMetrics", "IslandLayoutStabilityPolicy.displayChanged(laidOutDisplay, display)",
            "movedBeyondTolerance", "canAutoRecenter", "attachedExpanded != expanded")) {
            assertTrue("缺少 $kept", host.contains(kept))
        }
        assertFalse(host.contains("displayMetrics.widthPixels"))
    }
}
