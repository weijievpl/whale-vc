/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/**
 * T-122：实时数值热路径的 C++ 入口。内核在 `cpp/whale_audio_hotpath.cpp`，编进既有的 libwhale_dsp.so，不新增 .so。
 *
 * 约定（与 `cpp/whale_audio_hotpath_jni.cpp` 一一对应，改一边必须同步改另一边）：
 *  - 无状态：时间轴、上一块、尾巴、增益末值都留在 Kotlin 侧；每个内核每块只跨一次 JNI，原生侧不分配堆内存、
 *    不持有句柄。因此没有建 / 拆竞态，任何一块都可以改由 Kotlin 参考实现接手。
 *  - 数组全部由调用方预分配，原生侧零拷贝借用；输出数组不得与输入是同一个对象。
 *  - 返回 [REJECTED] = 参数不在支持范围内：输出与状态都没有被改动，调用方照旧走 Kotlin 参考实现。
 *
 * 双保险：
 *  1. [prepare] 在建会话线程上加载库并逐内核自检，全部通过之后 [active] 才为真；
 *  2. 此后某一块被拒，只有那一块改由 Kotlin 重算；原生调用一旦抛异常，本进程内停用 C++。
 * 两种情况下调用方的跨块状态都没有动过，声音不会断。
 */
internal object WhaleHotPath {
    /** 没有交给 C++（未启用 / 被拒 / 出错）。取 Int.MIN_VALUE，不会与合法的样本数或 SOLA 位移（可为负）混淆。 */
    const val REJECTED = Int.MIN_VALUE

    private val gate = NativeKernelGate()

    /** 本块能否交给 C++。未启用时下面各入口直接返回 [REJECTED]，不跨 JNI。 */
    val active: Boolean get() = gate.active

    /** 开发者对照开关，下一块生效；关掉后全部走 Kotlin 参考实现。 */
    var enabled: Boolean
        get() = gate.enabled
        set(value) {
            gate.enabled = value
        }

    /** C++ 试过但没能启用；开关界面据此如实显示。 */
    val unavailable: Boolean get() = gate.unavailable

    val handledCalls: Long get() = gate.handled
    val rejectedCalls: Long get() = gate.rejected

    /** 加载 + 自检，全进程只做一次。须在后台线程调用（引擎 start），实时线程只读结论。 */
    fun prepare(load: () -> Unit = { System.loadLibrary("whale_dsp") }) = gate.prepare(load) { HotPathSelfCheck.run() }

    fun verdict(): String = gate.verdict()

    fun describe(handledBefore: Long, rejectedBefore: Long): String = gate.describe(handledBefore, rejectedBefore)

    /** T-130：机架把音量包络一并做完的那次调用不经过 [guarded]，由调用方补记一次，诊断里的次数才对得上。 */
    fun countCombined() = gate.count(rejected = false)

    /** 见 [nativeResample]。 */
    fun resample(
        source: FloatArray, sourceLength: Int, history: FloatArray, ratio: Double,
        position: DoubleArray, base: Long, cubic: Boolean, out: FloatArray,
    ): Int = guarded { nativeResample(source, sourceLength, history, ratio, position, base, cubic, out) }

    /** 见 [nativeSolaSplice]。 */
    fun solaSplice(
        previous: FloatArray, referenceStart: Int, tail: FloatArray?, current: FloatArray, out: FloatArray,
        gainIn: FloatArray, powerIn: FloatArray, powerOut: FloatArray,
        block: Int, overlap: Int, searchHalf: Int, adaptive: Boolean,
    ): Int = guarded {
        nativeSolaSplice(
            previous, referenceStart, tail, current, out, gainIn, powerIn, powerOut, block, overlap, searchHalf, adaptive,
        )
    }

    /** 见 [nativeFixedFade]。 */
    fun fixedFade(
        tail: FloatArray, current: FloatArray, out: FloatArray,
        gainIn: FloatArray, powerIn: FloatArray, powerOut: FloatArray, block: Int, adaptive: Boolean,
    ): Int = guarded { nativeFixedFade(tail, current, out, gainIn, powerIn, powerOut, block, adaptive) }

