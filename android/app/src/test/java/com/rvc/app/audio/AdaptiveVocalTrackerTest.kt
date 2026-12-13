package com.rvc.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * AdaptiveVocalTracker 纯 JVM 单元测试。
 *
 * 覆盖：正常语调透传、突发高音软限位与释放、清浊音 indexRate/protect
 * 方向（按引擎源码语义：protect 数值越小保护越强）、饱满元音吃满
 * indexRate、rmsMixRate 大声/轻声/参考电平/静音保持、NaN/Inf 与非法
 * 输入防护、总开关关闭透传、滑动中位数慢速跟随、输出上下界钳制、
 * reset 与配置净化。
 *
 * 默认配置口径：帧率 100 Hz（10 ms/帧）、中位数窗口 25 秒、角色中心
 * 180 Hz、舒适上限 = max(180·2^(7/12) ≈ 270 Hz, 移调后中位数·2^(5/12))。
 * 参考 RMS 电平 -24 dBFS ≈ 线性 0.0631。
 */
class AdaptiveVocalTrackerTest {

    private fun feed(
        tracker: AdaptiveVocalTracker,
        frames: Int,
        f0Hz: Float = 150f,
        f0Confidence: Float = 1f,
        vadProbability: Float = 1f,
        inputRms: Float = REF_RMS,
        basePitch: Float = 2f,
        baseIndex: Float = 0.3f,
        baseProtect: Float = 0.33f,
        baseRmsMix: Float = 0.25f,
    ): AdaptiveVocalTracker.Output {
        var out = tracker.process(
            f0Hz, f0Confidence, vadProbability, inputRms,
            basePitch, baseIndex, baseProtect, baseRmsMix,
        )
        repeat(frames - 1) {
            out = tracker.process(
                f0Hz, f0Confidence, vadProbability, inputRms,
                basePitch, baseIndex, baseProtect, baseRmsMix,
            )
        }
        return out
    }

    private fun assertAllFinite(out: AdaptiveVocalTracker.Output) {
        assertTrue(out.pitchShiftSemitones.isFinite())
        assertTrue(out.pitchCorrectionSemitones.isFinite())
        assertTrue(out.indexRate.isFinite())
        assertTrue(out.protect.isFinite())
        assertTrue(out.rmsMixRate.isFinite())
        assertTrue(out.voicedness.isFinite())
        assertTrue(out.comfortCeilingHz.isFinite())
        assertTrue(out.medianF0Hz.isFinite())
    }

    @Test
    fun `normal intonation passes through with zero correction`() {
        val tracker = AdaptiveVocalTracker()
        // 正常语调起伏 130–200 Hz，移调 +2 后最高约 224 Hz，低于舒适上限约 270 Hz。
        var out = feed(tracker, 100, f0Hz = 130f)
        for (f0 in listOf(150f, 180f, 200f, 170f, 140f, 190f)) {
            out = feed(tracker, 50, f0Hz = f0)
            assertEquals(0f, out.pitchCorrectionSemitones, 0.001f)
            assertEquals(2f, out.pitchShiftSemitones, 0.001f)
        }
        // 饱满浊音 + 参考电平：indexRate / protect / rmsMixRate 全部吃满基值。
        assertEquals(0.3f, out.indexRate, 0.001f)
        assertEquals(0.33f, out.protect, 0.001f)
        assertEquals(0.25f, out.rmsMixRate, 0.001f)
        assertAllFinite(out)
    }

    @Test
    fun `sudden scream is soft limited smoothly not hard cut`() {
        val tracker = AdaptiveVocalTracker()
        feed(tracker, 300, f0Hz = 150f)
        // 突发喊叫第一帧：攻击平滑使修正渐入，不逐帧跳变。
        val first = feed(tracker, 1, f0Hz = 600f)
        assertTrue(first.pitchCorrectionSemitones in -3.5f..-1f)
        // 持续喊叫 2 秒后修正充分建立：移调后 673 Hz 冲出上限约 270 Hz，
        // 软拐点把超出部分压缩到约 3.2 半音，修正约 -12.6 半音。
        val settled = feed(tracker, 200, f0Hz = 600f)
        assertTrue(settled.pitchCorrectionSemitones in -14f..-10f)
        assertTrue(settled.pitchShiftSemitones < 2f)
        assertAllFinite(settled)
    }

