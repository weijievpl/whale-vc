/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-196：暂停和换引擎的空窗里，送出去的只能是零。旧引擎写正数、新引擎写负数，混进来一个样本都看得见。 */
class VoiceOutletTest {
    private val ring = OutputSpscRing()
    private val outlet = VoiceOutlet(ring)
    private val block = FloatArray(960)
    private val hop = 14_400

    private fun say(who: Any, value: Float) = outlet.write(who, FloatArray(hop) { value })

    private fun assertSilent(why: String) {
        block.fill(9f)
        assertEquals(why, VoiceOutlet.SILENT, outlet.read(block))
        assertArrayEquals(why, FloatArray(block.size), block, 0f)
    }

    @After fun quietTheBus() {
        AudioMixBus.ambient.percent = 0f
        AudioMixBus.ambient.requestReset()
        AudioMixBus.playbackLimiter.requestReset()
    }

    @Test fun pausingCutsTheOldVoiceAtOnceWithoutATail() {
        outlet.admit("旧")
        assertEquals(hop, say("旧", 0.5f))
        assertEquals(960, outlet.read(block))
        assertEquals(0.5f, block.last(), 0f)

        outlet.admit(null)
        assertEquals("迟到的一段一个样本都不收", VoiceOutlet.REFUSED, say("旧", 0.5f))
        repeat(50) { assertSilent("第 $it 块") }
        assertEquals("预料之中的安静，不算断声", 0L, ring.underrunCount())
        assertEquals(1L, outlet.refused)
        assertEquals("旧话也没有留在环里", 0, ring.bufferedSamples())
    }

    /** 换得比播放线程醒来还快：它没看见中间那次「谁都不许出声」，旧话照样不能漏。 */
    @Test fun aSwitchBetweenTwoReadsStillDropsEverythingOld() {
        outlet.admit("旧")
        say("旧", 0.5f)
        outlet.read(block)
        outlet.admit(null)
        outlet.admit("新")
        assertEquals(VoiceOutlet.REFUSED, say("旧", 0.5f))
        assertSilent("新的还没说第一句")
        assertEquals(hop, say("新", -0.5f))
        val heard = ArrayList<Float>()
        repeat(hop / 960) { assertEquals(960, outlet.read(block)); heard += block.toList() }
        assertTrue("一个旧样本都没有", heard.all { it <= 0f })
        assertTrue("从安静里淡进来，不是一下子冲到头", heard.first() > -0.01f)
        assertEquals(-0.5f, heard.last(), 0f)
    }

    /** T-205：换的前后环里一个样本都没多写，也算换过一回：后级机架靠这个收掉旧的尾巴。 */
    @Test fun everyHandoverIsSeenEvenWhenNothingWasWrittenInBetween() {
        outlet.admit("旧")
        say("旧", 0.5f)
        repeat(hop / 960) { outlet.read(block) }
        val old = outlet.turn
        outlet.admit("旧")
        outlet.read(block)
        assertEquals("还是它，不算换", old, outlet.turn)
        outlet.admit(null)
        outlet.admit("新")
        assertSilent("新的还没开口")
        assertTrue(outlet.turn != old)
        say("新", -0.5f)
        outlet.read(block)
        assertTrue("环是空的时候换，新的一样从安静里淡进来", block[0] > -0.01f)
    }

    /** T-205：每一块都说得出自己是写进环里的第几个样本，换音色按它对齐。 */
    @Test fun everyBlockKnowsWhereItStarts() {
        outlet.admit("旧")
        say("旧", 0.5f)
        for (i in 0 until 5) { outlet.read(block); assertEquals(i * 960L, outlet.position) }
        outlet.admit("新")
        say("新", -0.5f)
        outlet.read(block)
        assertEquals("跳过了旧的那一截", hop.toLong(), outlet.position)
        outlet.read(block)
        assertEquals(hop + 960L, outlet.position)
    }

    /** T-215：写之前剩多少才是余量；写之后的数里有刚推进去的一整段，看着高并不说明不缺。 */
    @Test fun theLevelBeforeAndAfterAWriteAreKeptApart() {
        val mark = VoiceOutlet.QueueMark()
        assertEquals(VoiceOutlet.QueueMark.NONE, mark.before)
        outlet.admit("旧")
        outlet.write("旧", FloatArray(hop), mark)
        assertEquals(0, mark.before)
        assertEquals(hop, mark.after)
        repeat(13) { outlet.read(block) }
        outlet.write("旧", FloatArray(hop), mark)
        assertEquals("还剩两拍的时候下一段到了", 2 * 960, mark.before)
        assertEquals(2 * 960 + hop, mark.after)
    }

    @Test fun onlyWhatWasReallyAcceptedCounts() {
        val mark = VoiceOutlet.QueueMark()
        outlet.admit("旧")
        repeat(4) { outlet.write("旧", FloatArray(hop), mark) }
        outlet.write("旧", FloatArray(hop), mark)
        assertEquals(4 * hop, mark.before)
        assertEquals("环只有这么大，多的没收", ring.capacitySamples, mark.after)
    }

    /** 新旧两台同时在写：被拒的那台不能拿别人的水位当自己的，作废的旧话也不算新引擎的余量。 */
    @Test fun aRefusedWriteReportsNoLevelAndVoidedAudioIsNotAReserve() {
        val old = VoiceOutlet.QueueMark()
        val fresh = VoiceOutlet.QueueMark()
        outlet.admit("旧")
        outlet.write("旧", FloatArray(hop), old)
        outlet.admit("新")
        assertEquals(hop, outlet.write("新", FloatArray(hop), fresh))
        assertEquals("播放线程还没来得及丢，但那一截不会再播", 0, fresh.before)
        assertEquals(hop, fresh.after)
        assertEquals(VoiceOutlet.REFUSED, outlet.write("旧", FloatArray(hop), old))
        assertEquals(VoiceOutlet.QueueMark.NONE, old.before)
        assertEquals(VoiceOutlet.QueueMark.NONE, old.after)
        assertEquals("旧的被拒不影响新的那份", hop, fresh.after)
    }

