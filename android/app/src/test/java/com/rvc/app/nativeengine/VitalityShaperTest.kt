/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.AdaptiveVocalTracker
import com.rvc.app.audio.PitchRangeMapper
import com.rvc.app.audio.Prosody
import com.rvc.app.audio.VitalityPlan
import com.rvc.app.nativeengine.HotPathSignals.assertSameBits
import com.rvc.app.nativeengine.NativeEngineConfig.Tier
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-217：活力逐帧加到音高上，四个档位都走一遍真实的滑窗。 */
class VitalityShaperTest {
    private val t = NativeRvcEngine.T
    private val shift = 12f
    private val role = PitchRangeMapper.Config(85f, 103f, 125f, 206f)
    private fun plan(strength: Int, range: PitchRangeMapper.Config? = null) = VitalityPlan.of(strength, shift, 103f, range)
    private fun up(hz: Float, st: Double) = (hz * 2.0.pow(st / 12)).toFloat()
    private fun st(hz: Float) = VitalityPlan.semitones(hz)

    /** 平常说话：两秒半一个来回，上下各 3.25 个半音。 */
    private fun talk(n: Int): Float = up(103f, 3.25 * sin(2 * PI * n / 250))

    /** 说快了：几处猛跳、滑音和停顿。 */
    private fun lively(n: Int): Float = when (n % 97) {
        in 0..9, in 60..62 -> 0f
        in 30..44 -> up(103f, 6.0 - (n % 97 - 30) * 0.9)
        in 70..80 -> 205f
        else -> up(103f, 4.0 * sin(n / 7.0))
    }

    /** 一条连着的声音按 [tier] 切块送进去；[heard] 按绝对帧号收下播出来的。 */
    private inner class Line(val tier: Tier, val range: PitchRangeMapper.Config? = null, val driver: AdaptiveFrameDriver? = null) {
        val shaper = VitalityShaper()
        val heard = HashMap<Int, Float>()
        val base = HashMap<Int, Float>()
        var owner: Any = "A"
        var epoch = 1L
        var last = FloatArray(0)
        var tail = 0f
        var energy: (Int) -> Float = { 0.01f }

        /** 原来那条路：C2，或者 D1 的防破音。 */
        fun old(f0: FloatArray): FloatArray = f0.copyOf().also { if (range != null) PitchRangeMapper.apply(it, t, range, shift) else driver?.applyPitch(it) }

        fun play(k: Int, plan: VitalityPlan?, contour: (Int) -> Float, seq: Long = k.toLong(), solid: (Int) -> Boolean = { true }): FloatArray {
            val f0 = FloatArray(t) { contour(k * tier.block + it) }
            val before = old(f0)
            for (i in 0 until t) shaper.trust[i] = if (f0[i] > 0f && solid(k * tier.block + i)) 1f else 0f
            shaper.shape(f0, seq, tier.block, tier.emittedStart, shift, plan, range, driver, owner, epoch, tail, FloatArray(t) { energy(k * tier.block + it) })
            for (i in tier.emittedStart until tier.emittedStart + tier.block) {
                heard[k * tier.block + i] = f0[i]
                base[k * tier.block + i] = before[i]
            }
            last = f0
            return before
        }

        /** 播出来的每一帧抬了多少；清音是 null。 */
        fun lifts(): List<Double?> = heard.keys.sorted().map { n -> heard.getValue(n).let { if (it > 0f) st(it) - st(base.getValue(n)) else null } }
    }

    private fun shouting(tier: Tier): AdaptiveFrameDriver {
        val d = AdaptiveFrameDriver(t, AdaptiveVocalTracker(AdaptiveVocalTracker.Config(targetCenterHz = 180f)))
        val sure = FloatArray(t) { 1f }
        val loud = FloatArray(t) { 0.01f }
        fun step(k: Int, hz: Float) = d.step(k.toLong(), tier.block, tier.emittedStart, tier.block, FloatArray(t) { hz }, sure, loud, 0f, 0.4f, 0.33f, 1f)
        repeat(80) { step(it, 150f) }
        repeat(5) { step(80 + it, 700f) }
        assertTrue("前提：D1 真的在压高音", d.pitchCorr.any { it < 0f })
        return d
    }