    @Test
    fun `correction releases after scream ends`() {
        val tracker = AdaptiveVocalTracker()
        feed(tracker, 300, f0Hz = 150f)
        feed(tracker, 200, f0Hz = 600f)
        val released = feed(tracker, 300, f0Hz = 150f)
        assertTrue(released.pitchCorrectionSemitones > -0.5f)
        assertEquals(2f, released.pitchShiftSemitones, 0.5f)
    }

    @Test
    fun `low voice is never corrected upward`() {
        val tracker = AdaptiveVocalTracker()
        val out = feed(tracker, 300, f0Hz = 80f, basePitch = -5f)
        assertEquals(0f, out.pitchCorrectionSemitones, 0.001f)
        assertEquals(-5f, out.pitchShiftSemitones, 0.001f)
    }

    @Test
    fun `unvoiced frames lower indexRate and strengthen protect`() {
        val tracker = AdaptiveVocalTracker()
        feed(tracker, 200, f0Hz = 150f)
        // 清辅音/气声：无有效 F0、置信度与 VAD 皆低。
        val out = feed(tracker, 200, f0Hz = 0f, f0Confidence = 0f, vadProbability = 0.1f)
        // indexRate 柔降至基值 35%：0.3 * 0.35 = 0.105。
        assertEquals(0.105f, out.indexRate, 0.01f)
        // protect 按引擎语义向 0 降低 = 保护增强：0.33 * 0.15 ≈ 0.05。
        assertEquals(0.0495f, out.protect, 0.01f)
        assertTrue(out.protect < 0.33f)
        assertTrue(out.voicedness < 0.05f)
    }

    @Test
    fun `full vowel eats full base indexRate and protect`() {
        val tracker = AdaptiveVocalTracker()
        val out = feed(
            tracker, 200, f0Hz = 180f, f0Confidence = 1f, vadProbability = 1f,
            baseIndex = 0.75f, baseProtect = 0.4f,
        )
        assertEquals(0.75f, out.indexRate, 0.001f)
        assertEquals(0.4f, out.protect, 0.001f)
        assertEquals(1f, out.voicedness, 0.001f)
    }

    @Test
    fun `partial confidence gives partial indexRate`() {
        val tracker = AdaptiveVocalTracker()
        val out = feed(tracker, 300, f0Hz = 150f, f0Confidence = 0.5f, vadProbability = 1f)
        // 浊音度 0.5：indexRate = 0.3 * (0.35 + 0.65 * 0.5) ≈ 0.20。
        assertTrue(out.indexRate in 0.19f..0.22f)
        assertTrue(out.protect in 0.15f..0.23f)
    }

    @Test
    fun `adaptive index and protect never exceed base values`() {
        val tracker = AdaptiveVocalTracker()
        for (conf in listOf(0f, 0.2f, 0.5f, 0.8f, 1f)) {
            val out = feed(tracker, 100, f0Hz = 160f, f0Confidence = conf, vadProbability = conf)
            assertTrue(out.indexRate <= 0.3f + 0.0001f)
            assertTrue(out.protect <= 0.33f + 0.0001f)
            assertTrue(out.indexRate >= 0f)
            assertTrue(out.protect >= 0f)
        }
    }

    @Test
    fun `loud close mic raises rmsMixRate`() {
        val tracker = AdaptiveVocalTracker()
        // RMS 0.5 ≈ -6 dBFS，偏离参考 -24 dBFS 达 18 dB，满幅调节至上限 0.85。
        val out = feed(tracker, 300, inputRms = 0.5f)
        assertTrue(out.rmsMixRate > 0.8f)
        assertTrue(out.rmsMixRate <= 0.85f)
    }

    @Test
    fun `quiet far mic raises rmsMixRate`() {
        val tracker = AdaptiveVocalTracker()
        // RMS 0.002 ≈ -54 dBFS 但 VAD 确认有人声（远麦轻声），同样脱离输入牵引。
        val out = feed(tracker, 300, inputRms = 0.002f)
        assertTrue(out.rmsMixRate > 0.8f)
        assertTrue(out.rmsMixRate <= 0.85f)
    }

