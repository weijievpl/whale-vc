package com.rvc.app

import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审查 E01：去齿音器按 y = x − (1 − g)·band 施加衰减。band 用 2 阶高通时，高通相位使截止频率附近
 * 幅度反而 > 1（Astra 实测 5.5 kHz +1.28 dB）。改为 1 阶高通施加后，|1 − a·H| ≤ 1 对所有频率成立。
 * 这里用与 C++ 相同的系数公式在 JVM 上算频响，锁定这一数学性质；检测侧仍用 2 阶高通。
 */
class DeesserNoBoostTest {
    private val fs = 48_000.0
    private val fc = 6_500.0
    /** 最大衰减 10 dB 时的 a = 1 − g。 */
    private val maxA = 1.0 - Math.pow(10.0, -10.0 / 20.0)

    /** |1 − a·H(e^jw)|，H 为 biquad (b0,b1,b2,a1,a2)。 */
    private fun gain(b: DoubleArray, w: Double, a: Double): Double {
        val c1 = cos(w); val s1 = sin(w); val c2 = cos(2 * w); val s2 = sin(2 * w)
        val nr = b[0] + b[1] * c1 + b[2] * c2; val ni = -(b[1] * s1 + b[2] * s2)
        val dr = 1 + b[3] * c1 + b[4] * c2; val di = -(b[3] * s1 + b[4] * s2)
        val den = dr * dr + di * di
        val hr = (nr * dr + ni * di) / den; val hi = (ni * dr - nr * di) / den
        return hypot(1 - a * hr, -a * hi)
    }

    /** 与 whale_dsp_rack.hpp makeFirstOrderHighpass 相同。 */
    private fun firstOrder(): DoubleArray {
        val k = tan(PI * fc / fs); val norm = 1 / (1 + k)
        return doubleArrayOf(norm, -norm, 0.0, (k - 1) * norm, 0.0)
    }

    /** 与 whale_dsp_rack.hpp makeHighpass（Q = 0.7071）相同。 */
    private fun secondOrder(): DoubleArray {
        val w = 2 * PI * fc / fs; val cs = cos(w); val alpha = sin(w) / (2 * 0.70710678); val a0 = 1 + alpha
        return doubleArrayOf((1 + cs) * 0.5 / a0, -(1 + cs) / a0, (1 + cs) * 0.5 / a0, -2 * cs / a0, (1 - alpha) / a0)
    }

    private fun maxGainDb(b: DoubleArray, a: Double): Double {
        var worst = 0.0
        var f = 20.0
        while (f < fs / 2) {
            worst = maxOf(worst, gain(b, 2 * PI * f / fs, a))
            f *= 1.01
        }
        return 20 * kotlin.math.log10(worst)
    }

    @Test fun firstOrderApplicationNeverBoostsAnyFrequency() {
        for (step in 0..10) {
            val a = maxA * step / 10
            assertTrue("a=$a 时最大增益 ${maxGainDb(firstOrder(), a)} dB", maxGainDb(firstOrder(), a) <= 1e-6)
        }
    }

    @Test fun theOldSecondOrderApplicationDidBoost() {
        // 记录被修掉的问题：2 阶高通直接相减在满衰减时会抬高部分频段约 1 dB 以上。
        assertTrue(maxGainDb(secondOrder(), maxA) > 0.5)
    }

    @Test fun nativeRackUsesTheFirstOrderSplitForApplication() {
        val hpp = File("src/main/cpp/whale_dsp_rack.hpp").let { if (it.exists()) it else File("android/app/src/main/cpp/whale_dsp_rack.hpp") }
            .readText().replace("\r\n", "\n")
        assertTrue(hpp.contains("deesserApplyBand_ = detail::makeFirstOrderHighpass(config_.deesserFrequencyHz, sampleRate_);"))
        assertTrue(hpp.contains("const detail::BiquadCoefficients split = deesserApplyBand_;"))
        assertTrue(hpp.contains("const float applyBand = detail::runBiquad(sample, split, splitState);"))
        assertTrue(hpp.contains("return {norm, -norm, 0.0f, (k - 1.0f) * norm, 0.0f};"))
        assertTrue("检测侧保留 2 阶高通", hpp.contains("const detail::BiquadCoefficients detect = deesserBand_;") &&
            hpp.contains("const float band = detail::runBiquad(sample, detect, detectState);"))
    }
}
