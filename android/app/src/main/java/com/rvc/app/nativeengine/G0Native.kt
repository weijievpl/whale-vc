/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/** T-187 测速桩的 JNI；实现在 whale_g0_jni.cpp，签名须同步。 */
internal object G0Native {
    const val FLOAT = 0
    const val HALF = 1
    const val DIRECT = 0
    const val FAST = 1

    /** 芯片不支持半精度时，编译权重和计算都返回它，不会碰到那些指令。 */
    const val UNSUPPORTED = -1

    val ready: Boolean by lazy { runCatching { System.loadLibrary("whale_dsp"); nativeFeatures() }.isSuccess }

    external fun nativeFeatures(): Int
    external fun nativeOpen(channels: Int, taps: IntArray, dilations: IntArray, weight: FloatArray, bias: FloatArray): Long
    external fun nativeCompile(handle: Long, kind: Int, method: Int): Long
    external fun nativeWeightBytes(handle: Long, kind: Int, method: Int): Long
    external fun nativeRun(
        handle: Long, kind: Int, method: Int, input: FloatArray, positions: Int, cores: IntArray, smalls: Int,
        budgetBytes: Int, times: LongArray, output: FloatArray,
    ): Int
    external fun nativeClose(handle: Long)
}

/** 一级的几种内核。一个线程用、用完就关。 */
internal class G0Kernels(channels: Int, taps: IntArray, dilations: IntArray, weight: FloatArray, bias: FloatArray) : AutoCloseable {
    class Failed(val code: Int) : IllegalStateException("内核返回 $code")
    class Run(val timesNs: LongArray, val output: FloatArray)

    private var handle = G0Native.nativeOpen(channels, taps, dilations, weight, bias).also { if (it == 0L) throw Failed(-2) }

    /** 换权重摆法用了多少纳秒；芯片不支持返回 null。 */
    fun compile(kind: Int, method: Int): Long? {
        val took = G0Native.nativeCompile(handle, kind, method)
        if (took == G0Native.UNSUPPORTED.toLong()) return null
        if (took < 0) throw Failed(took.toInt())
        return took
    }

    fun weightBytes(kind: Int, method: Int): Long = G0Native.nativeWeightBytes(handle, kind, method)

    /** [cores] 一个线程一个核，小核排在最后 [smalls] 个。 */
    fun run(kind: Int, method: Int, input: FloatArray, positions: Int, cores: List<Int>, smalls: Int, budgetBytes: Int, rounds: Int): Run {
        val run = Run(LongArray(rounds), FloatArray(input.size))
        val code = G0Native.nativeRun(handle, kind, method, input, positions, cores.toIntArray(), smalls, budgetBytes, run.timesNs, run.output)
        if (code != 0) throw Failed(code)
        return run
    }

    override fun close() {
        if (handle != 0L) G0Native.nativeClose(handle)
        handle = 0L
    }
}
