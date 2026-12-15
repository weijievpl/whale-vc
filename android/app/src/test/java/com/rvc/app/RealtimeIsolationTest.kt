package com.rvc.app

import com.rvc.app.nativeengine.AmbientResidualSync
import com.rvc.app.nativeengine.SileroVadGate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** PR-D3C：实时线程隔离原语（RCU 槽、重置请求、无锁 trace、单写者重采样）的纯 JVM 测试。 */
class RealtimeIsolationTest {
    private class Model(val id: Int) { val closed = AtomicBoolean(false); val inUse = AtomicInteger(0) }

    // ---------------------------------------------------------------- QuiescentSlot

    @Test fun emptySlotSkipsBlockAndInstalledValueIsBorrowed() {
        val slot = QuiescentSlot<Model> { it.closed.set(true) }
        assertNull(slot.use { it.id })
        slot.install(Model(7))
        assertEquals(7, slot.use { it.id })
        assertTrue(slot.isPresent())
    }

    /** IO 线程换模型时，正在推理的旧句柄必须等借用归还后才关闭。 */
    @Test fun replacedHandleIsClosedOnlyAfterTheBorrowerReturnsIt() {
        val slot = QuiescentSlot<Model> { it.closed.set(true) }
        val old = Model(1)
        slot.install(old)
        slot.use { borrowed ->
            assertTrue(slot.install(Model(2))) // 推理进行中被换下
            assertFalse("still borrowed → must not be closed", borrowed.closed.get())
            assertEquals(0L, slot.closedCount())
        }
        assertTrue(old.closed.get())
        assertEquals(1L, slot.closedCount())
        assertEquals(2, slot.use { it.id })
    }

    @Test fun clearClosesIdleHandleOnceAndCloserFailureIsSwallowed() {
        var closes = 0
        val slot = QuiescentSlot<Model> { closes++; error("native close failed") }
        slot.install(Model(1))
        assertTrue(slot.clear())
        assertFalse(slot.clear())
        assertEquals(1, closes)
        assertNull(slot.use { it.id })
    }

    @Test fun concurrentBorrowersNeverSeeAClosedHandleAndEveryRetiredHandleClosesOnce() {
        val closeCounts = java.util.concurrent.ConcurrentHashMap<Int, AtomicInteger>()
        val violations = AtomicInteger(0)
        val slot = QuiescentSlot<Model> { m ->
            if (m.inUse.get() != 0) violations.incrementAndGet() // 借用中被关闭
            m.closed.set(true)
            closeCounts.getOrPut(m.id) { AtomicInteger() }.incrementAndGet()
        }
        slot.install(Model(0))
        val stop = AtomicBoolean(false)
        val borrowers = List(4) {
            Thread {
                while (!stop.get()) {
                    slot.use { m ->
                        m.inUse.incrementAndGet()
                        if (m.closed.get()) violations.incrementAndGet()
                        Thread.yield()
                        m.inUse.decrementAndGet()
                    }
                }
            }.apply { start() }
        }
        for (i in 1..2_000) slot.install(Model(i))
        stop.set(true)
        borrowers.forEach { it.join(5_000) }
        slot.clear()
        assertEquals(0, violations.get())
        assertEquals(2_001, closeCounts.size)
        assertTrue(closeCounts.values.all { it.get() == 1 })
    }

    // ---------------------------------------------------------------- ResetRequest / trace

    @Test fun resetRequestIsConsumedOncePerBatchByTheOwner() {
        val r = ResetRequest()
        assertFalse(r.consume())
        r.request(); r.request()
        assertTrue(r.consume())
        assertFalse(r.consume())
        r.request()
        assertTrue(r.consume())
    }

    @Test fun injectTraceRecorderKeepsOrderAndDropsWhenFull() {
        val rec = InjectTraceRecorder(capacity = 2)
        assertTrue(rec.record(1, 960, 960, 10, 20, 1, 0))
        assertTrue(rec.record(2, 960, 0, 30, 40, 1, 0))
        assertFalse("ring full → drop, never block", rec.record(3, 960, 0, 50, 60, 1, 0))
        assertEquals(1L, rec.dropped.get())
        val seqs = mutableListOf<Long>()
        assertEquals(2, rec.drain { seq, _, _, _, _, _, _ -> seqs += seq })
        assertEquals(listOf(1L, 2L), seqs)
        assertEquals(0L, rec.pending())
    }

