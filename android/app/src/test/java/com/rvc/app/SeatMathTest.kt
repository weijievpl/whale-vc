/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 三席的几何与落点：胶囊正对着页面走到的地方；拖多远、甩多快，各落到哪一席；一次触摸归谁。 */
class SeatMathTest {
    private val slop = 8f
    private val wide = 1200f

    // ---- 胶囊在哪 ----

    @Test fun theCapsuleSitsExactlyWhereThePageIs() {
        for (width in listOf(900f, 1043f)) for (step in 0..40) {
            val p = step / 20f
            assertEquals(width / 3f * (p + .5f), SeatMath.center(p, width, 3, rtl = false), .01f)
            assertEquals("从右往左排版时正好镜像", width - SeatMath.center(p, width, 3, rtl = false), SeatMath.center(p, width, 3, rtl = true), .01f)
        }
    }

    @Test fun placeNeverLeavesTheThreeSeats() {
        assertEquals(1.25f, SeatMath.place(1, .25f, 3), 0f)
        assertEquals("一席的后半段，框架报的是下一席减去一点", .75f, SeatMath.place(1, -.25f, 3), 0f)
        assertEquals(0f, SeatMath.place(0, -.1f, 3), 0f)
        assertEquals(2f, SeatMath.place(2, .1f, 3), 0f)
    }

    @Test fun iconsLightUpByHowMuchTheCapsuleCoversThem() {
        assertEquals(listOf(1f, 0f, 0f), (0..2).map { SeatMath.lit(it, 0f) })
        assertEquals("从第一席去第三席，中间那颗到了才亮", listOf(0f, 1f, 0f), (0..2).map { SeatMath.lit(it, 1f) })
        for (step in 0..40) assertEquals("一颗暗下去，另一颗正好亮起来", 1f, (0..2).map { SeatMath.lit(it, step / 20f) }.sum(), .0001f)
    }

    @Test fun aTapFindsTheSeatUnderTheFinger() {
        for (seat in 0..2) for (rtl in listOf(false, true)) {
            assertEquals(seat, SeatMath.seatUnder(SeatMath.center(seat.toFloat(), wide, 3, rtl), wide, 3, rtl))
        }
        assertEquals("按在边外也不会越界", 0 to 2, SeatMath.seatUnder(-9f, wide, 3, false) to SeatMath.seatUnder(wide + 9f, wide, 3, false))
        assertEquals("还没量出宽度", 0, SeatMath.seatUnder(50f, 0f, 3, false))
    }

    // ---- 手走多远，页面走多远 ----

    @Test fun thePageAndTheCapsuleFollowTheHandOneToOne() {
        assertEquals("手往左走半屏，后一页进来半页", .5f, SeatMath.pageTravel(-600f, wide, rtl = false), 0f)
        assertEquals("从右往左排版时反过来", -.5f, SeatMath.pageTravel(-600f, wide, rtl = true), 0f)
        val slot = 900f / 3f
        for (rtl in listOf(false, true)) for (dx in listOf(-240f, -31f, 77f, 300f)) {
            val moved = SeatMath.center(1f + SeatMath.barTravel(dx, 900f, 3, rtl), 900f, 3, rtl) - SeatMath.center(1f, 900f, 3, rtl)
            assertEquals("胶囊跟着手走，一点都不差（$slot 一席）", dx, moved, .01f)
        }
        assertEquals("没量出宽度时不动", 0f, SeatMath.pageTravel(50f, 0f, false) + SeatMath.barTravel(50f, 0f, 3, false), 0f)
    }

    /** 越过门槛的那一刻，位移从门槛算起：拿到手的第一下只走超出的那一点，不会先跳 8dp。 */
    @Test fun nothingJumpsAtTheMomentOfGrabbing() {
        assertEquals(1f, 109f - SeatMath.grabbedAt(100f, 109f, slop), 0f)
        assertEquals(-1f, 91f - SeatMath.grabbedAt(100f, 91f, slop), 0f)
    }

    // ---- 松手落到哪 ----

    @Test fun lettingGoSlowlyTurnsOnlyPastHalfAPage() {
        for (anchor in 0..2) {
            for (near in listOf(-.5f, -.25f, 0f, .25f, .5f)) {
                val p = (anchor + near).coerceIn(0f, 2f)
                assertEquals("离开 $near 页，回到原处（正好半页也是）", anchor, SeatMath.afterPage(p, anchor, 0f, 3))
            }
            assertEquals((anchor + 1).coerceAtMost(2), SeatMath.afterPage((anchor + .75f).coerceAtMost(2f), anchor, 0f, 3))
            assertEquals((anchor - 1).coerceAtLeast(0), SeatMath.afterPage((anchor - .75f).coerceAtLeast(0f), anchor, 0f, 3))
        }
    }

    @Test fun aFlickTurnsOnePageHoweverShort() {
        assertEquals(2, SeatMath.afterPage(1.05f, 1, 1f, 3))
        assertEquals(0, SeatMath.afterPage(.95f, 1, -1f, 3))
        assertEquals("不够快就不算甩", 1, SeatMath.afterPage(1.05f, 1, .99f, 3))
        assertEquals("甩得再猛也只翻一页", 1, SeatMath.afterPage(.2f, 0, 30f, 3))
        assertEquals("两头甩出去还在原处", 0 to 2, SeatMath.afterPage(0f, 0, -9f, 3) to SeatMath.afterPage(2f, 2, 9f, 3))
    }

