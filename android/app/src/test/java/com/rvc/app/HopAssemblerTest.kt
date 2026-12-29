/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-196：断口两边的录音不能拼进同一段。录音写成从 0 数起的数，缺了一截数字就跳，拼错了一眼看得出。 */
class HopAssemblerTest {
    private val slot = 4
    private var next = 0
    private fun record(ring: InputSpscRing) = ring.offer(FloatArray(slot) { (next++).toFloat() })

    /** 和推理线程一样的走法。返回交给引擎的每一段，和告诉过引擎几次「接不上」。 */
    private fun drain(ring: InputSpscRing, hops: HopAssembler, out: MutableList<FloatArray>): Int {
        val block = FloatArray(slot)
        var told = 0
        while (true) {
            val n = ring.poll(block)
            if (n == 0) return told
            if (hops.broke(ring.breaks)) told++
            var off = 0
            while (off < n) {
                off += hops.take(block, off, n)
                hops.whole()?.let { out += it.copyOf() }
            }
        }
    }

    private fun assertSeamless(hop: FloatArray) {
        for (i in 1 until hop.size) assertEquals("断口被拼进了一段：${hop.toList()}", hop[i - 1] + 1f, hop[i], 0f)
    }

    @Test fun aBreakThrowsAwayTheHalfThatWasWaiting() {
        val ring = InputSpscRing(slotCount = 16, slotSamples = slot)
        val hops = HopAssembler(10)
        val out = ArrayList<FloatArray>()
        repeat(4) { record(ring) }
        assertEquals(0, drain(ring, hops, out))
        assertArrayEquals(FloatArray(10) { it.toFloat() }, out.single(), 0f)

        // 手上攒着 10..15 六个，这时换了麦克风，中间缺了一百个。
        next += 100
        ring.tear()
        repeat(3) { record(ring) }
        assertEquals("只说一次", 1, drain(ring, hops, out))
        assertEquals(2, out.size)
        assertArrayEquals("从断口后面第一个样本重新攒", FloatArray(10) { 116f + it }, out[1], 0f)
    }

    /** 各种断法混在一起：换麦、写满丢了、跳过旧的。交给引擎的每一段里面都必须是连着的。 */
    @Test fun noHopEverSpansABreak() {
        val random = java.util.Random(196)
        val ring = InputSpscRing(slotCount = 12, slotSamples = slot, dropBatchSlots = 3)
        for (size in listOf(6, 10, 32)) {
            val hops = HopAssembler(size)
            val out = ArrayList<FloatArray>()
            repeat(400) {
                when (random.nextInt(10)) {
                    0 -> { next += 50; ring.tear() }
                    1 -> repeat(14) { record(ring) }
                    2 -> ring.skipOldest()
                    else -> record(ring)
                }
                if (random.nextInt(3) == 0) drain(ring, hops, out)
            }
            drain(ring, hops, out)
            assertTrue("$size：总要交得出东西来，才算查过", out.size > 10)
            out.forEach(::assertSeamless)
        }
    }

    @Test fun aNewEngineStartsFromAnEmptyHopOfItsOwnLength() {
        val hops = HopAssembler(6)
        val source = FloatArray(12) { it.toFloat() }
        assertEquals(4, hops.take(source, 0, 4))
        assertNull(hops.whole())
        hops.restart(8)
        assertEquals("装得下多少放多少", 8, hops.take(source, 4, 12))
        assertArrayEquals(FloatArray(8) { 4f + it }, hops.whole(), 0f)
        assertNull("交出去就从头攒", hops.whole())
        assertFalse(hops.broke(0L))
    }
}