    @Test fun offIsBitForBitTheOldPathInEveryTier() {
        for (tier in Tier.entries) for (line in listOf(Line(tier), Line(tier, role), Line(tier, driver = shouting(tier)), Line(tier, role, shouting(tier)))) {
            for (k in 0 until 8) {
                val before = line.play(k, null, ::lively)
                assertSameBits("$tier 第 $k 块", before, line.last)
                assertFalse(line.shaper.settling)
            }
        }
    }

    @Test fun ordinarySpeechOpensUpExactlyAsPlannedInEveryTier() {
        for (tier in Tier.entries) for (range in listOf(null, role)) for (strength in listOf(50, 80, 100)) {
            val line = Line(tier, range)
            val p = plan(strength, range)!!
            for (k in 0 until 12) line.play(k, p, ::talk)
            val frames = line.heard.keys.sorted().drop(20)
            for (n in frames) assertEquals("$tier $strength% 第 $n 帧", p.fold(p.stretch(talk(n))), st(line.heard.getValue(n)) + shift, 0.02)
            assertEquals("播出的帧一帧不漏", 12 * tier.block, line.heard.size)
            assertEquals(0L, line.shaper.bypassed)
        }
    }

    /** T-236：句尾抬起来，别处不动；不知道说话人多高也算得了。抬法和活力一样平滑，关掉以后回到原样。 */
    @Test fun theLastWordRisesAndTheRestStays() {
        // 每 200 帧一句：前 150 帧一样响，再用 30 帧落下 24 dB，停 20 帧。
        fun sung(n: Int) = n % 200 < 180
        fun db(n: Int) = (n % 200).let { if (it < 150) -20.0 else if (it < 180) -20.0 - (it - 150) * 0.8 else -75.0 }
        for (tier in Tier.entries) for (range in listOf(null, role)) for (tail in listOf(2.5f, -1.5f)) {
            val line = Line(tier, range)
            line.tail = tail
            line.energy = { n -> 10.0.pow(db(n) / 10).toFloat() }
            for (k in 0 until 40) line.play(k, null, { if (sung(it)) 103f else 0f })
            val frames = line.heard.keys.sorted()
            val lifts = line.lifts()
            for ((i, n) in frames.withIndex()) {
                val now = lifts[i] ?: continue
                if (n % 200 < 150) assertEquals("$tier 句子中间第 $n 帧", 0.0, now, 0.01)
                assertTrue("$tier 第 $n 帧抬了 $now", if (tail > 0) now in -0.01..tail + 0.01 else now in tail - 0.01..0.01)
                if (i > 0 && lifts[i - 1] != null) assertTrue("$tier 第 $n 帧跳了", abs(now - lifts[i - 1]!!) <= VitalityShaper.MAX_STEP + 2e-3)
            }
            val best = lifts.filterNotNull().let { if (tail > 0) it.max() else it.min() }
            assertEquals("$tier 收尾最多到多少", tail.toDouble(), best, abs(tail) * 0.1)
            line.tail = 0f
            for (k in 40 until 50) line.play(k, null, { if (sung(it)) 103f else 0f })
            assertFalse(line.shaper.settling)
            assertSameBits("$tier 关掉以后", line.play(50, null, { if (sung(it)) 103f else 0f }), line.last)
        }
    }

    /** 和活力一起开：过的是同一次软膝，不会从音域里冒出去。 */
    @Test fun aTailStaysInsideTheVoice() {
        val line = Line(Tier.STANDARD, role)
        line.tail = 2.5f
        line.energy = { n -> 10.0.pow(-2.0 - (n % 100) * 0.03).toFloat() }
        val p = VitalityPlan.of(100, shift, 103f, role, Prosody(rangeScale = 2f))!!
        for (k in 0 until 20) line.play(k, p, { up(103f, 6 * sin(it / 25.0)) })
        for ((n, hz) in line.heard) assertTrue("第 $n 帧", abs(st(hz) - st(103f)) <= 7.0 + VitalityShaper.MAX_STEP)
        assertTrue(line.shaper.gathered > 0)
    }