    /** 拖过去一截又往回甩：是不想翻了，不能被甩到另一边去。 */
    @Test fun flickingBackMeansStay() {
        assertEquals(1, SeatMath.afterPage(1.4f, 1, -5f, 3))
        assertEquals(1, SeatMath.afterPage(.6f, 1, 5f, 3))
        assertEquals("过了半页再往回甩，也是回来", 1, SeatMath.afterPage(1.8f, 1, -5f, 3))
    }

    @Test fun theBarLandsOnTheNearestSeat() {
        assertEquals(listOf(0, 1, 1, 2, 2), listOf(.49f, .51f, 1.49f, 1.51f, 2f).map { SeatMath.afterBar(it, 0, 3) })
        assertEquals("正好在中间，靠回出发的那边", 0 to 1, SeatMath.afterBar(.5f, 0, 3) to SeatMath.afterBar(.5f, 2, 3))
        assertEquals(1 to 2, SeatMath.afterBar(1.5f, 0, 3) to SeatMath.afterBar(1.5f, 2, 3))
    }

    /** 拖着胶囊过了正中间一点点才算换席；停在正中间、来回抖，都还是刚才那一席。 */
    @Test fun theSeatUnderADraggedCapsuleChangesJustPastTheMiddle() {
        for (over in 0..2) for (near in listOf(-.55f, -.5f, 0f, .5f, .55f)) assertEquals(over, SeatMath.passed(over + near, over))
        assertEquals(1 to 0, SeatMath.passed(.57f, 0) to SeatMath.passed(.43f, 1))
        assertEquals("一下拖过两席", 2 to 0, SeatMath.passed(1.9f, 0) to SeatMath.passed(.1f, 2))
    }

    @Test fun onlyASidewaysPullDragsTheCapsule() {
        assertFalse("没过门槛还是点一下", SeatMath.dragsBar(8f, 0f, slop))
        assertTrue(SeatMath.dragsBar(-8.1f, 3f, slop))
        assertFalse("手指往上滑走", SeatMath.dragsBar(12f, 40f, slop))
    }

    // ---- 一次触摸归谁 ----

    private fun swipe(x: Float = 600f, held: Boolean = false, left: Float = 60f, right: Float = 60f, vararg path: Triple<Float, Float, Boolean>): SwipeOwner {
        val referee = SwipeReferee(slop)
        referee.down(x, 900f, wide, left, right, held)
        for ((dx, dy, taken) in path) referee.move(x + dx, 900f + dy, taken)
        return referee.owner
    }

    @Test fun aPlainSidewaysSwipeTurnsThePage() {
        for (way in listOf(-1f, 1f)) assertEquals(SwipeOwner.PAGE, swipe(path = arrayOf(Triple(way * 5f, 1f, false), Triple(way * 9f, 2f, false))))
        assertEquals("还没过门槛，先看着", SwipeOwner.WATCHING, swipe(path = arrayOf(Triple(8f, 0f, false))))
    }

    @Test fun theSystemKeepsItsEdges() {
        for (x in listOf(0f, 59f, 1141f, 1199f)) assertEquals("从屏幕边 $x 起手，留给系统返回", SwipeOwner.OTHERS, swipe(x, path = arrayOf(Triple(200f, 0f, false))))
        for (x in listOf(60f, 1140f)) assertEquals(SwipeOwner.PAGE, swipe(x, path = arrayOf(Triple(200f, 0f, false))))
    }

    /** 滑杆、横滑的胶囊行：按下去的那一刻就定了。哪怕圆钮已经到头、手指滑出了控件、控件自己什么都没认领，也不翻页。 */
    @Test fun aSliderKeepsTheFingerToTheEnd() {
        val far = Array(40) { Triple(-20f * it, 0f, false) }
        assertEquals(SwipeOwner.OTHERS, swipe(held = true, path = far))
    }

    @Test fun scrollingUpAndDownNeverTurnsThePage() {
        assertEquals("列表先认领了", SwipeOwner.OTHERS, swipe(path = arrayOf(Triple(4f, 9f, true), Triple(300f, 9f, false))))
        assertEquals("短页面没有列表认领，竖着走也不算", SwipeOwner.OTHERS, swipe(path = arrayOf(Triple(2f, 9f, false), Triple(300f, 9f, false))))
        assertEquals("斜着走分不清，归上下滚动", SwipeOwner.OTHERS, swipe(path = arrayOf(Triple(12f, 10f, false), Triple(400f, 10f, false))))
        assertEquals("横的刚好是竖的 1.3 倍还不够", SwipeOwner.WATCHING, swipe(path = arrayOf(Triple(9.1f, 7f, false))))
        assertEquals(SwipeOwner.PAGE, swipe(path = arrayOf(Triple(9.2f, 7f, false))))
    }

    /** 定了就不再换人：横着拿到手以后，往下拽也不会半路变成滚动；反过来也一样。 */
    @Test fun theOwnerNeverChangesMidway() {
        assertEquals(SwipeOwner.PAGE, swipe(path = arrayOf(Triple(-30f, 0f, false), Triple(-30f, 500f, true))))
        val referee = SwipeReferee(slop)
        referee.down(600f, 900f, wide, 60f, 60f, held = false)
        referee.move(580f, 900f, taken = false)
        assertEquals("位移从门槛那里算起", 592f, referee.from, 0f)
        referee.move(300f, 900f, taken = false)
        assertEquals("以后不再变", 592f, referee.from, 0f)
    }
}
