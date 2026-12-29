/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.StarveFuse.Verdict
import com.rvc.app.nativeengine.EngineHandover
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-196：没声音的三种原因分开算：自己暂停的、正在换引擎的、引擎坏了的。时间按 100 毫秒一步走。 */
class StarveFuseTest {
    private val step = 100_000_000L
    private val fuse = StarveFuse()
    private var now = 0L

    /** 走 [seconds] 秒，返回这段时间里报过的事和各自报在第几秒。 */
    private fun wait(
        seconds: Double, total: Long, quiet: (Long) -> Boolean = { false }, switching: Boolean = false, injecting: Boolean = true,
    ): List<Pair<Double, Verdict>> {
        val from = now
        return (1..(seconds * 10).toInt()).mapNotNull {
            now += step
            fuse.onTick(now, total, quiet(now), switching, injecting).takeIf { v -> v != Verdict.FINE }?.let { v -> (now - from) / 1e9 to v }
        }
    }

    @Test fun anEngineThatStopsSpeakingIsReportedOnceAfterFiveSeconds() {
        assertTrue(wait(0.1, total = 480).isEmpty())
        assertEquals(listOf(5.0 to Verdict.ENGINE_SILENT), wait(60.0, total = 480))
        assertTrue("又出声了就重新算", wait(4.5, total = 960).isEmpty())
        assertEquals(1, wait(10.0, total = 960).size)
    }

    @Test fun aPauseNeverClosesTheChannelHoweverLongItLasts() {
        wait(1.0, total = 480)
        assertTrue(wait(3_600.0, total = 480, quiet = { true }).isEmpty())
        assertTrue("恢复以后从头数满五秒", wait(4.8, total = 480).isEmpty())
        assertEquals(Verdict.ENGINE_SILENT, wait(1.0, total = 480).single().second)
    }

    @Test fun nothingToCloseMeansNothingToReport() {
        assertTrue(wait(30.0, total = 0, injecting = false).isEmpty())
        assertEquals("通道后来开了，引擎还是没声音", Verdict.ENGINE_SILENT, wait(1.0, total = 0).single().second)
    }

    /** 整个进程被系统冻住 [seconds] 秒：这段时间一拍都没有，放开后的第一拍直接跳过去。 */
    private fun frozen(seconds: Double, total: Long): Verdict {
        now += (seconds * 1e9).toLong()
        return fuse.onTick(now, total, quiet = false, switching = false, injecting = true)
    }

    /** T-198 真机现场：退后台被冻住，微信按住说话才放开。放开的第一拍不能当成引擎坏了。 */
    @Test fun beingFrozenByTheSystemIsNotTheEngineGoingSilent() {
        wait(1.0, total = 480)
        assertTrue(wait(0.5, total = 480).isEmpty())
        assertEquals(Verdict.THAWED, frozen(37.0, total = 480))
        assertTrue("放开以后给它五秒缓过来", wait(4.9, total = 480).isEmpty())
        assertTrue("引擎接着出声，通道一直开着", (3..50).all { wait(1.0, total = it * 480L).isEmpty() })
        assertEquals(1, fuse.freezes)
        assertEquals(37_000L, fuse.longestFreezeMs)
    }

    @Test fun anEngineThatIsReallyBrokenIsStillCaughtAfterTheThaw() {
        wait(1.0, total = 480)
        frozen(8.0, total = 480)
        wait(3.0, total = 480)
        frozen(20.0, total = 480)
        assertEquals(listOf(5.0 to Verdict.ENGINE_SILENT), wait(30.0, total = 480))
        assertEquals("关过一次就不再关", Verdict.THAWED, frozen(20.0, total = 480))
        assertTrue(wait(30.0, total = 480).isEmpty())
        assertEquals("被系统冻住过 3 次，最长 20.0 秒", fuse.describeFreezes())
    }

    @Test fun anOrdinaryHiccupIsNotAFreeze() {
        assertEquals("没有被系统冻住过", fuse.describeFreezes())
        wait(1.0, total = 480)
        assertEquals("卡了一秒半，还算在跑", Verdict.FINE, frozen(1.5, total = 480))
        assertEquals(0, fuse.freezes)
        assertEquals(Verdict.THAWED, frozen(1.6, total = 480))
        // 一秒半的卡顿照样计入五秒：卡着不出声就是没出声。
        wait(0.1, total = 960)
        repeat(3) { assertEquals(Verdict.FINE, frozen(1.4, total = 960)) }
        assertEquals(Verdict.ENGINE_SILENT, frozen(1.4, total = 960))
    }

    /** 和真的换引擎接在一起：二十秒之内不催，超了五秒才关，说的是「没换好」而不是「引擎坏了」。 */
    @Test fun aSwitchThatNeverEndsIsNamedForWhatItIs() {
        val work = ArrayDeque<() -> Unit>()
        val seat = EngineHandover("旧的", object : EngineHandover.Ops<String> {
            override fun prepare() = true
            override fun retire(engine: String) = true
            override fun create(lighter: Boolean) = "新的"
            override fun start(engine: String) = Unit
            override fun abort(engine: String) = Unit
            override fun onAir(engine: String?) = Unit
            override fun adopted(engine: String, lighter: Boolean) = Unit
            override fun kept() = Unit
            override fun stuck() = Unit
            override fun failed(error: Throwable) = Unit
        }) { work += it }
        wait(1.0, total = 480)
        seat.switchToLighter()
        assertTrue(wait(24.0, total = 480, quiet = seat::quiet, switching = seat.switching).isEmpty())
        val (at, what) = wait(10.0, total = 480, quiet = seat::quiet, switching = seat.switching).single()
        assertEquals(Verdict.SWITCH_STUCK, what)
        assertTrue("$at", at in 0.5..1.5)
        assertEquals(ChannelFault.ENGINE, ChannelTrack().failed(StarveFuse.SWITCH_STUCK_REASON).loss?.fault)
        assertEquals("说给用户的就是这句，没有被换成笼统的话", StarveFuse.SWITCH_STUCK_REASON, ChannelTrack().failed(StarveFuse.SWITCH_STUCK_REASON).loss?.why)
    }
}
