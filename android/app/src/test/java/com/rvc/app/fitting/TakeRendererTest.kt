/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.fitting

import com.rvc.app.OfflineRenderPlan
import com.rvc.app.nativeengine.HotPathSignals
import com.rvc.app.nativeengine.LongHubertWindow
import com.rvc.app.nativeengine.NativeEngineConfig.Tier
import com.rvc.app.nativeengine.NativeRvcEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-135：一台引擎一直开着，换一段、换一套、中途叫停，每次出来的都和新开的引擎一样，而且逐点对齐。 */
class TakeRendererTest {
    /** 晚 [latency] 个样本原样吐出，再混进一点窗口最远端的声音：上一次的历史没清干净就听得出来。 */
    private class Echo(override val hop: Int, override val latency: Int, override val history: Int) : BlockEngine {
        private var line = FloatArray(history + latency + hop)
        private val waiting = ArrayDeque<FloatArray>()
        var most = 0
        var fed = 0

        override fun submit(block: FloatArray): Boolean {
            line = line.copyOfRange(hop, line.size) + block
            val start = line.size - hop
            waiting.addLast(FloatArray(hop) { line[start + it - latency] + line[start + it - (history - hop)] / 4 })
            most = maxOf(most, waiting.size)
            fed++
            return true
        }

        override fun poll(waitMs: Long): FloatArray? = waiting.removeFirstOrNull()

        val idle: Boolean get() = waiting.isEmpty()
    }

    private fun engine(tier: Tier) = Echo(
        tier.blockSamples,
        OfflineRenderPlan.latencySamples(NativeRvcEngine.WIN48, NativeRvcEngine.T, NativeRvcEngine.XF_FR + tier.ahead, tier.block, NativeRvcEngine.UPP),
        if (tier == Tier.LONG_CONTEXT) LongHubertWindow.SAMPLES else NativeRvcEngine.WIN48,
    )

    private fun Echo.render(take: FloatArray, cancelled: () -> Boolean = { false }, onReady: (Int) -> Unit = {}): FloatArray =
        FloatArray(take.size).also { TakeRenderer.render(this, take, it, cancelled, onReady) }

    @Test fun whatComesOutLinesUpWithWhatWasSaid() {
        for (tier in Tier.entries) for (size in listOf(48_000 * 3, 48_000 * 8 - 1, tier.blockSamples / 2)) {
            val take = HotPathSignals.noise(size, 5)
            val engine = engine(tier)
            val echo = engine.history - engine.hop - engine.latency
            val want = FloatArray(size) { take[it] + if (it >= echo) take[it - echo] / 4 else 0f }
            assertArrayEquals("$tier，$size 个样本", want, engine.render(take), 1e-6f)
        }
    }

    @Test fun nothingOfTheLastTakeLeaksIntoTheNext() {
        for (tier in Tier.entries) {
            val take = HotPathSignals.noise(150_000, 9)
            val fresh = engine(tier).render(take)
            val used = engine(tier)
            used.render(HotPathSignals.noise(200_000, 4))
            var asked = 0
            used.render(HotPathSignals.noise(200_000, 6), cancelled = { ++asked > 9 })
            assertTrue("叫停也等喂进去的都吐出来", used.idle)
            assertArrayEquals("$tier", fresh, used.render(take), 0f)
            assertTrue("同时最多两块，引擎不会丢", used.most <= TakeRenderer.IN_FLIGHT)
        }
    }

    @Test fun progressOnlyGrowsAndEndsAtTheFullLength() {
        val take = HotPathSignals.noise(120_001, 2)
        val seen = ArrayList<Int>()
        val engine = engine(Tier.STANDARD)
        val out = FloatArray(take.size)
        TakeRenderer.render(engine, take, out, { false }) { ready ->
            assertTrue("报到哪儿就写到哪儿", out[ready - 1] != 0f)
            seen += ready
        }
        assertEquals(seen.sorted().distinct(), seen)
        assertEquals(take.size, seen.last())
        assertEquals("第一次就停，什么也不喂", 0, engine(Tier.STANDARD).also { it.render(take, cancelled = { true }) }.fed)
    }

    @Test fun aSilentEngineIsReportedInsteadOfWaitingForever() {
        class Broken(val takes: Boolean) : BlockEngine {
            override val hop = 100
            override val latency = 10
            override val history = 200
            override fun submit(block: FloatArray) = takes
            override fun poll(waitMs: Long): FloatArray? = null
        }
        fun said(engine: BlockEngine) = runCatching { TakeRenderer.render(engine, FloatArray(500), FloatArray(500), { false }) {} }.exceptionOrNull()
        assertEquals(TakeRenderer.REFUSED, (said(Broken(takes = false)) as FittingError).message)
        assertEquals(TakeRenderer.STUCK, (said(Broken(takes = true)) as FittingError).message)
    }
}
