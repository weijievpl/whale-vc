package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 core/src/main/kotlin/micmask/core/Fft.kt，93 行，全文移植，只改包名）。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 定点长度的 radix-2 复数 FFT（迭代 Cooley-Tukey）。
 * 预计算旋转因子表，误差不随级数累积。
 */
internal object NativeFft {

    private val tables = HashMap<Int, DoubleArray>()

    /** 返回长度 n 的旋转因子表：前 n/2 个为 cos(-2πk/n)，后 n/2 个为 sin(-2πk/n) */
    private fun table(n: Int): DoubleArray = tables.getOrPut(n) {
        val half = n / 2
        val t = DoubleArray(n)
        for (k in 0 until half) {
            val ang = -2.0 * PI * k / n
            t[k] = cos(ang)
            t[half + k] = sin(ang)
        }
        t
    }

    /** T-218：一直用同一个长度的，自己拿着这张表，每次变换就不用再查。 */
    fun twiddles(n: Int): DoubleArray = synchronized(tables) { table(n) }

    /** 原地 FFT。re/im 长度必须相同且为 2 的幂；[tw] 是这个长度的 [twiddles]。 */
    fun fft(re: DoubleArray, im: DoubleArray, tw: DoubleArray = twiddles(re.size)) {
        val n = re.size
        require(n == im.size && n > 0 && (n and (n - 1)) == 0) { "FFT 长度必须是 2 的幂" }
        if (n == 1) return
        val half = n / 2

        // 位反转置换
        var j = 0
        for (i in 1 until n) {
            var bit = half
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                var tmp = re[i]; re[i] = re[j]; re[j] = tmp
                tmp = im[i]; im[i] = im[j]; im[j] = tmp
            }
        }

        var len = 2
        while (len <= n) {
            val step = n / len
            val h = len / 2
            var i = 0
            while (i < n) {
                var k = 0
                while (k < h) {
                    val twIdx = k * step
                    val wr = tw[twIdx]
                    val wi = tw[half + twIdx]
                    val a = i + k
                    val b = a + h
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    val ur = re[a]
                    val ui = im[a]
                    re[a] = ur + xr; im[a] = ui + xi
                    re[b] = ur - xr; im[b] = ui - xi
                    k++
                }
                i += len
            }
            len = len shl 1
        }
    }

    /**
     * 实信号单边幅度谱。返回 n/2+1 个 bin。
     * 与 torch.stft(..., return_complex=True) 后取 sqrt(re^2+im^2) 等价。
     */
    fun rfftMagnitude(frame: DoubleArray): DoubleArray {
        val re = frame.copyOf()
        rfftMagnitudeInPlace(re, DoubleArray(frame.size))
        return re.copyOf(frame.size / 2 + 1)
    }

    /** Overwrites the lower half (including Nyquist) of re with magnitudes. */
    internal fun rfftMagnitudeInPlace(re: DoubleArray, im: DoubleArray) {
        im.fill(0.0)
        fft(re, im)
        for (k in 0..re.size / 2) re[k] = kotlin.math.sqrt(re[k] * re[k] + im[k] * im[k])
    }
}