    /** 见 [nativeFrameRms]。 */
    fun frameRms(samples: FloatArray, offset: Int, length: Int, frame: Int, envelope: FloatArray): Int =
        guarded { nativeFrameRms(samples, offset, length, frame, envelope) }

    /** 见 [nativeFrameGains]。 */
    fun frameGains(samples: FloatArray, gains: FloatArray, count: Int, frame: Int): Int =
        guarded { nativeFrameGains(samples, gains, count, frame) }

    /** 见 [nativeDecibelRamp]。 */
    fun decibelRamp(samples: FloatArray, frameDb: FloatArray, count: Int, frame: Int, previousDb: Float): Int =
        guarded { nativeDecibelRamp(samples, frameDb, count, frame, previousDb) }

    /** 内联，不产生 lambda 对象；异常只可能发生在原生侧动笔之前（符号缺失、数组借不出来），此时输出还没有被写过。 */
    private inline fun guarded(kernel: () -> Int): Int {
        if (!gate.active) return REJECTED
        val result = try {
            kernel()
        } catch (t: Throwable) {
            gate.disable(t)
            return REJECTED
        }
        gate.count(rejected = result == REJECTED)
        return result
    }

    /**
     * [com.rvc.app.RvcResampler.Core] 的非直通分支。
     * @param history 全局 blockStart−3 .. blockStart−1 的 3 个样本，只读
     * @param position 长度 1：传入并带回「下一个输出点在全局源坐标中的位置」
     * @param base blockStart − 3
     * @return 写入 [out] 的样本数；放不下的只推进时间轴
     */
    external fun nativeResample(
        source: FloatArray, sourceLength: Int, history: FloatArray, ratio: Double,
        position: DoubleArray, base: Long, cubic: Boolean, out: FloatArray,
    ): Int

    /**
     * [NativeSola.splice] 有上一块时的整块计算：±[searchHalf] 互相关搜索 + 交叉淡化，写 out[0, block)。
     * @param referenceStart 上一块输出里与本块开头同一时刻的位置（block + previousD）
     * @param tail 上一块的前瞻尾巴，长度须等于 [overlap]；null 时负位移改取 current[0]
     * @return 选中的位移
     */
    external fun nativeSolaSplice(
        previous: FloatArray, referenceStart: Int, tail: FloatArray?, current: FloatArray, out: FloatArray,
        gainIn: FloatArray, powerIn: FloatArray, powerOut: FloatArray,
        block: Int, overlap: Int, searchHalf: Int, adaptive: Boolean,
    ): Int

    /** [NativeSola.fixedFade] 的整块计算，重叠区长度 = tail.size。返回 0 = 已写好 out[0, block)。 */
    external fun nativeFixedFade(
        tail: FloatArray, current: FloatArray, out: FloatArray,
        gainIn: FloatArray, powerIn: FloatArray, powerOut: FloatArray, block: Int, adaptive: Boolean,
    ): Int

    /** [RmsEnvelopeMix.envelopeInto]：逐帧 RMS；[envelope] 长度须恰为帧数。返回 0 = 完成。 */
    external fun nativeFrameRms(samples: FloatArray, offset: Int, length: Int, frame: Int, envelope: FloatArray): Int

    /** [RmsEnvelopeMix.applyWith] 的逐样本部分：帧增益在帧中心之间线性插值，原地相乘。返回 0 = 完成。 */
    external fun nativeFrameGains(samples: FloatArray, gains: FloatArray, count: Int, frame: Int): Int

    /**
     * [SmoothedEnvelopeGain] 的逐样本部分：每帧从上一帧末值线性（dB 域）走到本帧值，原地相乘。
     * 增益与参考实现相差不超过 2 ulp；其余内核均逐位一致。返回 0 = 完成。
     */
    external fun nativeDecibelRamp(samples: FloatArray, frameDb: FloatArray, count: Int, frame: Int, previousDb: Float): Int
}
