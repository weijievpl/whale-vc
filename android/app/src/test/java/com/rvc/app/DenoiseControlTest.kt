/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-130：降噪档位的管家。存下选择、下一次模型、马上生效，失败时如实说。 */
class DenoiseControlTest {
    private class Fake(var ready: Boolean = false, val fetches: Boolean = true) : DenoiseControl.Work {
        @Volatile var level = DenoiseLevel.AI
        var tail = true
        val applied = CopyOnWriteArrayList<Pair<DenoiseLevel, Boolean>>()
        val downloads = AtomicInteger()
        var during: () -> Unit = {}

        override fun level() = level
        override fun saveLevel(level: DenoiseLevel) { this.level = level }
        override fun tailGate() = tail
        override fun saveTailGate(on: Boolean) { tail = on }
        var speech = false
        var share = 0f
        val armed = AtomicInteger()
        override fun speechOnly() = speech
        override fun saveSpeechOnly(on: Boolean) { speech = on }
        override fun ambient() = share
        override fun saveAmbient(share: Float) { this.share = MicHabits.within(share) }
        override fun armSpeechDetector() { armed.incrementAndGet() }
        override fun modelReady() = ready
        override fun download(onProgress: (Long, Long?) -> Unit): Boolean {
            downloads.incrementAndGet()
            onProgress(100, null)
            onProgress(100, 400)
            during()
            ready = fetches
            return fetches
        }
        override fun activate(retry: Boolean) { applied += level to retry }
    }

    private fun control(work: Fake, background: CoroutineContext = EmptyCoroutineContext) =
        DenoiseControl(CoroutineScope(Dispatchers.Unconfined), work, background)

    @Test fun itStartsFromWhatIsSavedAndLooksForTheModel() {
        val work = Fake(ready = true).apply { level = DenoiseLevel.LIGHT; tail = false }
        assertEquals(DenoiseState(DenoiseLevel.LIGHT, tailGate = false, model = DenoiseModel.READY), control(work).state.value)
        assertEquals(DenoiseModel.MISSING, control(Fake()).state.value.model)
        assertTrue("只是看一眼，不改正在跑的声音", work.applied.isEmpty())
        assertEquals("不会自己偷偷下载", 0, work.downloads.get())
    }

    @Test fun choosingALevelIsSavedAndTakesEffectAtOnce() {
        val work = Fake(ready = true)
        val control = control(work)
        control.choose(DenoiseLevel.OFF)
        assertEquals(DenoiseLevel.OFF, work.level)
        assertEquals(DenoiseLevel.OFF, control.state.value.level)
        control.choose(DenoiseLevel.AI)
        control.choose(DenoiseLevel.AI)
        assertEquals("再点一次 AI 就是重试", listOf(DenoiseLevel.OFF to true, DenoiseLevel.AI to true, DenoiseLevel.AI to true), work.applied)
        control.reapply()
        assertEquals("不是用户点的，不重试没跑起来的 AI", DenoiseLevel.AI to false, work.applied.last())
    }

    @Test fun theDownloadShowsProgressAndTheModelIsUsedRightAway() {
        val work = Fake()
        val control = control(work)
        var shown: DenoiseState? = null
        work.during = { shown = control.state.value }
        var failed = false
        control.download { failed = true }
        assertEquals(25, shown?.percent)
        assertEquals(DenoiseModel.READY, control.state.value.model)
        assertNull(control.state.value.percent)
        assertEquals(listOf(DenoiseLevel.AI to true), work.applied)
        assertFalse(failed)
        control.download { failed = true }
        assertEquals("已经有了就不再下", 1, work.downloads.get())
    }

    @Test fun aFailedDownloadIsReportedAndCanBeRepeated() {
        val work = Fake(fetches = false)
        val control = control(work)
        var failures = 0
        control.download { failures++ }
        assertEquals(1, failures)
        assertEquals(DenoiseState(DenoiseLevel.AI, model = DenoiseModel.MISSING), control.state.value)
        assertTrue("没拿到模型，正在跑的不动", work.applied.isEmpty())
        control.download { failures++ }
        assertEquals(2, work.downloads.get())
    }

    @Test fun theCardAndTheOneTapButtonNeverDownloadTwice() = runBlocking<Unit> {
        val work = Fake().apply { during = { Thread.sleep(60) } }
        val control = control(work, Dispatchers.IO)
        val results = listOf(async(Dispatchers.IO) { control.fetch() }, async(Dispatchers.IO) { control.fetch() }).awaitAll()
        assertEquals(listOf(true, true), results)
        assertEquals(1, work.downloads.get())
    }

    @Test fun aLevelChosenDuringTheDownloadDoesNotWaitForIt() = runBlocking<Unit> {
        val work = Fake()
        val control = control(work, Dispatchers.IO)
        var meanwhile = emptyList<Pair<DenoiseLevel, Boolean>>()
        work.during = {
            control.choose(DenoiseLevel.OFF)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (work.applied.isEmpty() && System.nanoTime() < deadline) Thread.sleep(5)
            meanwhile = work.applied.toList()
        }
        assertTrue(control.fetch())
        assertEquals("还在下载时就已经关掉", listOf(DenoiseLevel.OFF to true), meanwhile)
        assertEquals("下完也不会自己开回来", DenoiseLevel.OFF to true, work.applied.last())
    }

    /** T-224：上次开着的，这次打开应用就照样显示开着，模型也在后台装好。 */
    @Test fun speechOnlyAndAmbientComeBackWithTheApp() {
        val work = Fake()
        val first = control(work)
        assertEquals("没开就不去装模型", 0, work.armed.get())
        first.setSpeechOnly(true)
        first.setAmbient(.08f)
        assertEquals(1, work.armed.get())
        val next = control(work)
        assertTrue(next.state.value.speechOnly)
        assertEquals(.08f, next.state.value.ambient, 0f)
        assertEquals("重新打开应用就装好，不等开始变声", 2, work.armed.get())
        next.setSpeechOnly(false)
        assertFalse(work.speech || next.state.value.speechOnly)
        assertEquals("关掉不用装", 2, work.armed.get())
        next.setAmbient(9f)
        assertEquals("显示的就是真正存下的", MicHabits.AMBIENT_MOST, next.state.value.ambient, 0f)
    }

    @Test fun theTailGateSwitchIsSaved() {
        val work = Fake()
        val control = control(work)
        control.setTailGate(false)
        assertFalse(work.tail || control.state.value.tailGate)
    }
}
