/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-164 P2-D：停排在后台、放在会话线程上，谁先谁后都不能碰到已经放掉的录音。 */
class StreamGateTest {
    private fun CountDownLatch.arrives() = assertTrue("等太久了", await(5, TimeUnit.SECONDS))
    private fun Thread.ends() { join(5_000); assertFalse("还没结束", isAlive) }

    /** 一只假录音：放掉以后再碰它就记一笔，真机上那是崩溃。 */
    private class Mic(private val onStop: () -> Unit = {}) {
        val log: MutableList<String> = Collections.synchronizedList(ArrayList<String>())
        private val freed = AtomicBoolean()
        val touchedAfterFree = AtomicInteger()
        val gate = StreamGate(
            halt = { if (freed.get()) touchedAfterFree.incrementAndGet(); log += "停"; onStop(); if (freed.get()) touchedAfterFree.incrementAndGet() },
            free = { if (!freed.compareAndSet(false, true)) touchedAfterFree.incrementAndGet(); log += "放" },
        )
    }

    /** 主线程叫的停排在后面，前面一件卡着；会话自己先收尾放掉了。轮到那个停时必须跳过。 */
    @Test fun aStopThatWaitedTooLongSkipsAReleasedMic() {
        val lane = AudioLane("test-gate") { true }
        val busy = CountDownLatch(1)
        val through = CountDownLatch(1)
        val mic = Mic()
        lane.run { busy.await(5, TimeUnit.SECONDS) }
        lane.run { mic.gate.stop(); through.countDown() }
        mic.gate.close()
        assertTrue(mic.gate.gone)
        assertEquals(listOf("停", "放"), mic.log.toList())
        busy.countDown()
        through.arrives()
        assertEquals("后来轮到的停什么都没做", listOf("停", "放"), mic.log.toList())
        assertEquals(0, mic.touchedAfterFree.get())
    }

    /** 已经停到一半：放的那边等它停完；别的录音不受影响。 */
    @Test fun releaseWaitsForAStopThatIsAlreadyRunning() {
        val stopping = CountDownLatch(1)
        val service = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val mic = Mic { if (first.getAndSet(false)) { stopping.countDown(); service.await(5, TimeUnit.SECONDS) } }
        val stopper = Thread { mic.gate.stop() }.apply { start() }
        stopping.arrives()
        val closer = Thread { mic.gate.close() }.apply { start() }
        while (!mic.gate.gone) Thread.yield()
        assertEquals("还停着，不能放", listOf("停"), mic.log.toList())
        val other = Mic()
        other.gate.stop()
        other.gate.close()
        assertEquals("另一只照样停、照样放", listOf("停", "停", "放"), other.log.toList())
        mic.gate.stop()
        assertEquals("有人来放了，再叫停马上返回，不跟着等", listOf("停"), mic.log.toList())
        service.countDown()
        stopper.ends()
        closer.ends()
        assertEquals("放", mic.log.last())
        assertEquals(1, mic.log.count { it == "放" })
        assertEquals(0, mic.touchedAfterFree.get())
    }

    /** 停还是要能把卡在读取里的线程叫出来，不然收尾等不到它。 */
    @Test fun stopStillWakesABlockedRead() {
        val halted = CountDownLatch(1)
        val mic = Mic { halted.countDown() }
        val reading = CountDownLatch(1)
        val reader = Thread { reading.countDown(); halted.await(5, TimeUnit.SECONDS) }.apply { start() }
        reading.arrives()
        mic.gate.stop()
        reader.ends()
        assertFalse("只是停，没放", mic.gate.gone)
        mic.gate.close()
        assertEquals(1, mic.log.count { it == "放" })
    }

    @Test fun manyClosersReleaseItExactlyOnce() {
        repeat(200) {
            val mic = Mic()
            val start = CyclicBarrier(4)
            val threads = listOf<() -> Unit>(mic.gate::stop, mic.gate::close, mic.gate::stop, mic.gate::close).map { act -> Thread { start.await(); act() }.apply { start() } }
            threads.forEach { it.ends() }
            assertEquals(1, mic.log.count { it == "放" })
            assertEquals("放掉以后没有人再碰它", "放" to 0, mic.log.last() to mic.touchedAfterFree.get())
        }
    }

    @Test fun aMicThatFailsToStopIsStillReleased() {
        val mic = Mic { error("AudioRecord.stop 抛了错") }
        mic.gate.stop()
        mic.gate.close()
        assertEquals(listOf("停", "停", "放"), mic.log.toList())
    }
}