    /** T-215：跳过去以后，说得出接下来是第几个样本；刚好换了引擎就不跳，那是看着旧的那一截决定的。 */
    @Test fun skippingIsOnlyDoneInTheTurnItWasDecidedFor() {
        outlet.admit("旧")
        outlet.write("旧", FloatArray(hop))
        outlet.read(block)
        assertTrue(outlet.quietAhead(2_160, 0.001f))
        assertEquals(960, outlet.read(block, skip = 240))
        assertEquals(240, outlet.skipped)
        assertEquals(960L + 240L, outlet.position)
        outlet.read(block)
        assertEquals("只跳那一次", 0, outlet.skipped)
        assertEquals(2 * 960L + 240L, outlet.position)

        outlet.admit("新")
        assertTrue("旧的那一截不算数", !outlet.quietAhead(960, 0.001f))
        assertTrue("也不能放一拍静音顶着", !outlet.hold(block))
        say("新", -0.5f)
        outlet.read(block, skip = 240)
        assertEquals(0, outlet.skipped)
        assertEquals("新的从头放起，一个样本都没少", hop.toLong(), outlet.position)
    }

    @Test fun holdingABeatLeavesTheRingAlone() {
        outlet.admit("旧")
        outlet.write("旧", FloatArray(hop) { if (it < 1_920) 0f else 0.5f })
        outlet.read(block)
        block.fill(9f)
        assertTrue(outlet.hold(block))
        assertArrayEquals(FloatArray(960), block, 0f)
        assertEquals(hop - 960, ring.bufferedSamples())
        assertEquals(960L, outlet.position)
        outlet.read(block)
        outlet.read(block)
        assertEquals("接着放，不重新淡入", 0.5f, block[0], 0f)
        assertEquals(0L, ring.underrunCount())
    }

    @Test fun aRealGapStillFadesOutAndIsCounted() {
        outlet.admit("旧")
        say("旧", 0.5f)
        repeat(hop / 960) { outlet.read(block) }
        assertEquals("引擎该出声却没跟上：这才是断声", 0, outlet.read(block))
        assertEquals(1L, ring.underrunCount())
        assertTrue("照旧淡出，不咔哒一下", block[0] > 0.4f && block.last() == 0f)
        outlet.admit("旧")
        say("旧", 0.5f)
        assertEquals("还是它在出声，不当成换了一台", 960, outlet.read(block))
        assertTrue(block.last() > 0.4f)
    }

    /** 走真正的混音：开着环境音时暂停，对方不能从环境音里听到麦克风这边。 */
    @Test fun nothingFromTheMicrophoneLeaksIntoTheGap() {
        val bus = AudioMixBus
        bus.ambient.percent = 0.3f
        bus.ambient.requestReset()
        fun room() = bus.ambient.capturePair(FloatArray(960) { 0.6f }, 960, FloatArray(960), 960)
        fun play(): FloatArray {
            room()
            val voiced = outlet.read(block) != VoiceOutlet.SILENT
            bus.mixInPlace(block, block.size, 0L, voiced)
            return block
        }
        repeat(8) { room() }
        outlet.admit("旧")
        say("旧", 0.1f)
        repeat(6) { play() }
        assertTrue("对照：正常出声时环境音是垫着的", play().last() > 0.2f)

        outlet.admit(null)
        repeat(300) { assertArrayEquals("第 $it 块", FloatArray(960), play(), 0f) }

        outlet.admit("新")
        assertArrayEquals("新的还没出声也一样", FloatArray(960), play(), 0f)
        say("新", 0.1f)
        repeat(6) { play() }
        assertTrue("恢复以后环境音跟着回来", play().last() > 0.2f)
    }

    /** 真线程：在任的和刚被换掉的抢着写、随时换人，播放线程一直读。越新的引擎写的数越小，读到大的就是漏了旧的。 */
    @Test fun readersNeverHearAnEngineThatWasAlreadyReplaced() {
        val tickets = List(200) { Any() }
        val turn = AtomicInteger(0)
        val ceiling = AtomicInteger(1000)
        val finished = AtomicBoolean(false)
        val wrong = AtomicReference<String?>(null)
        val heard = AtomicInteger(0)
        val writers = List(2) { late ->
            thread {
                while (!finished.get()) {
                    val who = (turn.get() - late).coerceAtLeast(0)
                    outlet.write(tickets[who], FloatArray(480) { 1000f - who })
                    Thread.yield()
                }
            }
        }
        val reader = thread {
            val got = FloatArray(960)
            while (!finished.get()) {
                val top = ceiling.get()
                if (outlet.read(got) > 0) heard.incrementAndGet()
                got.firstOrNull { it > top }?.let { wrong.compareAndSet(null, "换到 $top 以后还读到 $it") }
            }
        }
        for (generation in tickets.indices) {
            turn.set(generation)
            outlet.admit(null)
            outlet.admit(tickets[generation])
            ceiling.set(1000 - generation)
            Thread.sleep(1)
        }
        finished.set(true)
        (writers + reader).forEach { it.join(5_000) }
        assertNull(wrong.get(), wrong.get())
        assertTrue("真的听到过声音，才算查过", heard.get() > 0)
    }
}
