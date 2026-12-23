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
 */
internal object WhaleHotPath {
    /** 原生侧拒绝处理本块。取 Int.MIN_VALUE，不会与合法的样本数或 SOLA 位移（可为负）混淆。 */
    const val REJECTED = Int.MIN_VALUE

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
