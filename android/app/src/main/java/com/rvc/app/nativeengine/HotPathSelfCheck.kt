/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.RvcResampler
import kotlin.math.abs

/**
 * T-122：C++ 内核上岗前的自检（纯 JVM）。每个内核拿一小段固定信号，与 Kotlin 参考实现各算一遍再比：
 * 样本数与 SOLA 位移必须相同，样本误差不得超过 [TOLERANCE]；是否逐位一致写进诊断报告。
 *
 * 只在 [WhaleHotPath.active] 仍为 false 时运行，此时各参考类走的必然是 Kotlin。信号最长 1,100 个样本，
 * 整个自检只做几千次乘加，不会拖慢开启变声。
 */
internal object HotPathSelfCheck {
    /**
     * @param failed 第一个不一致的内核；null = 全部通过
     * @param bitExact 除 dB 斜坡（设计上允许末位差异）外是否逐位一致
     */
    data class Result(val failed: String?, val bitExact: Boolean)

    const val TOLERANCE = 1e-6f

    private const val BLOCK = 160
    private const val FADE = 48
    private const val SEARCH = 32
    private const val OVERLAP = FADE + SEARCH
    private const val RAMP = "dB 平滑增益"

    fun run(): Result {
        val errors = listOf(
            "三次插值重采样" to resample(cubic = true),
            "线性插值重采样" to resample(cubic = false),
            "SOLA 拼接" to sola(),
            "固定淡化" to fixedFade(),
            "音量包络" to envelope(),
            RAMP to decibelRamp(),
        )
        val failed = errors.firstOrNull { (_, error) -> !(error <= TOLERANCE) }
        if (failed != null) return Result(failed.first, false)
        return Result(null, errors.all { (name, error) -> name == RAMP || error == 0f })
    }

    /** 最大逐样本误差；逐位一致才是 0。长度不同或出现 NaN 视为无穷大。 */
    fun worst(expected: FloatArray, actual: FloatArray): Float {
        if (expected.size != actual.size) return Float.POSITIVE_INFINITY
        var error = 0f
        for (i in expected.indices) {
            if (expected[i].toRawBits() == actual[i].toRawBits()) continue
            val d = abs(expected[i] - actual[i])
            if (d.isNaN()) return Float.POSITIVE_INFINITY
            error = maxOf(error, d, Float.MIN_VALUE)
        }
        return error
    }

    private fun signal(n: Int, seed: Int): FloatArray {
        var x = seed
        return FloatArray(n) {
            x = x * 1_103_515_245 + 12_345
            ((x ushr 8) and 0xFFFF) / 65_536f - 0.5f
        }
    }

    private fun resample(cubic: Boolean): Float {
        val source = signal(200, 1)
        val expected = FloatArray(260)
        val actual = FloatArray(260)
        val count = RvcResampler.Core().processInto(source, source.size, 40_000, expected, cubic)
        val history = FloatArray(RvcResampler.HISTORY) { source[0] }
        val ratio = 40_000.0 / RvcResampler.INJECT_RATE
        val base = -RvcResampler.HISTORY.toLong()
        val got = WhaleHotPath.nativeResample(source, source.size, history, ratio, DoubleArray(1), base, cubic, actual)
        return if (got == count) worst(expected, actual) else Float.POSITIVE_INFINITY
    }

    private fun sola(): Float {
        val stream = signal(3 * (BLOCK + OVERLAP), 2)
        val first = stream.copyOfRange(0, BLOCK + OVERLAP)
        // 本块比上一块的延续晚 9 个样本：最佳位移是 −9，要从上一块尾巴里取数。
        val second = stream.copyOfRange(BLOCK + 9, BLOCK + 9 + BLOCK + OVERLAP)
        val tail = first.copyOfRange(BLOCK, BLOCK + OVERLAP)
        val expected = NativeSola(FADE, SEARCH, OVERLAP).also { it.prime(first) }.splice(tail, second, BLOCK)
        val actual = FloatArray(BLOCK)
        val shift = WhaleHotPath.nativeSolaSplice(
            first, BLOCK, tail, second, actual,
            NativeSola.equalGainIn(FADE), NativeSola.equalPowerIn(FADE), NativeSola.equalPowerOut(FADE),
            BLOCK, OVERLAP, SEARCH / 2, true,
        )
        return if (shift == expected.shift) worst(expected.pcm, actual) else Float.POSITIVE_INFINITY
    }

    private fun fixedFade(): Float {
        val tail = signal(OVERLAP, 3)
        // 本块开头掺进同一段尾巴：相关度落在 0 与 1 之间，等增益与等功率两张权重表都参与计算。
        val y = signal(BLOCK + OVERLAP, 4).also { for (i in tail.indices) it[i] += tail[i] }
        val gainIn = NativeSola.equalGainIn(OVERLAP)
        val expected = NativeSola(FADE, SEARCH, OVERLAP).fixedFade(tail, y, BLOCK, gainIn).pcm
        val actual = FloatArray(BLOCK)
        val status = WhaleHotPath.nativeFixedFade(
            tail, y, actual, gainIn, NativeSola.equalPowerIn(OVERLAP), NativeSola.equalPowerOut(OVERLAP), BLOCK, true,
        )
        return if (status == 0) worst(expected, actual) else Float.POSITIVE_INFINITY
    }

    private fun envelope(): Float {
        val expected = signal(1_100, 5)
        val actual = expected.copyOf()
        val frames = RmsEnvelopeMix.frames(actual.size)
        val input = FloatArray(frames) { 0.1f * (it + 1) }
        RmsEnvelopeMix.applyWith(expected, input, 0.3f, FloatArray(frames), FloatArray(frames))
        val env = FloatArray(frames)
        val gains = FloatArray(frames)
        if (WhaleHotPath.nativeFrameRms(actual, 0, actual.size, RmsEnvelopeMix.FRAME, env) != 0) return Float.POSITIVE_INFINITY
        val n = RmsEnvelopeMix.gainsInto(input, env, 0.3f, gains)
        if (WhaleHotPath.nativeFrameGains(actual, gains, n, RmsEnvelopeMix.FRAME) != 0) return Float.POSITIVE_INFINITY
        return worst(expected, actual)
    }

    private fun decibelRamp(): Float {
        val expected = signal(1_100, 6)
        val actual = expected.copyOf()
        val db = floatArrayOf(-0.5f, -0.2f, 0.3f)
        SmoothedEnvelopeGain.ramp(expected, db, db.size, RmsEnvelopeMix.FRAME, 0f)
        val status = WhaleHotPath.nativeDecibelRamp(actual, db, db.size, RmsEnvelopeMix.FRAME, 0f)
        return if (status == 0) worst(expected, actual) else Float.POSITIVE_INFINITY
    }
}