    @Test fun aFlatVoiceStaysFlat() {
        for (tier in Tier.entries) {
            val line = Line(tier, role)
            for (k in 0 until 6) line.play(k, plan(100, role), { 103f })
            for ((n, hz) in line.heard) assertEquals("$tier 第 $n 帧，差不到一音分", 0.0, st(hz) - st(103f), 0.01)
        }
    }

    /** 每块换一次档，再加上猛跳和停顿：差值每帧最多动半个半音，块和块之间也一样。 */
    @Test fun aHundredSwitchesNeverMakeAStep() {
        val plans = listOf(plan(80), null, plan(50), plan(100), null, plan(23))
        for (tier in Tier.entries) for (range in listOf(null, role)) {
            val line = Line(tier, range)
            for (k in 0 until 100) line.play(k, plans[k % plans.size], ::lively)
            var last: Double? = null
            for ((i, now) in line.lifts().withIndex()) {
                if (now != null) assertTrue("$tier 第 $i 帧：$last → $now", abs(now - (last ?: 0.0)) <= VitalityShaper.MAX_STEP + 2e-3)
                last = now
            }
            // 静下来以后和从没开过一样。
            for (k in 100 until 110) line.play(k, null, ::lively)
            assertFalse(line.shaper.settling)
            assertSameBits("$tier", line.play(110, null, ::lively), line.last)
        }
    }

    @Test fun whatWasPlayedIsTheContextOfTheNextBlock() {
        for (tier in Tier.entries) {
            val line = Line(tier, role)
            for (k in 0 until 10) {
                // 拖滑杆也不改已经播出去的。
                line.play(k, plan(30 + k * 7, role), ::lively)
                val from = (tier.emittedStart - tier.block * k).coerceAtLeast(0)
                for (i in from until tier.emittedStart) line.heard[k * tier.block + i]?.let {
                    assertEquals("$tier 第 $k 块第 $i 帧", it.toBits(), line.last[i].toBits())
                }
            }
        }
    }

    @Test fun silenceAndBrokenNumbersComeOutAsSilence() {
        val bad = mapOf(150 to Float.NaN, 151 to Float.POSITIVE_INFINITY, 152 to -40f, 153 to 5_000f, 154 to Float.NEGATIVE_INFINITY, 170 to 0f)
        val line = Line(Tier.STANDARD, role)
        for (k in 0 until 8) line.play(k, plan(100, role), { bad[it] ?: up(103f, 5.0) })
        for (n in bad.keys) assertEquals("第 $n 帧", 0f, line.heard.getValue(n), 0f)
        assertTrue(line.heard.values.all { it.isFinite() && it >= 0f })
        val alone = line.heard.keys.sorted().first { it > 170 }
        assertTrue("清音之后从零开始", abs(st(line.heard.getValue(alone)) - st(line.base.getValue(alone))) <= 0.5)
        // 单独一帧浊音夹在清音中间，也不会冲出去。
        val lonely = Line(Tier.STANDARD)
        for (k in 0 until 4) lonely.play(k, plan(100), { if (it % 10 == 0) 180f else 0f })
        assertTrue(lonely.lifts().filterNotNull().all { abs(it) <= 0.5 + 1e-3 })
    }

    @Test fun unsureFramesKeepTheirPitchButLoseTheLift() {
        val line = Line(Tier.STANDARD)
        for (k in 0 until 10) line.play(k, plan(100), { up(103f, 4.0) }, solid = { it !in 200..240 })
        val lifted = 0.6 * 4.0 - (6.4 - (5 + 2 * kotlin.math.tanh(0.7)))
        assertEquals("说得清楚时抬满", lifted, st(line.heard.getValue(199)) - st(line.base.getValue(199)), 0.02)
        for (n in 210..240) assertEquals("第 $n 帧回到原来的音高", line.base.getValue(n).toBits(), line.heard.getValue(n).toBits())
        assertTrue("不是一下子掉下去", st(line.heard.getValue(201)) - st(line.base.getValue(201)) > 0.5)
        assertEquals("说清楚了再抬回来", lifted, st(line.heard.getValue(260)) - st(line.base.getValue(260)), 0.02)
    }

