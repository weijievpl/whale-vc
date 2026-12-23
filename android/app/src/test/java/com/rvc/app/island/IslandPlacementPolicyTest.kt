/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-120 / T-129：控制台能拖到哪、停在哪，以及收起时一定回到挖孔正中。数值按小米 15 Pro 的量级取。 */
class IslandPlacementPolicyTest {

    private val place = IslandPlacementPolicy
    private val density = 3.5f
    private val screenW = 1440
    private val screenH = 3200
    private val hole = CutoutAnchorCalculator.RectPx(670, 0, 770, 100)
    private val panelW = place.panelWidthPx(screenW, density)
    private val panelH = (IslandConsoleLayout.heightDp(pads = true) * density).toInt()
    private val upright = place.reach(screenW, screenH, statusBarPx = 126, sideGesturePx = 0, bottomInsetPx = 56, density = density)
    private val sideways = place.reach(screenH, screenW, statusBarPx = 126, sideGesturePx = 0, bottomInsetPx = 56, density = density)
    private val portrait = place.safeArea(screenW, screenH, safeTopPx = 154, insetLeftPx = 0, insetRightPx = 0, insetBottomPx = 56, density = density)
    private val landscape = place.safeArea(screenH, screenW, safeTopPx = 133, insetLeftPx = 100, insetRightPx = 0, insetBottomPx = 56, density = density)

    /** 宿主算胶囊位置用的同一套几何。 */
    private val capsule: CutoutAnchorCalculator.RectPx = run {
        val gap = IslandCapsuleLayout.gapDp(hole.width, density)
        val side = IslandCapsuleLayout.sideDp(screenW / density, hole.centerX / density, gap)
        val width = (IslandCapsuleLayout.widthDp(gap, side) * density).toInt()
        val at = CutoutAnchorCalculator.initialCollapsedAnchor(screenW, width, 100, listOf(hole), fallbackTopPx = 21)
        CutoutAnchorCalculator.RectPx(at.x, at.y, at.x + width, at.y + 140)
    }

    private fun assertInside(what: String, p: IslandPlacementPolicy.PointPx, area: IslandPlacementPolicy.AreaPx, w: Int = panelW, h: Int = panelH) {
        assertTrue("$what：$p 超出 $area", p.x >= area.left && p.y >= area.top && p.x + w <= area.right && p.y + h <= area.bottom)
    }

    @Test fun panelIsAFloatingCardOnPhonesAndNeverWiderThanTheScreen() {
        assertEquals("手机上固定 320dp", 1120, panelW)
        assertEquals("平板上不拉宽", 640, place.panelWidthPx(1200, 2f))
        assertEquals("窄屏两侧合计仍留 24dp", 840 - 72, place.panelWidthPx(840, 3f))
        for (width in listOf(1, 20, 120, 400, 800, 1800)) for (scale in listOf(1f, 2f, 3.5f)) {
            assertTrue(place.panelWidthPx(width, scale) in 1..width)
        }
    }

    @Test fun safeAreaStaysClearOfStatusBarGestureBarAndSideCutouts() {
        assertEquals(IslandPlacementPolicy.AreaPx(28, 154, 1412, 3116), portrait)
        assertEquals("横屏时左边让开挖孔", IslandPlacementPolicy.AreaPx(128, 133, 3172, 1356), landscape)
    }

    /** 自动停放（刚展开、读屏的三个动作）仍守着安全区。 */
    @Test fun automaticParkingStaysInTheSafeArea() {
        for (x in -4000..6000 step 500) for (y in -4000..6000 step 500) {
            assertInside("竖屏停到 $x,$y", place.clamp(x, y, panelW, panelH, portrait), portrait)
            assertInside("横屏停到 $x,$y", place.clamp(x, y, panelW, panelH, landscape), landscape)
        }
        for (p in listOf(IslandPlacementPolicy.PointPx(28, 154), IslandPlacementPolicy.PointPx(200, 900), IslandPlacementPolicy.PointPx(292, 2136))) {
            assertEquals("安全区里面一个像素都不改", p, place.clamp(p.x, p.y, panelW, panelH, portrait))
        }
    }

    // ---------------------------------------------------------------- T-129 自由拖动

    /** 老板圈出来的位置：左上、左下、中上、中下、右上、右下，加上左右两边，横竖屏都能严丝合缝地贴住。 */
    @Test fun everyEdgeAndCornerCanBeReachedExactly() {
        for ((name, reach) in mapOf("竖屏" to upright, "横屏" to sideways)) {
            val right = reach.width - panelW
            val bottom = reach.height - panelH
            for (x in listOf(0, right / 2, right)) for (y in listOf(reach.top, bottom / 2, bottom)) {
                val p = place.roam(x, y, panelW, panelH, reach, density)
                assertEquals("$name 停在 $x,$y", IslandPlacementPolicy.PointPx(x, y), p)
            }
        }
        assertEquals("横屏能贴到屏幕最上沿", 0, sideways.top)
        assertEquals("竖屏最高贴着状态栏下沿：再往上三个圆点就按不到了", 126, upright.top)
        assertTrue("比安全区大得多", place.roam(0, 0, panelW, panelH, sideways, density) != place.clamp(0, 0, panelW, panelH, landscape))
    }

