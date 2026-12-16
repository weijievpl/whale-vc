/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 性能 P3：推理每块零分配——只复用特征线程独占的缓冲，跨线程交接的缓冲不动。 */
class InferenceZeroAllocTest {

    @Test
    fun snapshotIntoMatchesTheAllocatingSnapshot() {
        val window = NativeCaptureWindow(10)
        val rnd = Random(3)
        repeat(7) { window.append(FloatArray(4) { rnd.nextFloat() }) }
        val reused = FloatArray(10)
        val out = window.snapshotInto(reused)
        assertSame(reused, out)
        assertArrayEquals(window.snapshot(), out, 0f)
    }

    @Test
    fun windowPoolNeverHandsOutABufferStillQueuedForFeatures() {
        val cap = NativeRvcEngine.MAX_IN_FLIGHT
        val pool = FeatureWindowPool(cap, windowSize = 8)
        assertEquals(cap + 1, pool.size)
        // 模拟：受理时在途 < cap；特征队列 FIFO；部分块是静音、在特征线程里就结束，其余进合成。
        val rnd = Random(11)
        val featQueue = ArrayDeque<FloatArray>()
        val inSyn = ArrayDeque<Int>()
        var pending = 0
        repeat(20_000) {
            when (rnd.nextInt(3)) {
                0 -> if (pending < cap) {
                    val buffer = pool.next()
                    assertTrue("新块的缓冲不得与特征队列里的块撞车", featQueue.none { it === buffer })
                    featQueue.addLast(buffer); pending++
                }
                1 -> if (featQueue.isNotEmpty()) {
                    featQueue.removeFirst()
                    if (rnd.nextBoolean()) pending-- else inSyn.addLast(1) // 静音块在特征线程结束
                }
                else -> if (inSyn.isNotEmpty()) { inSyn.removeFirst(); pending-- }
            }
        }
    }

    @Test
    fun streamingDecimatorDoubleBuffersWithoutCorruptingTheLastResult() {
        val d = LiveDecimator()
        val rnd = Random(5)
        val hop = 1_440
        val base = FloatArray(4_320 + hop * 4) { rnd.nextFloat() - 0.5f }
        fun window(k: Int) = base.copyOfRange(k * hop, k * hop + 4_320)
        val r1 = d.process(window(0), hop)
        val c1 = r1.copyOf()
        val r2 = d.process(window(1), hop)
        assertNotSame(r1, r2)
        assertArrayEquals("下一次流式调用不得改写上一次的结果", c1, r1, 0f)
        val c2 = r2.copyOf()
        val r3 = d.process(window(2), hop)
        assertSame("稳态双缓冲轮用，不再新建", r1, r3)
        assertArrayEquals(c2, r2, 0f)
        // 复用缓冲的结果与独立整窗计算一致（流式重叠复用本来就是逐位等价）。
        assertArrayEquals(LiveDecimator().process(window(2), 0), r3, 1e-6f)
        val iso = d.process(window(3), 0)
        assertFalse("独立整窗调用不碰流式双缓冲", iso === r2 || iso === r3)
    }

    @Test
    fun engineOnlyReusesFeatureThreadBuffers() {
        val src = File("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("val win48 = history.snapshotInto(windowPool.next())"))
        assertTrue(src.contains("blockOrder.tryAcquire(pcm48.size, MAX_IN_FLIGHT)"))
        assertTrue(src.contains("private val windowPool = FeatureWindowPool(MAX_IN_FLIGHT, WIN48)"))
        assertTrue(src.contains("val hub = hubertFeatureFor(hubert ?:"))
        assertTrue(src.contains("val f0 = f0Scratch"))
        val syn = src.substringAfter("synExec.execute {").substringBefore("featExec.execute {")
        assertFalse("窗口缓冲只在特征线程里用，不交给合成线程", syn.contains("win48") || syn.contains("f0Scratch"))
        assertFalse("没有硬写 ORT 固定输出", src.contains("pinnedOutputs"))
    }
}