    // ---------------------------------------------------------------- RvcResampler.Stream

    private fun signal(n: Int) = FloatArray(n) { (0.6 * kotlin.math.sin(it * 0.031) + 0.2 * kotlin.math.sin(it * 0.17)).toFloat() }

    @Test fun anyBlockSizeMatchesWholeStreamWithinOneLsb() {
        val src = signal(9_600)
        val whole = RvcResampler.Stream().process(src, 40_000)
        val s = RvcResampler.Stream()
        val out = ShortArray(4_096)
        val chunked = ArrayList<Short>()
        var off = 0
        val sizes = intArrayOf(480, 1_600, 333, 960, 25, 2_000)
        var k = 0
        while (off < src.size) {
            val n = minOf(sizes[k++ % sizes.size], src.size - off)
            val block = src.copyOfRange(off, off + n)
            val m = s.processInto(block, n, 40_000, 1f, out)
            for (i in 0 until m) chunked += out[i]
            off += n
        }
        assertEquals(whole.size, chunked.size)
        for (i in whole.indices) assertTrue("i=$i", kotlin.math.abs(whole[i] - chunked[i]) <= 1)
    }

    /** 启动线程只 requestReset()，playback 线程在下一块边界应用，结果与全新流一致。 */
    @Test fun crossThreadResetIsAppliedAtTheNextBlockBoundary() {
        val s = RvcResampler.Stream()
        s.process(signal(1_337), 40_000)
        val t = Thread { s.requestReset() }
        t.start(); t.join()
        val block = signal(960)
        assertArrayEquals(RvcResampler.Stream().process(block, 40_000), s.process(block, 40_000))
    }

    @Test fun steadyStateReusesBuffersAndStaysWithinDeclaredBound() {
        val s = RvcResampler.Stream()
        val block = signal(960)
        val out = ShortArray(s.maxOutputFor(960, 40_000))
        s.processInto(block, 960, 40_000, 1f, out)
        val cap = s.extCapacity()
        repeat(200) {
            val m = s.processInto(block, 960, 40_000, 1f, out)
            assertTrue(m <= s.maxOutputFor(960, 40_000))
        }
        assertEquals("no per-block growth", cap, s.extCapacity())
        val pass = ShortArray(960)
        assertEquals(960, RvcResampler.Stream().processInto(block, 960, 48_000, 1f, pass))
        assertEquals(RvcResampler.clampToShort(block[5]), pass[5])
    }

    // ---------------------------------------------------------------- VAD / ambient 跨会话重置

    @Test fun unavailableVadHandleFallsBackToEnergyGate() {
        val g = SileroVadGate(SileroVadGate.Predictor { _, _, _ -> Float.NaN })
        repeat(7) { g.process16k(FloatArray(512) { .1f }) }
        assertTrue(g.process16k(FloatArray(512) { .1f }))
    }

    @Test fun vadResetRequestIsAppliedByTheCaptureThreadAtBlockBoundary() {
        var firstContext = Float.NaN
        val g = SileroVadGate(SileroVadGate.Predictor { x, _, _ -> firstContext = x[0]; 0f })
        g.process16k(FloatArray(512) { .2f })
        g.requestReset()
        g.process16k(FloatArray(512) { -.1f })
        assertEquals("request alone must not mutate state off-thread", .2f, firstContext, 1e-6f)
        g.process48kInPlace(FloatArray(48)) // 采集线程块边界：应用重置
        g.process16k(FloatArray(512) { -.1f })
        assertEquals(0f, firstContext, 0f)
    }

    @Test fun ambientResetRequestClearsResidualAtNextCaptureBoundary() {
        val a = AmbientResidualSync()
        a.percent = 1f
        a.capturePair(FloatArray(960) { .4f }, 960, FloatArray(960), 960)
        a.requestReset()
        a.capturePair(FloatArray(0), 0, FloatArray(0), 0)
        val b = FloatArray(32)
        a.mixInPlace(b, 32, 0)
        assertArrayEquals(FloatArray(32), b, 0f)
    }
}
