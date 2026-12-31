/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-224：「人声检测」和「环境音」以前只在内存里，应用一被清掉就回到关。 */
class MicHabitsTest {
    @get:Rule val folder = TemporaryFolder()

    private class Shelf : MicHabits.Shelf {
        @Volatile var speech = false
        @Volatile var share = 0f
        var beforeAnswer: () -> Unit = {}
        override fun speechOnly(): Boolean = speech.also { beforeAnswer() }
        override fun ambient() = share
        override fun saveSpeechOnly(on: Boolean) { speech = on }
        override fun saveAmbient(share: Float) { this.share = share }
    }

    /** 刚被拉起来的进程：总线是关和 0。 */
    private class Bus(var fails: Int = 0) : MicHabits.Bus {
        @Volatile var speech = false
        @Volatile var share = 0f
        val installed = mutableListOf<String>()
        override fun speechOnly(on: Boolean) { speech = on }
        override fun ambient(share: Float) { this.share = share }
        override fun loadDetector(model: File) {
            if (fails-- > 0) error("读不出来")
            installed += model.name
        }
    }

    @Test fun whatWasSetIsStillThereAfterTheAppWasKilled() {
        val shelf = Shelf()
        val first = Bus()
        MicHabits(first).apply { setSpeechOnly(shelf, true); setAmbient(shelf, .12f) }
        assertTrue("拨了马上生效", first.speech)
        assertEquals(.12f, first.share, 0f)

        val next = Bus()
        MicHabits(next).restore(shelf)
        assertTrue(next.speech)
        assertEquals(.12f, next.share, 0f)
    }

    @Test fun nothingSavedMeansOffExactlyAsBefore() {
        val bus = Bus()
        val habits = MicHabits(bus)
        habits.restore(Shelf())
        assertFalse(bus.speech)
        assertEquals(0f, bus.share, 0f)
        assertNull(habits.arm(Shelf()) { error("没开就不该去找模型") })
    }

    @Test fun aBrokenNumberNeverReachesTheBus() {
        val bus = Bus()
        val shelf = Shelf()
        for ((saved, heard) in listOf(Float.NaN to 0f, Float.POSITIVE_INFINITY to 0f, -1f to 0f, 9f to MicHabits.AMBIENT_MOST)) {
            shelf.share = saved
            MicHabits(bus).restore(shelf)
            assertEquals("$saved", heard, bus.share, 0f)
        }
        MicHabits(bus).setAmbient(shelf, 3f)
        assertEquals("存进去的也是夹过的", MicHabits.AMBIENT_MOST, shelf.share, 0f)
    }

    @Test fun theDetectorIsInstalledOncePerFileAndRetriedAfterAFailure() {
        val model = folder.newFile("vad.bin").apply { writeText("one") }
        val shelf = Shelf().apply { speech = true }
        val bus = Bus(fails = 1)
        val habits = MicHabits(bus)
        assertNull("还没下载：总线自己按音量判断", habits.arm(shelf) { null })
        assertNotNull("没装上要说得出原因", habits.arm(shelf) { model })
        repeat(3) { assertNull(habits.arm(shelf) { model }) }
        assertEquals("每次开始变声都会来一趟，只装一次", listOf("vad.bin"), bus.installed)
        model.writeText("another one")
        habits.arm(shelf) { model }
        assertEquals("换了文件才重新装", 2, bus.installed.size)
    }

    /** 开始变声的线程正读着旧的「开」，用户这时拨到关：最后听到的必须是关。 */
    @Test fun aTapDuringTheStartAlwaysWins() {
        val shelf = Shelf().apply { speech = true }
        val bus = Bus()
        val habits = MicHabits(bus)
        val reading = CountDownLatch(1)
        shelf.beforeAnswer = {
            shelf.beforeAnswer = {}
            reading.countDown()
            Thread.sleep(80)
        }
        val start = thread { habits.restore(shelf) }
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        habits.setSpeechOnly(shelf, false)
        start.join(5_000)
        assertFalse(shelf.speech || bus.speech)
    }
}
