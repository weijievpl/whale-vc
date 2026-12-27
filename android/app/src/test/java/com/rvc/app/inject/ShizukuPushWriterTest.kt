package com.rvc.app.inject

import com.rvc.app.Delivery
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** PR-D3C：rvc-playback 只入队，同步 Binder transact 只在 ShizukuPushWriter 线程执行。 */
class ShizukuPushWriterTest {
    private class FakeSink : MicInjectSink {
        override val sinkName = "binder"
        val events = mutableListOf<String>()
        val pushes = mutableListOf<ShortArray>()
        @Volatile var alive = true
        var takes = true
        @Volatile var isRunningCalls = 0
        var gate: CountDownLatch? = null
        var releasedGen = -1
        override fun write(pcm: ShortArray, offset: Int, len: Int): Int {
            gate?.await(5, TimeUnit.SECONDS)
            if (!alive || !takes) return 0
            synchronized(this) { pushes += pcm.copyOfRange(offset, offset + len); events += "push:$len" }
            return len
        }
        override fun isRunning(): Boolean { isRunningCalls++; return alive }
        override fun release(gen: Int) { releasedGen = gen }
        override fun flushSilence() { synchronized(this) { events += "silence" } }
    }

    private fun manual(inner: FakeSink, slots: Int = 4, slotSamples: Int = 960, current: () -> Boolean = { true }) =
        ShizukuPushWriter(inner, gen = 3, stillCurrent = current, slots = slots, slotSamples = slotSamples, startThread = false)

    @Test fun writeOnlyEnqueuesAndWriterPushesInOrder() {
        val inner = FakeSink(); val w = manual(inner)
        assertEquals(3, w.write(shortArrayOf(1, 2, 3)))
        assertEquals(2, w.write(shortArrayOf(9, 8, 7, 6), 2, 2))
        assertTrue("producer must not touch Binder", inner.pushes.isEmpty())
        assertTrue(w.pumpOnce()); assertTrue(w.pumpOnce()); assertFalse(w.pumpOnce())
        assertArrayEquals(shortArrayOf(1, 2, 3), inner.pushes[0])
        assertArrayEquals(shortArrayOf(7, 6), inner.pushes[1])
        assertEquals(2L, w.pushedBlocks.get())
    }

    @Test fun oversizedWriteSplitsIntoSlots() {
        val inner = FakeSink(); val w = manual(inner, slots = 4, slotSamples = 960)
        assertEquals(2_000, w.write(ShortArray(2_000)))
        assertEquals(3L, w.queuedBlocks())
        while (w.pumpOnce()) Unit
        assertEquals(listOf(960, 960, 80), inner.pushes.map { it.size })
    }

    @Test fun fullQueueDropsNewestBlockAndCounts() {
        val inner = FakeSink(); val w = manual(inner, slots = 2, slotSamples = 960)
        assertEquals(960, w.write(ShortArray(960) { 1 }))
        assertEquals(960, w.write(ShortArray(960) { 2 }))
        assertEquals("bounded: never blocks the audio thread", 0, w.write(ShortArray(960) { 3 }))
        assertEquals(1L, w.droppedFullBlocks.get())
        assertEquals(960L, w.droppedFullSamples.get())
        while (w.pumpOnce()) Unit
        assertEquals(listOf(1.toShort(), 2.toShort()), inner.pushes.map { it[0] })
    }

    @Test fun supersededGenerationDiscardsQueuedBlocks() {
        var current = true
        val inner = FakeSink(); val w = manual(inner, current = { current })
        w.write(ShortArray(480)); w.write(ShortArray(480))
        current = false // 新会话已接管 currentGen
        while (w.pumpOnce()) Unit
        assertTrue("stale audio must never reach the new session's injector", inner.pushes.isEmpty())
        assertEquals(2L, w.staleDroppedBlocks.get())
    }

    @Test fun flushDrainsQueuedAudioBeforeSilence() {
        val inner = FakeSink(); val w = manual(inner)
        w.write(ShortArray(480)); w.write(ShortArray(240))
        w.flushSilence()
        assertEquals(listOf("push:480", "push:240", "silence"), inner.events)
    }

    @Test fun deadBinderIsDetectedOnWriterThreadAndIsRunningNeverDoesIpc() {
        val inner = FakeSink(); val w = manual(inner)
        assertTrue(w.isRunning()); assertTrue(w.isRunning())
        assertEquals("isRunning reads a local flag only", 0, inner.isRunningCalls)
        inner.alive = false
        w.write(ShortArray(480)); w.pumpOnce()
        assertFalse(w.isRunning())
        assertEquals(-1, w.write(ShortArray(480)))
    }