    @Test fun aGapAnotherVoiceOrAnotherPitchCoreStartsOver() {
        fun after(change: Line.() -> Long): Line {
            val line = Line(Tier.STANDARD)
            for (k in 0 until 5) line.play(k, plan(100), { up(103f, 4.0) })
            assertTrue("前提：已经抬起来了", st(line.last[60]) - st(up(103f, 4.0)) > 1.5)
            line.play(5, plan(100), { up(103f, 4.0) }, seq = line.change())
            return line
        }
        for ((what, line) in mapOf(
            "停顿" to after { 7L },
            "换音色" to after { owner = "B"; 5L },
            "换音高核" to after { epoch++; 5L },
        )) {
            for (i in 0 until Tier.STANDARD.emittedStart) assertEquals("$what：上文不带旧差值", up(103f, 4.0).toBits(), line.last[i].toBits())
            assertTrue("$what：从零抬起", abs(st(line.last[Tier.STANDARD.emittedStart]) - st(up(103f, 4.0))) <= 0.5 + 1e-3)
        }
        val same = after { 5L }
        assertTrue("对照：连着的就接着抬", st(same.last[Tier.STANDARD.emittedStart]) - st(up(103f, 4.0)) > 1.5)
    }

    @Test fun onlyPlayedFramesAreCounted() {
        val line = Line(Tier.LONG_CONTEXT)
        for (k in 0 until 10) line.play(k, plan(100), { up(103f, 6.0) })
        assertEquals("每帧只算一次", 10L * Tier.LONG_CONTEXT.block, line.shaper.gathered)
        val told = line.shaper.describe(
            RoleVoice(LiveVoiceParams(12f, 0.3f, 1f, 0.33f, vitality = 100), null, null, 1L, 103f, plan(100)),
        )
        assertEquals("100%（起伏 ×1.60 · 中心 103 Hz） · 收拢 400 帧 · 旁路 0 帧", told)
        assertEquals("关", VitalityShaper().describe(null))
        assertTrue(VitalityShaper().describe(RoleVoice(LiveVoiceParams(12f, 0.3f, 1f, 0.33f, vitality = 50), null, null, 1L)).contains("没有声纹"))
    }

    @Test fun itAllocatesNothing() {
        val shaper = VitalityShaper()
        val source = FloatArray(t) { lively(it) }
        val f0 = FloatArray(t)
        val p = plan(80, role)
        val track = F0Track()
        val peaks = FloatArray(512) { 0.8f }
        val all = FloatArray(t + 1) { lively(it) }
        fun turn(k: Int) {
            track.fill(all, peaks, 101, 0.03f, k / 50 % 2)
            System.arraycopy(source, 0, f0, 0, t)
            FormantVoicing.targets(f0, track.hz, null, null, null, track.peak, track.threshold, 0, t, shaper.trust)
            shaper.shape(f0, k.toLong(), 30, 65, shift, if (k % 40 < 30) p else null, role, null, "A", track.epoch)
        }
        repeat(30) { HotPathSignals.allocatedBytes() }
        repeat(400) { turn(it) }
        val before = HotPathSignals.allocatedBytes()
        val started = System.nanoTime()
        repeat(400) { turn(400 + it) }
        val us = (System.nanoTime() - started) / 400 / 1e3
        val perBlock = (HotPathSignals.allocatedBytes() - before) / 400
        HostNativeBuild.note(String.format(java.util.Locale.US, "[T-217] 语调活力每块 %.0f 微秒、分配 %d 字节（CI 主机 JVM，不代表手机）", us, perBlock))
        assertTrue("每块分配 $perBlock 字节", perBlock < 16)
    }
}
