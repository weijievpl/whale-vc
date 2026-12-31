/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import com.rvc.app.InputSpscRing
import com.rvc.app.OutputSpscRing
import com.rvc.app.VoiceOutlet
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-220：正在播的这一拍，对得上是哪一刻录到的话；对不上就老实说不知道。 */
class HeardAtTest {
    @Test fun everySampleIsNumberedAndABreakStartsANewStretch() {
        val clock = CaptureClock()
        val a = clock.took(960)
        val b = clock.took(441)
        assertEquals(441L, b - a)
        clock.broke()
        val c = clock.took(960)
        assertEquals(HeardAt.stretch(b) + 1, HeardAt.stretch(c))
        assertTrue("断过以后只会更靠后", c > b)
        assertEquals("往回数一个窗口也还在这一段里", HeardAt.stretch(c), HeardAt.stretch(HeardAt.shift(c, -200_000)))
        assertEquals(HeardAt.NONE, HeardAt.shift(HeardAt.NONE, -960))
        repeat(5_000_000) { clock.broke() }
        assertTrue("断多少次都不会变成负数", clock.took(1) >= 0)
    }

    @Test fun theCaptureRingCarriesThePositionOfEachSlot() {
        val ring = InputSpscRing(slotCount = 4)
        val pcm = FloatArray(1_920)
        assertTrue(ring.offer(pcm, 0, 960, end = 5_000L))
        assertTrue(ring.offer(pcm, 960, 960))
        val out = FloatArray(960)
        ring.poll(out)
        assertEquals(5_000L, ring.polledEnd)
        ring.poll(out)
        assertEquals("没说的就是不知道，不沿用上一格的", HeardAt.NONE, ring.polledEnd)
    }

    @Test fun thePlaybackSideFindsWhereEachBlockCameFrom() {
        val ring = OutputSpscRing()
        val outlet = VoiceOutlet(ring)
        val mark = VoiceOutlet.QueueMark()
        val block = FloatArray(960)
        outlet.admit("甲")
        mark.heardNext(100_000L)
        outlet.write("甲", FloatArray(1_920), mark)
        // 接缝往后挪了 37 个样本：第二段的来处不是第一段接着数的。
        mark.heardNext(101_957L)
        outlet.write("甲", FloatArray(1_920), mark)
        outlet.write("甲", FloatArray(960), mark)
        val from = List(5) { outlet.read(block); outlet.heard() }
        assertEquals(listOf(100_000L, 100_960L, 101_957L, 102_917L, HeardAt.NONE), from)
    }

    @Test fun refusedAndForgottenPositionsNeverLeakIntoTheNextVoice() {
        val outlet = VoiceOutlet(OutputSpscRing())
        val old = VoiceOutlet.QueueMark()
        val fresh = VoiceOutlet.QueueMark()
        val block = FloatArray(960)
        outlet.admit("新")
        old.heardNext(7_000L)
        assertEquals(VoiceOutlet.REFUSED, outlet.write("旧", FloatArray(960), old))
        outlet.write("新", FloatArray(960), fresh)
        outlet.read(block)
        assertEquals(HeardAt.NONE, outlet.heard())
        outlet.admit("旧")
        outlet.write("旧", FloatArray(960), old)
        outlet.read(block)
        assertEquals("被拒收的那一次已经作废，不会记到下一段头上", HeardAt.NONE, outlet.heard())
    }

    @Test fun aReaderFarBehindSaysItDoesNotKnow() {
        val spans = HeardSpans()
        assertEquals("一段都没有", HeardAt.NONE, spans.find(0L))
        for (i in 0 until 100) spans.put(i * 1_000L, 500_000L + i * 1_000L)
        assertEquals("那一格早被改写了", HeardAt.NONE, spans.find(3_000L))
        assertEquals(500_000L + 95_500L, spans.find(95_500L))
    }

    /** 降噪攒着半帧时，出来的那一段要再往前算半帧；重置以后从头算。 */
    @Test fun aShortReadLeftInsideTheDenoiserIsCounted() {
        val held = HeldBack()
        assertEquals(0, held.after(960, 960))
        assertEquals("读到 720，只出来 480", 240, held.after(720, 480))
        assertEquals("读到 100，一个都没出来", 340, held.after(100, 0))
        assertEquals(340, held.after(960, 960))
        assertEquals("凑满了一起出来", 0, held.after(140, 480))
        held.after(200, 0)
        held.reset()
        assertEquals(0, held.after(960, 960))
    }

    /** 写的一边不等人、一圈圈往前跑：查到的要么整条都对，要么「不知道」，两段的数从不拼在一起。 */
    @Test fun beingLappedNeverMixesTwoSpans() {
        val spans = HeardSpans()
        val written = java.util.concurrent.atomic.AtomicInteger()
        val total = 400_000
        val writer = thread { for (i in 0 until total) { spans.put(i * 480L, 1_000_000L + i * 1_440L); written.set(i + 1) } }
        var wrong: String? = null
        var known = 0
        var span = 0
        var n = 0
        while (span < total - 1) {
            // 挑一段已经写过的，离最新的 0 到 39 段：有的还在，有的刚被盖掉。
            span = maxOf(span, written.get() - 1 - n++ % 40)
            val got = spans.find(span * 480L + 5)
            if (got == HeardAt.NONE) continue
            known++
            if (got != 1_000_000L + span * 1_440L + 5) wrong = "$span → $got"
        }
        writer.join(10_000)
        assertNull(wrong)
        assertTrue("真的查到过：$known", known > 0)
    }

    /** 一条线程边写边让另一条查：查到的要么对，要么「不知道」，从来不会错。 */
    @Test fun writingAndLookingAtTheSameTimeNeverGivesAWrongAnswer() {
        val spans = HeardSpans()
        var wrong: String? = null
        val gate = java.util.concurrent.Semaphore(20)
        val writer = thread { for (i in 0 until 20_000) { gate.acquire(); spans.put(i * 480L, 1_000_000L + i * 960L) } }
        for (i in 0 until 20_000) {
            var got = spans.find(i * 480L + 7)
            while (got == HeardAt.NONE || (got - 7 - 1_000_000L) % 960L != 0L) { Thread.onSpinWait(); got = spans.find(i * 480L + 7) }
            if (got != 1_000_000L + i * 960L + 7) wrong = "$i → $got"
            gate.release()
        }
        writer.join(10_000)
        assertNull(wrong)
    }
}
