/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.inject.InjectMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** T-198：往别的应用送声、自己又不出声时顶着的那条静音轨。每半秒看一眼，时间由用例自己走。 */
class SilentAnchorTest {
    private class Speaker : SilentAnchor.Port {
        var live = 0
        var opens = 0
        var closes = 0
        var willing = true
        var playing = true

        override fun open(): Boolean {
            opens++
            if (!willing) return false
            live++
            playing = true
            return true
        }

        override fun moving() = playing
        override fun close() {
            closes++
            live--
        }
    }

    private val speaker = Speaker()
    private val anchor = SilentAnchor(speaker)
    private var now = 0L

    private fun look(wanted: Boolean, seconds: Double = 0.5) = repeat((seconds * 2).toInt()) {
        now += SilentAnchor.LOOK_NS
        anchor.look(now, wanted)
    }

    @Test fun itIsThereExactlyWhileTheChannelIsOpenAndNothingIsHeardHere() {
        look(wanted = false, seconds = 5.0)
        assertEquals("没往外送声就不开", 0, speaker.opens)
        look(wanted = true, seconds = 3_600.0)
        assertEquals("一小时里只开过一条", 1, speaker.opens)
        assertEquals(1, speaker.live)
        look(wanted = false)
        assertEquals("关通道或开耳返，下一眼就关掉", 0, speaker.live)
        look(wanted = false, seconds = 60.0)
        assertEquals("只关一次", 1, speaker.closes)
        look(wanted = true)
        assertEquals(1, speaker.live)
        assertEquals("静音轨开着，开过 2 次、自己停下 0 次、没开成 0 次", anchor.describe())
    }

    @Test fun oneThatTheSystemStoppedIsReplacedWithoutLeavingTheOldOneBehind() {
        look(wanted = true, seconds = 10.0)
        speaker.playing = false
        look(wanted = true, seconds = 1.0)
        assertEquals("换耳机顿一下不算停", 0, anchor.stopped)
        look(wanted = true)
        assertEquals(1, anchor.stopped)
        assertFalse(anchor.on)
        look(wanted = true)
        assertTrue("马上换一条新的", anchor.on)
        assertEquals(1, speaker.live)
        assertEquals(2, speaker.opens)
    }

    /** 系统每次都把它停掉：越等越久，十分钟里最多试几十次，不会一直来回开关。 */
    @Test fun aSystemThatKeepsStoppingItIsNotFoughtEveryHalfSecond() {
        repeat(1_200) {
            look(wanted = true)
            speaker.playing = false
        }
        assertTrue("${speaker.opens}", speaker.opens in 10..30)
        assertTrue(speaker.live in 0..1)
        look(wanted = false)
        assertEquals(speaker.opens, speaker.closes)
    }

    @Test fun oneThatCannotBeOpenedIsRetriedSparinglyAndNeverClosed() {
        speaker.willing = false
        look(wanted = true, seconds = 600.0)
        assertTrue("${speaker.opens}", speaker.opens in 10..30)
        assertEquals(speaker.opens, anchor.refused)
        assertEquals("没开成就没有可关的", 0, speaker.closes)
        look(wanted = false)
        speaker.willing = true
        look(wanted = true)
        assertTrue("重新开通道时不用等上一回剩下的时间", anchor.on)
    }

    @Test fun whateverHappensOpensAndClosesStayPaired() {
        val dice = Random(198)
        repeat(20_000) {
            speaker.willing = dice.nextInt(10) > 0
            if (dice.nextInt(20) == 0) speaker.playing = false
            look(wanted = dice.nextInt(12) > 0)
            assertEquals("第 $it 眼", if (anchor.on) 1 else 0, speaker.live)
        }
        anchor.release()
        anchor.release()
        assertEquals(0, speaker.live)
        assertTrue(anchor.opened > 100)
    }

    @Test fun theEndOfTheVoiceSessionAlwaysClosesIt() {
        var beats = 0
        anchor.keep(alive = { beats < 9 }, wanted = { true }, nowNs = { now += SilentAnchor.LOOK_NS; now }, rest = { beats++ })
        assertEquals(1, speaker.opens)
        assertEquals(0, speaker.live)
        val broke = runCatching {
            anchor.keep(alive = { true }, wanted = { true }, nowNs = { now }, rest = { error("线程被打断") })
        }
        assertTrue(broke.isFailure)
        assertEquals("半路出错也要关", 0, speaker.live)
        assertEquals(2, speaker.opens)
    }

    @Test fun theBatteryHintShowsOnlyWhileItIsTrueAndUseful() {
        fun show(mode: InjectMode, exempt: Boolean?, visited: Boolean = false, drawer: Boolean = false) =
            PowerHint.show(mode, exempt, visited, drawer)
        assertTrue(show(InjectMode.SHIZUKU, exempt = false))
        assertTrue(show(InjectMode.ROOT, exempt = false))
        assertFalse("只在本机试听，退后台本来就停", show(InjectMode.NORMAL, exempt = false, drawer = true))
        assertFalse("已经放行了", show(InjectMode.SHIZUKU, exempt = true, drawer = true))
        assertFalse("还没问到系统，先不说", show(InjectMode.SHIZUKU, exempt = null, drawer = true))
        assertFalse("去过一次设置，首页不再提", show(InjectMode.SHIZUKU, exempt = false, visited = true))
        assertTrue("通道抽屉里还在", show(InjectMode.SHIZUKU, exempt = false, visited = true, drawer = true))
    }
}
