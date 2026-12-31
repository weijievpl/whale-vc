/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/**
 * T-217：一块音高的原样输出（特征线程独占，建好就不再分配）。哪一种音高核算的都写成这一个样子：
 * 第 i 帧的 [hz]、[peak] 与 HuBERT 第 i 帧对应。后处理和映射都在别处的缓冲里做，这里始终是核给的原话。
 */
internal class F0Track(val frames: Int = NativeRvcEngine.T) {
    /** 0 = 清音。 */
    val hz = FloatArray(frames)

    /** 逐帧峰值置信度；这一块没算就是 NaN。 */
    val peak = FloatArray(frames)

    /** 这个核判浊音用的门槛，[peak] 要和它比才有意义。 */
    var threshold = 0f
        private set

    /** 换一次音高核加一：前后两块不是同一把尺子量的，不能当成连着的。 */
    var epoch = 0L
        private set
    private var core = NO_CORE

    /** 核的第 0 帧落在窗口左边缘，比 HuBERT 早一帧，所以往后错一帧取。[peaks] = [from] 里有几帧置信度，0 = 没算。 */
    fun fill(all: FloatArray, from: FloatArray, peaks: Int, threshold: Float, core: Int) {
        for (i in 0 until frames) hz[i] = all[minOf(i + 1, all.size - 1)]
        for (i in 0 until frames) peak[i] = if (peaks > 0) from[minOf(i + 1, peaks - 1)] else Float.NaN
        this.threshold = threshold
        if (core != this.core) {
            this.core = core
            epoch++
        }
    }

    private companion object {
        const val NO_CORE = Int.MIN_VALUE
    }
}
