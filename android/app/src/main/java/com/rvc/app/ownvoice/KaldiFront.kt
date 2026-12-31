/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import com.rvc.app.nativeengine.HotPathSelfCheck
import com.rvc.app.nativeengine.SpectrumKernel
import com.rvc.app.nativeengine.SpectrumNative

/** T-226：CAM++ 要的频谱：能用 C++ 就用 C++，不能用就用 [KaldiFbank]，两边是同一套公式。只许一条线程用，用完要关。 */
internal class KaldiFront(kernel: SpectrumKernel = shared) : AutoCloseable {
    private val lease = kernel.open(SpectrumNative::nativeOpenFbank, SpectrumNative::nativeCloseFbank)
    private var reference: KaldiFbank? = if (lease.ready) null else KaldiFbank()

    /** 见 [KaldiFbank.into]。 */
    fun into(pcm: FloatArray, from: Int, out: FloatArray) {
        require(from >= 0 && pcm.size - from >= KaldiFbank.SAMPLES && out.size >= KaldiFbank.FRAMES * KaldiFbank.BINS)
        if (lease.compute { SpectrumNative.nativeFbank(it, pcm, from, out) } == KaldiFbank.FRAMES) return
        (reference ?: KaldiFbank().also { reference = it }).into(pcm, from, out)
    }

    /** 擦掉听过的内容，放掉 C++ 那块内存。 */
    override fun close() {
        lease.close()
        reference?.wipe()
    }

    companion object {
        val shared = SpectrumKernel(::check)

        internal fun check(): HotPathSelfCheck.Result {
            val pcm = SpectrumKernel.sample(KaldiFbank.SAMPLES)
            val expected = FloatArray(KaldiFbank.FRAMES * KaldiFbank.BINS)
            val actual = FloatArray(expected.size)
            KaldiFbank().into(pcm, 0, expected)
            val handle = SpectrumNative.nativeOpenFbank()
            if (handle == 0L) return HotPathSelfCheck.Result("内存不够", false)
            val got = try {
                SpectrumNative.nativeFbank(handle, pcm, 0, actual)
            } finally {
                SpectrumNative.nativeCloseFbank(handle)
            }
            return SpectrumKernel.judge(expected, if (got == KaldiFbank.FRAMES) actual else FloatArray(0), "CAM++ 的谱")
        }
    }
}