    /** 中间任何一处都一个像素不改：手指走多少，控制台就走多少。 */
    @Test fun insideTheScreenThePanelFollowsThePixelUnderTheFinger() {
        for (reach in listOf(upright, sideways)) for (x in 0..(reach.width - panelW) step 37) for (y in reach.top..(reach.height - panelH) step 41) {
            assertEquals(IslandPlacementPolicy.PointPx(x, y), place.roam(x, y, panelW, panelH, reach, density))
        }
    }

    /** 防拖丢的护栏：不管手指甩到哪里，三个圆点都完整露着、不在系统手势里，每颗按钮都至少露一半。 */
    @Test fun noFlingCanLoseThePanel() {
        val layout = IslandConsoleLayout
        for (reach in listOf(upright, sideways, place.reach(1080, 2400, 80, 400, 144, 3f), place.reach(720, 1280, 48, 0, 96, 2f))) {
            val scale = if (reach.width == 1080) 3f else if (reach.width == 720) 2f else density
            val w = place.panelWidthPx(reach.width, scale)
            for (pads in listOf(false, true)) {
                val h = (layout.heightDp(pads) * scale).toInt()
                for (x in listOf(-99999, -300, 0, 5000, 99999)) for (y in listOf(-99999, -300, 0, 5000, 99999)) {
                    val p = place.roam(x, y, w, h, reach, scale)
                    val what = "$reach 甩到 $x,$y 停在 $p"
                    val handleLeft = p.x + (w - layout.HANDLE_WIDTH_DP * scale) / 2f
                    assertTrue("$what：圆点完整", handleLeft >= 0f && handleLeft + layout.HANDLE_WIDTH_DP * scale <= reach.width)
                    assertTrue("$what：圆点避开返回手势", handleLeft >= reach.side - 1 && handleLeft + layout.HANDLE_WIDTH_DP * scale <= reach.width - reach.side + 1)
                    assertTrue("$what：标题行在底部手势之上", p.y >= reach.top && p.y + layout.HEADER_DP * scale <= reach.height - reach.bottom + 1)
                    val button = p.x + layout.PADDING_DP * scale
                    val close = p.x + w - layout.PADDING_DP * scale
                    assertTrue("$what：启停露一半", button + layout.MAIN_BUTTON_DP * scale / 2f >= -1f)
                    assertTrue("$what：收起露一半", close - layout.CLOSE_WIDTH_DP * scale / 2f <= reach.width + 1f)
                    assertTrue("$what：最下面一排露一半", p.y + h - (layout.BOTTOM_DP + layout.MIN_TOUCH_DP / 2f) * scale <= reach.height + 1f)
                }
            }
        }
    }

    /** 系统报的返回手势宽度可能是 0，也可能离谱：都收在 24–48dp 之间。 */
    @Test fun sideGestureWidthIsSane() {
        assertEquals(84, place.reach(1440, 3200, 126, 0, 56, density).side)
        assertEquals(100, place.reach(1440, 3200, 126, 100, 56, density).side)
        assertEquals(168, place.reach(1440, 3200, 126, 900, 56, density).side)
    }

    /** 字号调大、音色很多时控制台可能比横屏还高：保住上边，三个圆点和收起按钮永远够得着。 */
    @Test fun aPanelTallerThanTheScreenKeepsItsHandleReachable() {
        for (y in listOf(-900, 0, 700, 5000)) {
            val parked = place.clamp(300, y, panelW, 2400, landscape)
            assertEquals(landscape.top, parked.y)
            assertTrue(parked.x >= landscape.left)
            assertEquals("拖动时也一样", sideways.top, place.roam(300, y, panelW, 2400, sideways, density).y)
        }
    }

    @Test fun opensUnderTheHoleOrWhereverTheCapsuleWasParked() {
        val home = place.home(capsule, panelW, panelH, portrait)
        assertTrue("横向对准挖孔", abs(home.x + panelW / 2f - hole.centerX) <= 1f)
        assertEquals("让到状态栏下面", portrait.top, home.y)
        val parked = CutoutAnchorCalculator.RectPx(700, 2000, 1360, 2140)
        val near = place.home(parked, panelW, panelH, portrait)
        assertInside("胶囊停在右侧时", near, portrait)
        assertEquals("就在胶囊那个高度展开", 2000, near.y)
    }

