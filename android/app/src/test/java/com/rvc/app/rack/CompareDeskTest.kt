/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.rack.RackCompare.Pick
import com.rvc.app.rack.RackReadings.Match
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-205 R07：机架页上「对比 / 盲听」那一排：什么时候能比，断了怎么办，没揭晓时说不说漏嘴。 */
class CompareDeskTest {
    private class Stage(override var live: Boolean = true, var here: Boolean = true, var epoch: Int = 1, var match: Match = Match.OFF) : CompareDesk.Stage {
        val asked = ArrayList<Pair<RackSide, Boolean>>()
        override fun compare(side: RackSide, match: Boolean): Int? {
            asked += side to match
            return epoch.takeIf { live && here }
        }

        override fun read(into: RackReadings): Boolean {
            if (!live || !here) return false
            into.raw[1] = epoch
            into.raw[3] = match.ordinal
            return true
        }
    }

    private fun CompareDesk.shown() = look.value
    private fun CompareDesk.tick() = watch(polishing = true, slow = false)
    private fun CompareDesk.tap() {
        press(0)
        release(20)
    }

    @Test fun itSaysWhyThereIsNothingToCompare() {
        val stage = Stage(live = false)
        val desk = CompareDesk(stage)
        fun why(polishing: Boolean = true, slow: Boolean = false): String? {
            desk.watch(polishing, slow)
            assertEquals(desk.shown().why == null, desk.shown().ready)
            return desk.shown().why
        }
        assertEquals("还没看过也不能点", CompareDesk.NOT_LIVE, desk.shown().why)
        assertEquals("开启变声后对比", why())
        stage.live = true
        assertNull(why())
        assertEquals(CompareDesk.RACK_OFF, why(polishing = false))
        stage.here = false
        assertEquals(CompareDesk.OLD_PLACE, why())
        assertEquals(CompareDesk.TOO_SLOW, why(slow = true))
        desk.tap()
        desk.flip()
        desk.startBlind()
        desk.hear(2)
        assertFalse(desk.shown().blind)
        assertEquals("比不了的时候，一句话都不往后级送；更不会去开变声", emptyList<Pair<RackSide, Boolean>>(), stage.asked)
    }

    @Test fun tapsAndHoldsReachTheStageOnce() {
        val stage = Stage()
        val desk = CompareDesk(stage)
        desk.tick()
        desk.tap()
        assertTrue(desk.shown().onDry)
        desk.tap()
        assertFalse(desk.shown().onDry)
        desk.press(1_000)
        desk.held(1_179)
        assertFalse(desk.shown().onDry)
        desk.held(1_180)
        desk.held(1_260)
        assertTrue("按够 180 毫秒，临时听没加工的", desk.shown().onDry)
        desk.release(3_000)
        assertFalse(desk.shown().onDry)
        desk.press(4_000)
        desk.held(4_300)
        desk.cancelPress()
        assertFalse("手势被抢走也回来", desk.shown().onDry)
        desk.flip()
        assertTrue("读屏点一下是切换", desk.shown().onDry)
        val dry = RackSide.DRY to false
        val plain = RackSide.COMMITTED to false
        assertEquals(listOf(dry, plain, dry, plain, dry, plain, dry), stage.asked)
    }

    @Test fun theScreenNeverGivesTheBlindTestAway() {
        val seen = listOf(true, false).map { firstIsPolished ->
            val stage = Stage()
            val desk = CompareDesk(stage) { firstIsPolished }
            val looks = ArrayList<CompareDesk.Look>()
            fun note() {
                desk.tick()
                looks += desk.shown()
            }
            desk.tick()
            desk.startBlind()
            stage.match = Match.LISTENING
            note()
            desk.hear(2)
            note()
            stage.match = Match.DONE
            note()
            desk.hear(1)
            desk.flip()
            desk.tap()
            note()
            val order = if (firstIsPolished) listOf(RackSide.POLISHED, RackSide.DRY, RackSide.POLISHED) else listOf(RackSide.DRY, RackSide.POLISHED, RackSide.DRY)
            assertEquals("背后真的在切，而且都配着音量", order.map { it to true }, stage.asked)
            looks
        }
        assertEquals("哪边是 1 哪边是 2，界面上看到的一模一样", seen[0], seen[1])
        assertEquals(listOf(1, 2, 2, 1), seen[0].map { it.hearing })
        assertTrue(seen[0].none { it.onDry || it.said != null })
    }

    @Test fun theVerdictIsHonestAboutUnmatchedLoudness() {
        fun said(first: Boolean, pick: Pick, match: Match): String {
            val stage = Stage(match = match)
            val desk = CompareDesk(stage) { first }
            desk.tick()
            desk.startBlind()
            desk.answer(pick)
            assertEquals("揭晓以后回到平时", RackSide.COMMITTED to false, stage.asked.last())
            assertFalse(desk.shown().blind)
            return desk.shown().said!!
        }
        assertEquals("① 是润色过的，② 是没加工的。你更喜欢润色过的", said(true, Pick.FIRST, Match.DONE))
        assertEquals("② 是润色过的，① 是没加工的。你更喜欢没加工的", said(false, Pick.FIRST, Match.DONE))
        assertEquals("② 是润色过的，① 是没加工的。你听不出差别", said(false, Pick.SAME, Match.DONE))
        for (match in listOf(Match.LISTENING, Match.UNEVEN)) {
            assertEquals("① 是润色过的，② 是没加工的。你更喜欢没加工的。两边音量没配平，这次只能参考", said(true, Pick.SECOND, match))
        }
        assertEquals(3, listOf(Match.LISTENING, Match.DONE, Match.UNEVEN).map { CompareDesk.matchLine(it) }.toSet().size)
    }

    /** 暂停过、换过引擎、机架被关掉、后级退回旧位置：正在比的都不算，不会接着往新的声音上切。 */
    @Test fun anInterruptedComparisonIsVoid() {
        val breaks = listOf<(Stage) -> Boolean>({ it.epoch++; true }, { it.live = false; true }, { it.here = false; true }, { false })
        for (cut in breaks) for (blind in listOf(true, false)) {
            val stage = Stage(match = Match.DONE)
            val desk = CompareDesk(stage) { true }
            desk.tick()
            if (blind) desk.startBlind() else desk.tap()
            stage.asked.clear()
            desk.watch(polishing = cut(stage), slow = false)
            assertEquals(if (blind) "中途断了，这次盲听不算" else null, desk.shown().said)
            assertFalse(desk.shown().blind || desk.shown().onDry)
            val reachable = stage.live && stage.here
            assertEquals(if (reachable) listOf(RackSide.COMMITTED to false) else emptyList(), stage.asked)
            desk.answer(Pick.FIRST)
            assertEquals("迟到的一票不算", if (blind) "中途断了，这次盲听不算" else null, desk.shown().said)
        }
    }

    @Test fun leavingGoesBackToNormalAndForgetsTheResult() {
        val stage = Stage(match = Match.DONE)
        val desk = CompareDesk(stage) { true }
        desk.tick()
        desk.leave()
        assertEquals("没在比就不用说", 0, stage.asked.size)
        desk.startBlind()
        desk.leave()
        assertEquals(RackSide.COMMITTED to false, stage.asked.last())
        desk.startBlind()
        desk.answer(Pick.SAME)
        desk.leave()
        assertNull(desk.shown().said)
        assertTrue("回来还能接着比", desk.shown().ready)
    }
}
