/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.AcousticTuning
import com.rvc.app.audio.AdaptiveVocalTracker
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 声学 D1：按帧驱动 AdaptiveVocalTracker（置信度 + 帧能量 → 软拐点 / 检索比例 / 保护权重），默认关。 */
class AdaptiveFrameDriverTest {

    private val t = NativeRvcEngine.T
    private val block = 30
    private val emittedStart = t - NativeRvcEngine.XF_FR - block

    private fun driver(center: Float = 180f) = AdaptiveFrameDriver(t, AdaptiveVocalTracker(AdaptiveVocalTracker.Config(targetCenterHz = center)))
    private val energy = FloatArray(t) { 0.01f }
    private val confident = FloatArray(t) { 1f }

    @Test
    fun confidencePeaksComeFromTheSalienceRows() {
        val sal = FloatArray(3 * 360)
        sal[100] = 0.4f; sal[360 + 5] = 0.95f; sal[720 + 300] = 1.7f
        val out = FloatArray(8)
        assertEquals(3, F0Confidence.peaks(sal, 3, 360, out))
        assertEquals(0.4f, out[0], 0f)
        assertEquals(0.95f, out[1], 0f)
        assertEquals("夹到 1", 1f, out[2], 0f)
    }

    @Test
    fun steadySpeechKeepsUserParametersAndUnvoicedFramesSoftenIndexAndStrengthenProtect() {
        val d = driver()
        val f0 = FloatArray(t) { if (it in 80..89) 0f else 150f }
        repeat(20) { d.step(it.toLong(), block, emittedStart, block, f0, confident, energy, 0f, 0.4f, 0.33f, 1f) }
        assertEquals("饱满浊音（清音段过后 15 帧）：检索比例回到用户值", 1f, d.indexScale[emittedStart + 14], 0.05f)
        assertEquals("正常音域：零修正", 0f, d.pitchCorr[emittedStart + 14], 1e-3f)
        assertTrue("清音段检索降下来：${d.indexScale[88]}", d.indexScale[88] < 0.6f)
        assertTrue("清音段保护更强（protect 更小）：${d.protect[88]}", d.protect[88] < 0.2f)
        assertEquals("用户 rmsMix = 1 直通时保持 1", 1f, d.blockRmsMix, 1e-4f)
    }

    @Test
    fun screamsGetASoftKneeAndTheCorrectionIsAppliedToF0() {
        val d = driver(center = 180f)
        val normal = FloatArray(t) { 150f }
        repeat(80) { d.step(it.toLong(), block, emittedStart, block, normal, confident, energy, 0f, 0.4f, 0.33f, 1f) }
        val scream = FloatArray(t) { 700f }
        repeat(5) { d.step(80L + it, block, emittedStart, block, scream, confident, energy, 0f, 0.4f, 0.33f, 1f) }
        assertTrue("冲出舒适上限：修正为负 ${d.pitchCorr[emittedStart + block - 1]}", d.pitchCorr[emittedStart + block - 1] < -1f)
        val f0 = scream.copyOf()
        d.applyPitch(f0)
        assertTrue("软拐点把 700Hz 往下收：${f0[emittedStart + block - 1]}", f0[emittedStart + block - 1] < 650f)
        assertTrue(d.kneeFrames > 0)
    }

    @Test
    fun emittedOutputsAreCarriedIntoContextAndLookaheadHoldsTheLastFrame() {
        val d = driver()
        val f0 = FloatArray(t) { 150f }
        d.step(1L, block, emittedStart, block, f0, confident, energy, 0f, 0.4f, 0.33f, 1f)
        val emitted = d.indexScale.copyOfRange(emittedStart, emittedStart + block)
        for (i in emittedStart + block until t) assertEquals("前视沿用最后一帧", d.indexScale[emittedStart + block - 1], d.indexScale[i], 0f)
        d.step(2L, block, emittedStart, block, f0, confident, energy, 0f, 0.4f, 0.33f, 1f)
        for (i in 0 until block) assertEquals("上一块播出帧左移成上下文", emitted[i], d.indexScale[emittedStart - block + i], 0f)
        d.step(9L, block, emittedStart, block, f0, confident, energy, 0f, 0.4f, 0.33f, 1f)
        assertEquals("块序号断开：上下文回到中性", 1f, d.indexScale[0], 0f)
    }