    /** 判绿灯的凭据：真推过去才算，排进队列、被拒收、已经换代的都不算。 */
    @Test fun onlyARealPushCountsAsDelivered() {
        var now = 100L; var current = true
        val inner = FakeSink()
        val w = ShizukuPushWriter(inner, gen = 3, stillCurrent = { current }, startThread = false, clockNs = { now })
        w.write(ShortArray(480))
        assertEquals("只排了队", Delivery.NEVER, w.deliveredAtNs)
        w.pumpOnce()
        assertEquals(100L, w.deliveredAtNs)
        now = 200L; inner.takes = false
        w.write(ShortArray(480)); w.pumpOnce()
        assertTrue("对面没收，但还活着", w.isRunning())
        assertEquals("被拒收，之前的凭据当场作废", Delivery.NEVER, w.deliveredAtNs)
        inner.takes = true; current = false
        w.write(ShortArray(480)); w.pumpOnce()
        assertEquals("已经换代", Delivery.NEVER, w.deliveredAtNs)
    }

    /** 拒收那一刻绿灯就撤，不等两秒；重新收下马上恢复。各只说一声，不会每块都吵。 */
    @Test fun aRefusalTakesTheGreenAwayAtOnceAndTheNextSuccessBringsItBack() {
        val second = 1_000_000_000L
        var now = 10 * second
        var turns = 0
        val inner = FakeSink()
        val w = ShizukuPushWriter(inner, gen = 3, startThread = false, clockNs = { now }, onTurn = { turns++ })
        fun push(takes: Boolean): Delivery {
            inner.takes = takes
            now += 40_000_000L
            w.write(ShortArray(480)); w.pumpOnce()
            return Delivery.of(openedNs = 0L, lastNs = w.deliveredAtNs, nowNs = now)
        }
        assertEquals(Delivery.FRESH, push(takes = true))
        assertEquals("一直正常就不用说", 0, turns)
        assertEquals("离上次成功才 40 毫秒", Delivery.STALE, push(takes = false))
        assertEquals(1, turns)
        assertEquals(Delivery.STALE, push(takes = false))
        assertEquals("接着拒收不重复说", 1, turns)
        assertTrue("拒收不是断了", w.isRunning())
        assertEquals(Delivery.FRESH, push(takes = true))
        assertEquals(2, turns)
    }

    /** 断的那一刻就说一声，而且只说一次；自己被释放不是断。 */
    @Test fun deathIsReportedOnceAndReleaseIsNotDeath() {
        var deaths = 0
        val inner = FakeSink()
        val w = ShizukuPushWriter(inner, gen = 3, startThread = false, onDead = { deaths++ })
        repeat(3) { w.write(ShortArray(480)) }
        inner.alive = false
        while (w.pumpOnce()) Unit
        assertEquals(1, deaths)
        val closed = ShizukuPushWriter(inner, gen = 4, startThread = false, onDead = { deaths++ })
        closed.write(ShortArray(480)); closed.release(4)
        while (closed.pumpOnce()) Unit
        assertEquals(1, deaths)
    }

    @Test fun releaseHonoursGenerationAndStopsAcceptingAudio() {
        val inner = FakeSink(); val w = manual(inner)
        w.write(ShortArray(480))
        w.release(99)
        assertTrue(w.isRunning()); assertEquals(-1, inner.releasedGen)
        w.release(3)
        assertEquals(3, inner.releasedGen)
        assertEquals(-1, w.write(ShortArray(480)))
        while (w.pumpOnce()) Unit
        assertTrue(inner.pushes.isEmpty())
        assertEquals(1L, w.staleDroppedBlocks.get())
        w.flushSilence(); assertFalse(inner.events.contains("silence"))
    }

    /** 真实线程：Binder 卡住时生产者照样立即返回，放行后按序送达。 */
    @Test fun blockedBinderNeverBlocksTheProducer() {
        val inner = FakeSink(); val gate = CountDownLatch(1); inner.gate = gate
        val w = ShizukuPushWriter(inner, gen = 1, slots = 8, slotSamples = 960)
        try {
            val t0 = System.nanoTime()
            repeat(3) { assertEquals(960, w.write(ShortArray(960) { it.toShort() })) }
            val producerMs = (System.nanoTime() - t0) / 1_000_000
            assertTrue("producer blocked for $producerMs ms", producerMs < 200)
            gate.countDown()
            val deadline = System.nanoTime() + 3_000_000_000L
            while (synchronized(inner) { inner.pushes.size } < 3 && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(3, synchronized(inner) { inner.pushes.size })
        } finally {
            gate.countDown(); w.release(1)
        }
    }
}