    @Test
    fun `reference level keeps base rmsMixRate`() {
        val tracker = AdaptiveVocalTracker()
        val out = feed(tracker, 300, inputRms = REF_RMS)
        assertEquals(0.25f, out.rmsMixRate, 0.001f)
        // 死区内（偏离 3 dB）同样不调节。
        val inDeadZone = feed(tracker, 300, inputRms = REF_RMS * 1.41f)
        assertEquals(0.25f, inDeadZone.rmsMixRate, 0.01f)
    }

    @Test
    fun `silence holds rmsMixRate instead of chasing noise floor`() {
        val tracker = AdaptiveVocalTracker()
        val loud = feed(tracker, 300, inputRms = 0.5f)
        assertTrue(loud.rmsMixRate > 0.8f)
        val silent = feed(
            tracker, 300, f0Hz = 0f, f0Confidence = 0f,
            vadProbability = 0f, inputRms = 0f,
        )
        assertEquals(loud.rmsMixRate, silent.rmsMixRate, 0.0001f)
    }

    @Test
    fun `nan and inf inputs never produce non finite outputs`() {
        val tracker = AdaptiveVocalTracker()
        val out = tracker.process(
            Float.NaN, Float.NaN, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY,
            Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NaN,
        )
        assertAllFinite(out)
        assertTrue(out.indexRate in 0f..1f)
        assertTrue(out.protect in 0f..0.5f)
        assertTrue(out.rmsMixRate in 0f..1f)
        // 持续喂非法输入同样稳定。
        val settled = feed(
            tracker, 200, f0Hz = Float.NaN, f0Confidence = Float.NaN,
            vadProbability = Float.NaN, inputRms = Float.NaN,
        )
        assertAllFinite(settled)
    }

    @Test
    fun `missing confidence and vad signals derive from f0 presence`() {
        val tracker = AdaptiveVocalTracker()
        // 调用方无置信度/VAD 信号时传 NaN：有有效 F0 即视为浊音，吃满基值。
        val out = feed(
            tracker, 200, f0Hz = 150f,
            f0Confidence = Float.NaN, vadProbability = Float.NaN,
        )
        assertEquals(0.3f, out.indexRate, 0.001f)
        assertEquals(1f, out.voicedness, 0.001f)
    }

    @Test
    fun `disabled switch passes base parameters through exactly`() {
        val tracker = AdaptiveVocalTracker(AdaptiveVocalTracker.Config(enabled = false))
        // 即使输入是喊叫级 F0 + 大声近麦，关闭时也 100% 透传。
        val out = feed(
            tracker, 100, f0Hz = 800f, inputRms = 0.9f,
            basePitch = 3.5f, baseIndex = 0.9f, baseProtect = 0.45f, baseRmsMix = 0.7f,
        )
        assertEquals(3.5f, out.pitchShiftSemitones, 0f)
        assertEquals(0f, out.pitchCorrectionSemitones, 0f)
        assertEquals(0.9f, out.indexRate, 0f)
        assertEquals(0.45f, out.protect, 0f)
        assertEquals(0.7f, out.rmsMixRate, 0f)
        // 超出引擎范围的有限值同样原样透传（钳制是引擎侧职责）。
        val outOfRange = tracker.process(150f, 1f, 1f, REF_RMS, 30f, 1.5f, 0.9f, -0.2f)
        assertEquals(30f, outOfRange.pitchShiftSemitones, 0f)
        assertEquals(1.5f, outOfRange.indexRate, 0f)
        assertEquals(0.9f, outOfRange.protect, 0f)
        assertEquals(-0.2f, outOfRange.rmsMixRate, 0f)
    }

    @Test
    fun `disabled switch replaces non finite base with safe defaults`() {
        val tracker = AdaptiveVocalTracker(AdaptiveVocalTracker.Config(enabled = false))
        val out = tracker.process(
            150f, 1f, 1f, REF_RMS,
            Float.NaN, Float.POSITIVE_INFINITY, Float.NaN, Float.NEGATIVE_INFINITY,
        )
        assertAllFinite(out)
        assertEquals(0f, out.pitchShiftSemitones, 0f)
        assertEquals(AdaptiveVocalTracker.DEFAULT_INDEX_RATE, out.indexRate, 0f)
        assertEquals(AdaptiveVocalTracker.DEFAULT_PROTECT, out.protect, 0f)
        assertEquals(AdaptiveVocalTracker.DEFAULT_RMS_MIX_RATE, out.rmsMixRate, 0f)
    }