    @Test
    fun weightsCombineVoicingEnergyAndTheUsersOffSwitch() {
        val d = driver()
        val f0 = FloatArray(t) { if (it % 2 == 0) 150f else 0f }
        repeat(3) { d.step(it.toLong(), block, emittedStart, block, f0, confident, energy, 0f, 0.4f, 0.33f, 1f) }
        val voiced = 66
        val unvoiced = 67
        val unvoicedLow = 69
        assertTrue(f0[voiced] > 0f && f0[unvoiced] == 0f && f0[unvoicedLow] == 0f)
        val low = BooleanArray(t) { it == unvoicedLow }
        val w = FloatArray(t)
        d.weights(f0, low, userProtectOff = false, out = w)
        assertEquals("浊音 = 检索比例", d.indexScale[voiced], w[voiced], 1e-6f)
        assertEquals("清音且低能量 = 0", 0f, w[unvoicedLow], 0f)
        assertEquals("清音 = 动态 protect × 检索比例", d.protect[unvoiced] * d.indexScale[unvoiced], w[unvoiced], 1e-6f)
        d.weights(f0, low, userProtectOff = true, out = w)
        assertEquals("用户关闭保护：只按检索比例", d.indexScale[unvoicedLow], w[unvoicedLow], 1e-6f)
    }

    @Test
    fun engineWiringIsOffByDefaultAndUntouchedWhenOff() {
        assertFalse(AcousticTuning.EngineSwitches().tracker)
        val engine = File("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        // T-107 A1：冷启动按统一中心口径建驱动。
        assertTrue("关闭时不建追踪器", engine.contains("if (acoustic.tracker) AdaptiveFrameDriver.forRole(T, centerHz, snapshotKey, driverCounters) else null"))
        val feature = engine.substringAfter("fun submitHop(").substringAfter("featExec.execute {").substringBefore("synExec.execute {")
        assertTrue("开启时保留原特征", feature.contains("params.protect < 0.5f || driver != null"))
        val step = feature.indexOf("driver.step(")
        assertTrue("追踪器看的是 F0 后处理之后、C2 映射之前的音高", step > feature.indexOf("f0Refiner.refine(") &&
            step < feature.indexOf("PitchRangeMapper.apply(f0, T, rangeConfig, params.pitchShift)"))
        assertTrue("C2 已锁舒适区时不叠加软拐点", feature.contains("if (driver != null && rangeConfig == null) driver.applyPitch(f0)"))
        assertTrue(feature.contains("driver.weights(f0, if (frameWeighting) frameLowEnergy else null, params.protect >= 0.5f, frameProtectWeight)"))
        assertTrue("关闭时用户 rmsMix 原样", feature.contains("val rmsMixEff = driver?.blockRmsMix ?: params.rmsMix"))
        // T-107 A3：needConfidence = tracker || formantShift。
        assertTrue(engine.contains("val needPeaks = acoustic.tracker || formantShift || lively\n") && engine.contains("confidence = needPeaks)"))
        assertTrue(File("src/main/java/com/rvc/app/GlassSettingsScreen.kt").readText().contains("AcousticTuning.KEY_TRACKER, on"))
    }

    /** T-218：中途换了音高模型，两边的置信度不是同一把尺子：从头学，结果和一台刚开的一样。 */
    @Test fun aNewPitchModelStartsTheTrackerOver() {
        fun driver() = AdaptiveFrameDriver.forRole(100, 200f, "role", AdaptiveFrameDriver.Counters())
        fun feed(d: AdaptiveFrameDriver, seq: Long, epoch: Long) =
            d.step(seq, 30, 65, 30, FloatArray(100) { 700f }, FloatArray(100) { 0.9f }, FloatArray(100) { 0.1f }, 0f, 0.7f, 0.33f, 1f, epoch)
        // 先高声说 6 秒，追踪器已经认定这人就这么高、不再压。
        fun warmed() = driver().also { d -> for (seq in 1L..20L) feed(d, seq, epoch = 1L) }
        val same = warmed().also { feed(it, 21L, epoch = 1L) }
        val swapped = warmed().also { feed(it, 21L, epoch = 2L) }
        val fresh = driver().also { feed(it, 21L, epoch = 2L) }
        assertArrayEquals(fresh.pitchCorr, swapped.pitchCorr, 0f)
        assertArrayEquals(fresh.indexScale, swapped.indexScale, 0f)
        assertTrue("没换核的照常接着算", (65 until 95).any { kotlin.math.abs(same.pitchCorr[it] - swapped.pitchCorr[it]) > 0.5f })
    }
}
