/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.nativeengine.HotPathSignals.allocatedBytes
import com.rvc.app.nativeengine.HotPathSignals.assertSameBits
import com.rvc.app.nativeengine.HotPathSignals.noise
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** T-216：特征线程交给合成线程的固定槽。 */
class FeatureSlotsTest {
    private val frames = NativeRvcEngine.T

    @Test fun aSlotIsNotLentAgainUntilItsOwnBlockReturnsIt() {
        val slots = FeatureSlots(3, frames)
        val a = slots.lend(1, 256)
        val b = slots.lend(2, 256)
        val c = slots.lend(3, 256)
        assertEquals("三块在途，三个不同的槽", 3, setOf(a, b, c).size)
        assertFalse("别的块还不了", a.giveBack(2))
        val extra = slots.lend(4, 256)
        assertTrue("不够就另开，不抢", extra !== a && extra !== b && extra !== c)
        assertEquals(1L, slots.spilled)
        assertTrue(b.giveBack(2))
        assertFalse("还两次不作数", b.giveBack(2))
        assertSame(b, slots.lend(5, 256))
        assertFalse("迟到的旧块不能把新块的槽还掉", b.giveBack(2))
        extra.giveBack(4)
        a.giveBack(1)
        assertNotSame("另开的那份不进池子", extra, slots.lend(6, 256))
        assertEquals("固定 3 个槽，借出 6 次，不够另开 1 次", slots.describe())
    }

    @Test fun aVoiceWithAnotherWidthGetsItsOwnSlotsAndOldOnesStayWithTheirBlocks() {
        val slots = FeatureSlots(3, frames)
        val old = slots.lend(1, 768)
        old.phone.fill(7f)
        val next = List(3) { slots.lend(2L + it, 256) }
        assertTrue(next.all { it.phone.size == frames * 256 && it !== old })
        next.forEach { it.phone.fill(1f) }
        assertTrue("换音色时还在途的旧块不受影响", old.phone.size == frames * 768 && old.phone.all { it == 7f })
        assertTrue(old.giveBack(1))
        next[0].giveBack(2)
        assertSame("还回来的旧槽不会再借出去", next[0], slots.lend(9, 256))
        assertEquals(0L, slots.spilled)
    }

    /** 上一块的内容一个都不能漏进这一块：长的、短的、窄的都写一遍。 */
    @Test fun packingIntoAUsedSlotGivesExactlyWhatAFreshArrayWould() {
        val slots = FeatureSlots(1, frames)
        val random = Random(5)
        for (block in 0L until 60L) {
            val width = if (block < 30) 768 else 256
            val channels = if (block % 5 == 0L) width / 2 else width
            val rows = 40 + random.nextInt(20)
            val flat = noise(rows * channels, block + 1)
            val slot = slots.lend(block, width)
            slot.phone.fill(Float.NaN)
            slot.raw.fill(Float.NaN)
            assertSame(slot.phone, packHubertPhone(flat, channels, frames, width, slot.phone))
            assertSameBits("特征", packHubertPhone(flat, channels, frames, width), slot.phone)
            assertSameBits("原特征", packHubertPhone(flat, channels, frames, width), packHubertPhone(flat, channels, frames, width, slot.raw))
            val f0 = FloatArray(frames) { if (random.nextInt(4) == 0) 0f else 60f + random.nextFloat() * 1_000f }
            val shift = random.nextInt(-12, 13).toFloat()
            slot.pitch.fill(-1L)
            slot.pitchf.fill(Float.NaN)
            Rmvpe.f0ToPitch(f0, shift, slot.pitch, slot.pitchf)
            val (pitch, pitchf) = Rmvpe.f0ToPitch(f0, shift)
            assertArrayEquals(pitch, slot.pitch)
            assertSameBits("音高", pitchf, slot.pitchf)
            assertTrue(slot.giveBack(block))
        }
        assertTrue("宽度不对就拒绝", runCatching { packHubertPhone(FloatArray(768), 768, frames, 768, FloatArray(256)) }.isFailure)
    }

    /** 和引擎一样：受理有上限，特征线程写、合成线程读完才还；中间夹着跳过的块、出错的块和换音色。 */
    @Test fun twoRealThreadsNeverSeeEachOthersBlocks() {
        val order = NativeBlockOrder()
        val slots = FeatureSlots(NativeRvcEngine.MAX_IN_FLIGHT, frames)
        val feature = Executors.newSingleThreadExecutor()
        val synth = Executors.newSingleThreadExecutor()
        val problem = AtomicReference<String>()
        val used = HashSet<FeatureSlot>()
        var accepted = 0L
        try {
            for (block in 0L until 3_000L) {
                while (order.tryAcquire(1, NativeRvcEngine.MAX_IN_FLIGHT) == null) Thread.yield()
                accepted++
                val width = if (block / 1_000 % 2 == 0L) 8 else 4
                feature.execute {
                    val slot = slots.lend(block, width)
                    used += slot
                    if (block % 17 == 0L) {
                        slot.giveBack(block)
                        order.finish()
                        return@execute
                    }
                    slot.phone.fill(block.toFloat())
                    slot.pitchf.fill(block.toFloat())
                    synth.execute {
                        try {
                            if (block % 5 == 0L) Thread.yield()
                            if (slot.phone.size != frames * width || slot.phone.any { it != block.toFloat() } || slot.pitchf.any { it != block.toFloat() }) {
                                problem.compareAndSet(null, "第 $block 块读到了别的块")
                            }
                        } finally {
                            slot.giveBack(block)
                            order.finish()
                        }
                    }
                }
            }
            val done = CountDownLatch(1)
            feature.execute { synth.execute { done.countDown() } }
            assertTrue(done.await(30, TimeUnit.SECONDS))
            assertNull(problem.get(), problem.get())
            assertEquals("先还槽再放行名额，三个槽就永远够", 0L, slots.spilled)
            assertEquals(accepted, slots.lent)
            assertTrue("全程只有这几份内存：${used.size}", used.size <= 3 * NativeRvcEngine.MAX_IN_FLIGHT)
        } finally {
            feature.shutdownNow()
            synth.shutdownNow()
        }
    }

    /** T-212 §7.1 的门槛是少分配八成。 */
    @Test fun atLeastEightyPercentLessIsAllocatedPerBlock() {
        val flat = noise(50 * 768, 3)
        val f0 = FloatArray(frames) { 200f }
        val slots = FeatureSlots(3, frames)
        fun perBlock(slot: (Long) -> FeatureSlot?): Long {
            fun run(blocks: Int) = repeat(blocks) {
                val lent = slot(it.toLong())
                packHubertPhone(flat, 768, frames, 768, lent?.raw)
                packHubertPhone(flat, 768, frames, 768, lent?.phone)
                Rmvpe.f0ToPitch(f0, 0f, lent?.pitch ?: LongArray(frames), lent?.pitchf ?: FloatArray(frames))
                lent?.giveBack(it.toLong())
            }
            run(20)
            val before = allocatedBytes()
            run(100)
            return (allocatedBytes() - before) / 100
        }
        val old = perBlock { null }
        val now = perBlock { slots.lend(it, 768) }
        HostNativeBuild.note("[T-216 特征槽] 每块分配 $old → $now 字节")
        assertTrue("旧的：$old", old > 2 * 300_000)
        assertTrue("新的：$now", now * 5 < old)
    }
}
