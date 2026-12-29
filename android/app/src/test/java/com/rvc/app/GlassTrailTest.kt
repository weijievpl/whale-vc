/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 三个席位加两张工具页怎么来、怎么回：返回永远回到打开它的那一页，底栏亮的也是那一席。 */
class GlassTrailTest {
    private fun walk(vararg taps: GlassTab): GlassTrail = taps.fold(GlassTrail.HOME) { trail, tab -> trail.open(tab) }

    @Test fun aToolGoesBackToWhereItWasOpened() {
        val rack = walk(GlassTab.SETTINGS, GlassTab.RACK)
        assertEquals(GlassTab.RACK to GlassTab.SETTINGS, rack.current to rack.seat)
        assertTrue(rack.canGoBack)
        assertEquals(walk(GlassTab.SETTINGS), rack.back())

        val fromHome = walk(GlassTab.RACK)
        assertEquals("从变声页的链路进机架，亮的是变声", GlassTab.BUS, fromHome.seat)
        assertEquals(GlassTrail.HOME, fromHome.back())
    }

    @Test fun toolsOpenedFromEachOtherUnwindOneAtATime() {
        val deep = walk(GlassTab.SETTINGS, GlassTab.WORKSHOP, GlassTab.RACK)
        assertEquals(listOf(GlassTab.SETTINGS, GlassTab.WORKSHOP, GlassTab.RACK), deep.pages)
        assertEquals("先回工坊", GlassTab.WORKSHOP, deep.back().current)
        assertEquals("再回设置", GlassTab.SETTINGS, deep.back().back().current)
        assertEquals("走回头路不叠第二层", listOf(GlassTab.SETTINGS, GlassTab.WORKSHOP), deep.open(GlassTab.WORKSHOP).pages)
    }

    @Test fun aSeatAlwaysStartsAfresh() {
        val deep = walk(GlassTab.SETTINGS, GlassTab.WORKSHOP, GlassTab.RACK)
        for (seat in GlassTab.visible) {
            val there = deep.open(seat)
            assertEquals(listOf(seat), there.pages)
            assertFalse("席位上没有返回，系统返回键照旧退出应用", there.canGoBack)
            assertEquals("退不出第一项", there, there.back())
        }
        assertEquals("再点一次亮着的那一席就回到它", GlassTab.SETTINGS, deep.open(deep.seat).current)
        assertEquals("点当前页什么都不变", deep, deep.open(GlassTab.RACK))
    }

    /** 随便怎么点，第一项都是席位，同一页不出现两次，一直返回总能回到席位。 */
    @Test fun noSequenceOfTapsCanBreakTheTrail() {
        val random = java.util.Random(97)
        repeat(300) {
            var trail = GlassTrail.HOME
            repeat(40) {
                trail = if (random.nextInt(4) == 0) trail.back() else trail.open(GlassTab.entries[random.nextInt(GlassTab.entries.size)])
                assertTrue(trail.pages.toString(), trail.seat in GlassTab.visible && trail.pages.drop(1).none { it in GlassTab.visible })
                assertEquals(trail.pages.toString(), trail.pages.size, trail.pages.toSet().size)
            }
            repeat(GlassTab.entries.size) { trail = trail.back() }
            assertEquals(listOf(trail.seat), trail.pages)
        }
    }

    /** 转屏、进程被回收以后回到原来那一页；名字对不上的跳过，绝不打开一个没有的页。 */
    @Test fun theTrailSurvivesBeingRebuilt() {
        for (trail in listOf(GlassTrail.HOME, walk(GlassTab.MODEL), walk(GlassTab.SETTINGS, GlassTab.WORKSHOP, GlassTab.RACK))) {
            assertEquals(trail, GlassTrail.restore(trail.names()))
        }
        assertEquals(walk(GlassTab.SETTINGS), GlassTrail.restore(listOf("SETTINGS", "OLD_PAGE")))
        assertEquals("工坊关掉了，就停在打开它的那一席", walk(GlassTab.SETTINGS), GlassTrail.restore(listOf("SETTINGS", "WORKSHOP"), GlassTab.visible))
        assertEquals(GlassTrail.HOME, GlassTrail.restore(emptyList()))
    }

    @Test fun closingTheToolsShowsTheSeatUnderneath() {
        assertEquals(walk(GlassTab.SETTINGS), walk(GlassTab.SETTINGS, GlassTab.WORKSHOP, GlassTab.RACK).seated())
        assertEquals(walk(GlassTab.MODEL), walk(GlassTab.MODEL).seated())
    }

    @Test fun pagesSlideTheWayYouWalk() {
        val settings = walk(GlassTab.SETTINGS)
        val rack = settings.open(GlassTab.RACK)
        assertEquals("往里走", 1, GlassTrail.direction(settings, rack))
        assertEquals("返回", -1, GlassTrail.direction(rack, rack.back()))
        assertEquals("往右边的席位", 1, GlassTrail.direction(GlassTrail.HOME, settings))
        assertEquals("往左边的席位", -1, GlassTrail.direction(rack, GlassTrail.HOME))
    }
}