    @Test
    fun `sliding median follows slowly over the long window`() {
        val tracker = AdaptiveVocalTracker()
        // 以 150 Hz 填满 25 秒窗口（2500 帧），中位数与上限稳定。
        val before = feed(tracker, 2500, f0Hz = 150f, basePitch = 0f)
        assertEquals(150f, before.medianF0Hz, 1f)
        val ceilingBefore = before.comfortCeilingHz
        // 音域骤升到 300 Hz 持续 1 秒：中位数仍被旧窗口主导，上限几乎不动。
        val oneSecondLater = feed(tracker, 100, f0Hz = 300f, basePitch = 0f)
        assertEquals(150f, oneSecondLater.medianF0Hz, 1f)
        assertTrue(abs(oneSecondLater.comfortCeilingHz - ceilingBefore) < ceilingBefore * 0.05f)
        // 持续 300 Hz 直至旧样本全部滑出窗口：中位数与上限才跟随到位。
        val settled = feed(tracker, 2600, f0Hz = 300f, basePitch = 0f)
        assertEquals(300f, settled.medianF0Hz, 1f)
        // 动态上限 = 300 * 2^(5/12) ≈ 400 Hz，高于角色固定上限约 270 Hz。
        assertTrue(settled.comfortCeilingHz > 380f)
    }

    @Test
    fun `low confidence bursts do not pollute median`() {
        val tracker = AdaptiveVocalTracker()
        feed(tracker, 300, f0Hz = 150f)
        // 笑声/气声伪高 F0：置信度低，不进入中位数窗口。
        val out = feed(tracker, 500, f0Hz = 800f, f0Confidence = 0.1f, vadProbability = 0.9f)
        assertEquals(150f, out.medianF0Hz, 1f)
    }

    @Test
    fun `extreme inputs are clamped to safe bounds`() {
        val tracker = AdaptiveVocalTracker()
        val out = feed(
            tracker, 200, f0Hz = 1000f, f0Confidence = 5f, vadProbability = -2f,
            inputRms = 100f, basePitch = 24f, baseIndex = 5f,
            baseProtect = 5f, baseRmsMix = -3f,
        )
        assertAllFinite(out)
        assertTrue(out.pitchShiftSemitones in -24f..24f)
        assertTrue(out.pitchCorrectionSemitones in -24f..0f)
        assertTrue(out.indexRate in 0f..1f)
        assertTrue(out.protect in 0f..0.5f)
        assertTrue(out.rmsMixRate in 0f..1f)
        assertTrue(out.voicedness in 0f..1f)
    }

    @Test
    fun `reset clears median and smoothing state`() {
        val tracker = AdaptiveVocalTracker()
        feed(tracker, 300, f0Hz = 150f)
        feed(tracker, 200, f0Hz = 600f)
        tracker.reset()
        val out = feed(tracker, 1, f0Hz = 150f)
        assertEquals(0f, out.pitchCorrectionSemitones, 0.001f)
        assertEquals(0f, out.medianF0Hz, 0f)
    }

    @Test
    fun `invalid config values are sanitized`() {
        val tracker = AdaptiveVocalTracker(
            AdaptiveVocalTracker.Config(
                frameRateHz = Float.NaN,
                medianWindowSeconds = 100f,
                targetCenterHz = 9999f,
                softKneeSemitones = -5f,
            ),
        )
        val out = feed(tracker, 10, f0Hz = 150f)
        assertAllFinite(out)
        // targetCenterHz 钳制到 500，上限 = 500 * 2^(7/12) ≈ 750 Hz。
        assertTrue(out.comfortCeilingHz in 740f..760f)
    }

    private companion object {
        /** -24 dBFS 参考电平的线性 RMS：10^(-24/20) ≈ 0.0631。 */
        const val REF_RMS = 0.0631f
    }
}
