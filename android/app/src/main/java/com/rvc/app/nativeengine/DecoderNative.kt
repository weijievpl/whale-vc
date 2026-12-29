/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.pthimport.DecoderPack
import com.rvc.app.pthimport.DecoderShape
import java.nio.ByteBuffer

/** T-189 声码器的 JNI；实现在 whale_decoder_jni.cpp，签名须同步。 */
internal object DecoderNative {
    const val FLOAT = 0
    const val HALF = 1
    /** 用时分成几类：0 是音源和第一层，之后每级两类（上采样、残差），再是最后一层和重采样。 */
    const val GROUPS = 12

    const val UNSUPPORTED = -1
    const val BAD_INPUT = -2
    const val NO_MEMORY = -3
    const val NOT_FINITE = -4

    /** 库在、芯片也有半精度指令，才用得上。 */
    val ready: Boolean by lazy { runCatching { System.loadLibrary("whale_dsp"); nativeHalfReady() }.getOrDefault(false) }

    external fun nativeHalfReady(): Boolean
    external fun nativeMeasure(shape: IntArray, counts: LongArray): Boolean
    external fun nativeOpen(kind: Int, shape: IntArray, data: ByteBuffer, floatsAt: Int, halvesAt: Int, workers: Int, budgetBytes: Int, code: IntArray): Long
    external fun nativeDecode(
        handle: Long, features: ByteBuffer, channels: Int, stride: Int, from: Int, frames: Int, keep: Int, pitch: FloatArray, pitchAt: Int,
        phase: Float, start: Long, lineage: Long, noise: Float, skip: Int, out: FloatArray, outAt: Int,
    ): Int
    external fun nativeForget(handle: Long)
    external fun nativeBytes(handle: Long): Long
    external fun nativeSpent(handle: Long, nanos: LongArray)
    external fun nativeClose(handle: Long)
}

/**
 * 从特征和音高算出 48k 波形。留着上一块末尾的卷积历史，下一块正好接上时，接缝处和一整段算出来的一样。
 *
 * 只能由一条线程用；内存在打开时一次分好，[decode] 不再分配。帮手线程在打开时创建，跟着打开它的那条线程的大核和优先级。
 */
internal class NativeDecoder private constructor(private var handle: Long, private val shape: DecoderShape) : AutoCloseable {
    class Failed(val code: Int) : IllegalStateException(
        when (code) {
            DecoderNative.NOT_FINITE -> "声码器算出了非数，这个音色的数值超出半精度范围"
            DecoderNative.NO_MEMORY -> "声码器要的内存分不出来"
            DecoderNative.BAD_INPUT -> "交给声码器的数据不对"
            else -> "声码器返回 $code"
        },
    )

    val bytes: Long get() = DecoderNative.nativeBytes(handle)
    /** 特征有几个通道。 */
    val channels: Int get() = shape.features

    /**
     * 解 [features]（直接内存，按 [通道][stride] 存放）里从 [from] 起的 [frames] 帧，前 [skip] 帧只算不写，其余写进 [out]。
     * 返回这一块是不是接着上一块算的。
     *
     * [start] 是第一帧在样本时钟上的位置，[lineage] 是这段连续声音的编号。只有编号相同、[start] 又正好等于
     * 「上一块的 start + keep」，才会用旧历史；静音、丢块、换音色、换档之后，调用方必须换编号。
     * [phase] 是正弦在第一帧开头走到哪了（周）。[keep] 之后的几帧只是给前面垫后文，下一块会重算。
     */
    fun decode(
        features: ByteBuffer, stride: Int, from: Int, frames: Int, keep: Int, pitch: FloatArray, pitchAt: Int, phase: Float,
        start: Long, lineage: Long, out: FloatArray, outAt: Int = 0, skip: Int = 0, noise: Float = 1f,
    ): Boolean {
        require(features.isDirect) { "特征要放在直接内存里，C++ 才读得到" }
        val code = DecoderNative.nativeDecode(handle, features, shape.features, stride, from, frames, keep, pitch, pitchAt, phase, start, lineage, noise, skip, out, outAt)
        if (code < 0) throw Failed(code)
        return code == 1
    }

    fun forget() = DecoderNative.nativeForget(handle)

    fun spent(): LongArray = LongArray(DecoderNative.GROUPS).also { DecoderNative.nativeSpent(handle, it) }

    override fun close() {
        val closing = handle
        handle = 0L
        if (closing != 0L) DecoderNative.nativeClose(closing)
    }

    companion object {
        /** 一条线程一次处理多少数据；两台真机上 512 KB 都最快（T-188）。 */
        const val BUDGET_BYTES = 512 * 1024

        fun open(pack: DecoderPack.Opened, frames: Int, workers: Int, kind: Int = DecoderNative.HALF, budgetBytes: Int = BUDGET_BYTES): NativeDecoder {
            val code = IntArray(1)
            val handle = DecoderNative.nativeOpen(kind, pack.shape.describe(frames), pack.data, pack.floatsAt, pack.halvesAt, workers, budgetBytes, code)
            if (handle == 0L) throw Failed(code[0])
            return NativeDecoder(handle, pack.shape)
        }
    }
}
