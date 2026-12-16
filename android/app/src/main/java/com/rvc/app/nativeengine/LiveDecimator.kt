package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 app/src/main/kotlin/com/taocrypt/micmask/LiveFeatureBuffers.kt 的 LiveDecimator，
 *  135 行文件中的下变频部分），
 * 改动清单（有意为之）：
 *  1. NEON 路径整段不移植：MicMask 的 runNative 依赖 libmicmask_vocoder.so 与 CpuPin.qualcomm，
 *     WhaleVC 没有该 .so；本文件不留任何 external 声明、不留 nativeVerified 分支，全部走 filterKotlin。
 *     NEON 下变频是 M3b 项（U-M3-06），需要时另起一包 + .so，不得在本文件里留半截 native 调用。
 *  2. 其余逻辑照搬：Kaiser 窗 sinc 核（half=48，fc=1/3×0.95，beta=8.0）、
 *     matchingInteriorFrames 复用（adv>0 时只重算 FIR 边缘采样）、adv=0 时整窗独立计算。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import kotlin.math.PI
import kotlin.math.sqrt

/** The 48 kHz input window advances by a fraction of its length; FIR edge samples must be recomputed. */
internal class LiveDecimator {
    private val kernel: FloatArray = run {
        val half = 48
        val fc = 1.0 / 3 * 0.95
        val beta = 8.0
        fun i0(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            for (k in 1..40) { term *= (x / (2 * k)) * (x / (2 * k)); sum += term }
            return sum
        }
        val weights = DoubleArray(2 * half + 1) { j ->
            val n = (j - half).toDouble()
            val sinc = if (n == 0.0) 1.0 else kotlin.math.sin(PI * fc * n) / (PI * fc * n)
            val r = n / half
            fc * sinc * i0(beta * sqrt(maxOf(0.0, 1 - r * r))) / i0(beta)
        }
        val sum = weights.sum()
        FloatArray(weights.size) { (weights[it] / sum).toFloat() }
    }
    private var previousInput = FloatArray(0)
    private var previousOutput = FloatArray(0)
    /** 【性能 P3】流式（advance > 0）路径双缓冲：本次写进上上次的输出，上一次的输出留作重叠复用来源。 */
    private var spareOutput = FloatArray(0)

    fun reset() { previousInput = FloatArray(0); previousOutput = FloatArray(0); spareOutput = FloatArray(0) }

    /** A zero advance performs an independent full window (e.g. isolated calibration on another thread). */
    fun process(x: FloatArray, advance: Int = 0): FloatArray {
        val half = kernel.size / 2
        val shared = if (advance > 0) matchingInteriorFrames(previousInput, x, advance, 3, half, half) else IntRange.EMPTY
        val outSize = x.size / 3
        // 流式路径复用双缓冲（返回值在下一次流式调用前由调用方用完）；advance = 0 的独立整窗仍新建，
        // 不碰流式状态，可在其它线程安全调用。
        val y = if (advance > 0 && spareOutput.size == outSize && spareOutput !== previousOutput) spareOutput else FloatArray(outSize)
        if (!shared.isEmpty()) {
            val shift = advance / 3
            previousOutput.copyInto(y, shared.first, shared.first + shift, shared.last + shift + 1)
        }
        filterKotlin(x, y, shared)
        if (advance > 0) {
            if (previousInput.size != x.size) previousInput = FloatArray(x.size)
            x.copyInto(previousInput)
            if (previousOutput !== y) spareOutput = previousOutput
            previousOutput = y
        }
        return y
    }

    private fun filterKotlin(x: FloatArray, y: FloatArray, shared: IntRange) {
        val half = kernel.size / 2
        for (i in y.indices) {
            if (i in shared) continue
            val center = i * 3
            var acc = 0f
            val first = maxOf(0, center - half)
            val last = minOf(x.size - 1, center + half)
            for (j in first..last) acc += x[j] * kernel[j - center + half]
            y[i] = acc
        }
    }
}
