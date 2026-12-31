/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.QuiescentSlot

/** T-226：两种频谱前端的 JNI。算法在 `cpp/whale_spectrum.hpp`，编进既有的 libwhale_dsp.so；签名须与 `whale_spectrum_jni.cpp` 同步。 */
internal object SpectrumNative {
    /** 现在开着几块工作区，单测查漏放用。 */
    external fun nativeAlive(): Int

    /** 开一块工作区；0 = 内存不够。 */
    external fun nativeOpenMel(): Long
    /** 同 [AstraMel.logMel]，返回帧数；[WhaleHotPath.REJECTED] = 参数不对，[out] 没有动过。 */
    external fun nativeMel(handle: Long, pcm: FloatArray, out: FloatArray, stride: Int): Int
    external fun nativeCloseMel(handle: Long)

    external fun nativeOpenFbank(): Long
    /** 同 [com.rvc.app.ownvoice.KaldiFbank.into]，返回帧数；[WhaleHotPath.REJECTED] = 参数不对，[out] 没有动过。 */
    external fun nativeFbank(handle: Long, pcm: FloatArray, from: Int, out: FloatArray): Int
    /** 听过的声音擦干净再放掉。 */
    external fun nativeCloseFbank(handle: Long)
}

/**
 * T-226：一种频谱能不能交给 C++ 的结论，全进程一份。先装库、拿一段固定的声音和 Kotlin 对照，差得不到十万分之一才用；
 * 以后某一次被拒，那一次由 Kotlin 重算；调用抛了异常，本进程里就不再用 C++。
 * 开发者选项里的「逐样本计算交给 C++」关掉时也走 Kotlin，用来对照。
 */
internal class SpectrumKernel(
    private val selfCheck: () -> HotPathSelfCheck.Result,
    private val load: () -> Unit = { System.loadLibrary("whale_dsp") },
) {
    private val gate = NativeKernelGate()

    val active: Boolean get() = gate.active && WhaleHotPath.enabled
    val handled: Long get() = gate.handled
    val rejected: Long get() = gate.rejected

    fun verdict(): String = if (gate.active && !WhaleHotPath.enabled) "Kotlin（开发者对照，C++ 可用）" else gate.verdict()

    /** 开一块自己用的工作区；C++ 用不了就是空的。在建模型的线程上叫，不在实时线程上叫。 */
    fun open(make: () -> Long, free: (Long) -> Unit): SpectrumLease {
        gate.prepare(load, selfCheck)
        val lease = SpectrumLease(this, free)
        if (gate.active) runCatching(make).onSuccess(lease::hold).onFailure(gate::disable)
        return lease
    }

    /** 跑一次 C++；没跑成返回 [WhaleHotPath.REJECTED]。 */
    inline fun guarded(call: () -> Int): Int {
        val result = try {
            call()
        } catch (t: Throwable) {
            disable(t)
            return WhaleHotPath.REJECTED
        }
        count(result)
        return result
    }

    fun disable(error: Throwable) = gate.disable(error)
    fun count(result: Int) = gate.count(rejected = result == WhaleHotPath.REJECTED)

    companion object {
        /** 和 Kotlin 最多差这么多。对数谱的数在 −13 到 10 之间，单精度本身的最后一位就有百万分之一。 */
        const val TOLERANCE = 1e-5f

        val astra = SpectrumKernel(::checkAstra)

        /** 十三帧，几种走法都经过：两头镜像、中间整帧、最后落单的一帧。 */
        internal fun checkAstra(): HotPathSelfCheck.Result {
            val pcm = sample(AstraF0.HOP * 12 + 40)
            val frames = AstraF0.frames(pcm.size)
            val expected = FloatArray(AstraF0.MELS * frames)
            val actual = FloatArray(expected.size)
            AstraMel().logMel(pcm, expected, frames)
            val handle = SpectrumNative.nativeOpenMel()
            if (handle == 0L) return HotPathSelfCheck.Result("内存不够", false)
            val got = try {
                SpectrumNative.nativeMel(handle, pcm, actual, frames)
            } finally {
                SpectrumNative.nativeCloseMel(handle)
            }
            return judge(expected, if (got == frames) actual else FloatArray(0), "AstraF0 的谱")
        }

        internal fun judge(expected: FloatArray, actual: FloatArray, name: String): HotPathSelfCheck.Result {
            val error = HotPathSelfCheck.worst(expected, actual)
            return if (error <= TOLERANCE) HotPathSelfCheck.Result(null, error == 0f) else HotPathSelfCheck.Result(name, false)
        }

        /** 一大一小两段声音，外加一小截全零。 */
        internal fun sample(n: Int): FloatArray {
            var x = 1
            return FloatArray(n) { i ->
                x = x * 1_103_515_245 + 12_345
                val noise = ((x ushr 8) and 0xFFFF) / 65_536f - 0.5f
                if (i % 997 < 100) 0f else if (i < n / 2) noise else noise * 0.001f
            }
        }
    }
}

/**
 * 一块 C++ 工作区。只有一条线程拿它算；别的线程可以随时关：正算着的那一次算完才放，关了以后就借不到了。
 */
internal class SpectrumLease(val kernel: SpectrumKernel, free: (Long) -> Unit) : AutoCloseable {
    class Area(val handle: Long)

    val slot = QuiescentSlot<Area> { free(it.handle) }

    /** 开的时候拿到过内存；关了以后也不变，报告里写的是这一块当时归谁算。 */
    @Volatile private var held = false

    /** 现在就能用 C++ 算。 */
    val ready: Boolean get() = kernel.active && slot.isPresent()

    fun hold(handle: Long) {
        if (handle == 0L) return
        slot.install(Area(handle))
        held = true
    }

    /** 这一块是谁在算。C++ 整体能用、只是这一块没要到内存，也得说是 Kotlin。 */
    fun verdict(): String = if (kernel.active && !held) "Kotlin（C++ 内存不够）" else kernel.verdict()

    /** 借出来算一次；C++ 没在用、已经关了、算不成，都返回 [WhaleHotPath.REJECTED]。 */
    inline fun compute(call: (Long) -> Int): Int {
        if (!kernel.active) return WhaleHotPath.REJECTED
        var result = WhaleHotPath.REJECTED
        slot.use { area -> result = kernel.guarded { call(area.handle) } }
        return result
    }

    override fun close() {
        slot.clear()
    }
}

/** AstraF0 要的对数梅尔谱：能用 C++ 就用 C++，不能用就用 [AstraMel]，两边是同一套公式。一个会话一份，不能两条线程同时用。 */
internal class AstraFront(kernel: SpectrumKernel = SpectrumKernel.astra, make: () -> Long = SpectrumNative::nativeOpenMel) : AutoCloseable {
    private val lease = kernel.open(make, SpectrumNative::nativeCloseMel)
    /** C++ 用不了就现在建好，不留到出声以后。 */
    private var reference: AstraMel? = if (lease.ready) null else AstraMel()

    /** 见 [AstraMel.logMel]。 */
    fun logMel(pcm: FloatArray, out: FloatArray, stride: Int): Int {
        val total = AstraF0.frames(pcm.size)
        require(stride >= total && out.size >= AstraF0.MELS * stride) { "梅尔谱的位置不够：$total 帧" }
        if (lease.compute { SpectrumNative.nativeMel(it, pcm, out, stride) } == total) return total
        return (reference ?: AstraMel().also { reference = it }).logMel(pcm, out, stride)
    }

    fun verdict(): String = lease.verdict()

    override fun close() = lease.close()
}