    /** 缩到最小的那一刻与胶囊逐像素重合，两扇窗口换手才看不出来；胶囊贴着屏幕边也一样。 */
    @Test fun theSmallestPanelCoincidesWithTheCapsule() {
        val pill = capsule.width
        for (left in listOf(0, 40, capsule.left, 700, screenW - pill)) {
            val at = CutoutAnchorCalculator.RectPx(left, 500, left + pill, 640)
            val dock = place.dock(at, panelW, screenW)
            assertTrue("整扇窗口不出屏幕", dock.x >= 0 && dock.x + panelW <= screenW)
            val seed = IslandSeed(at.width.toFloat(), at.height.toFloat(), at.centerX - dock.x)
            val frame = IslandMorph.frame(0f, panelW.toFloat(), panelH.toFloat(), seed, 98f)
            assertEquals(at.left.toFloat(), dock.x + frame.left, .01f)
            assertEquals(at.right.toFloat(), dock.x + frame.right, .01f)
            assertEquals(at.top, dock.y)
            assertEquals(at.height.toFloat(), frame.bottom, .01f)
        }
    }

    /** 老板的要求：无论拖到哪里，收起都飞回顶部挖孔正中；探出屏幕外的那几个角也一样。 */
    @Test fun closingLandsOnTheHoleFromAnywhere() {
        val dock = place.dock(capsule, panelW, screenW)
        val seed = IslandSeed(capsule.width.toFloat(), capsule.height.toFloat(), capsule.centerX - dock.x)
        val corners = listOf(-9999, 0, 9999).flatMap { x -> listOf(-9999, 1500, 9999).map { y -> place.roam(x, y, panelW, panelH, upright, density) } }
        assertEquals("九个落点各不相同", 9, corners.toSet().size)
        for (from in corners) {
            val track = IslandTrack(from, from).headingToDock(1f, dock)
            assertEquals("从手指松开的地方起飞", from.x.toFloat(), track.x(1f), .01f)
            assertEquals(from.y.toFloat(), track.y(1f), .01f)
            var last = Float.MAX_VALUE
            for (step in 20 downTo 0) {
                val p = step / 20f
                val away = abs(track.x(p) - dock.x) + abs(track.y(p) - dock.y)
                assertTrue("一路靠近，不绕弯", away <= last + .01f)
                last = away
            }
            val pill = IslandMorph.frame(0f, panelW.toFloat(), panelH.toFloat(), seed, 98f)
            assertTrue("落点对准挖孔", abs(track.x(0f) + pill.centerX - hole.centerX) <= 1f)
            assertEquals(capsule.top.toFloat(), track.y(0f), 0f)
        }
    }

    @Test fun changingTheDestinationMidwayNeverJumps() {
        val track = IslandTrack(dockX = 160f, dockY = 21f, restX = 90f, restY = 2000f)
        val there = IslandPlacementPolicy.PointPx(300, 700)
        for (p in listOf(.05f, .3f, .5f, .8f, .95f)) {
            val back = track.headingToDock(p, there)
            assertEquals(track.x(p), back.x(p), .05f)
            assertEquals(track.y(p), back.y(p), .05f)
            assertEquals(300f, back.x(0f), .01f)
            assertEquals(700f, back.y(0f), .01f)
            val on = track.headingToRest(p, there)
            assertEquals(track.x(p), on.x(p), .05f)
            assertEquals(track.y(p), on.y(p), .05f)
            assertEquals(300f, on.x(1f), .05f)
            assertEquals(700f, on.y(1f), .05f)
        }
        // 贴在一端时反推会除以零：那一端直接改过去，数值仍然正常。
        for (end in listOf(track.headingToDock(0f, there), track.headingToRest(1f, there))) {
            assertTrue(listOf(end.dockX, end.dockY, end.restX, end.restY).all { it.isFinite() })
        }
    }

    /** 读屏用户拖不了，改用三个动作：都在安全区里、从上到下、横向居中。 */
    @Test fun talkBackSpotsAreInsideAndInOrder() {
        for (area in listOf(portrait, landscape)) {
            val h = minOf(panelH, area.bottom - area.top)
            val spots = IslandPlacementPolicy.Spot.entries.map { place.spot(it, panelW, h, area) }
            spots.forEach { assertInside("读屏移动", it, area, h = h) }
            assertTrue(spots[0].y <= spots[1].y && spots[1].y <= spots[2].y)
            assertTrue(spots.all { abs(it.x + panelW / 2f - (area.left + area.right) / 2f) <= 1f })
        }
        assertEquals(3, IslandPlacementPolicy.Spot.entries.map { it.label }.toSet().size)
    }
}
