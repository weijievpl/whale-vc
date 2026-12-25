/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * T-141：音色检索的 C++ 入口。内核在 `cpp/whale_voice_index.hpp`，编进既有的 libwhale_dsp.so，不新增 .so。
 *
 * 与 [WhaleHotPath] 同一套规矩：无状态、每块只跨一次 JNI；上岗前先拿一份小索引与 Kotlin 参考实现逐个数对照，
 * 差得超过一百万分之一就一直用 Kotlin；某一块被拒时那一块由 Kotlin 重算，调用一旦抛异常本进程内停用 C++。
 */
internal object VoiceIndexKernel {
    private val gate = NativeKernelGate()

    /** 加载 + 自检，全进程只做一次；第一次打开索引时在加载线程上调用。 */
    fun prepare(load: () -> Unit = { System.loadLibrary("whale_dsp") }) = gate.prepare(load, ::selfCheck)

    fun verdict(): String = gate.verdict()

    /** 见 [nativeMix]；没有交给 C++ 时返回 [WhaleHotPath.REJECTED]，[rows] 没有动过。 */
    fun mix(file: ByteBuffer, rows: FloatArray, first: Int, count: Int, rates: FloatArray): Int {
        if (!gate.active) return WhaleHotPath.REJECTED
        val result = try {
            nativeMix(file, rows, first, count, rates)
        } catch (t: Throwable) {
            gate.disable(t)
            return WhaleHotPath.REJECTED
        }
        gate.count(rejected = result == WhaleHotPath.REJECTED)
        return result
    }

    /**
     * [FaissIvfIndex.mixRows] 的整块计算，原地改写。
     *
     * @param file 整个索引文件的只读映射（直接缓冲区）；原生侧自己认文件头、自己查长度
     * @param rows 按行排好的特征，第 [first] 行起的 [count] 行参加检索
     * @param rates 每一行往索引靠多少；不超过 0.01 的行不查、不动
     * @return 0 = 完成；负数 = 参数或文件不对，一行都没有动
     */
    external fun nativeMix(file: ByteBuffer, rows: FloatArray, first: Int, count: Int, rates: FloatArray): Int

    /** 40 维、一组空着、一组不满 8 条的小索引，32 位和 8 位各一份：整 16 路、零头、补不满三种走法都经过。 */
    internal fun selfCheck(): HotPathSelfCheck.Result {
        var worst = 0f
        for (packed in booleanArrayOf(false, true)) {
            val index = FaissIvfIndex.of(sample(packed), "自检")
            val expected = numbers(ROWS * DIM, 77)
            val actual = expected.copyOf()
            val rates = FloatArray(ROWS) { if (it == 1) 0f else 0.2f + it * 0.2f }
            index.mixWithKotlin(expected, 0, ROWS, rates)
            val status = nativeMix(index.file, actual, 0, ROWS, rates)
            val error = if (status == 0) HotPathSelfCheck.worst(expected, actual) else Float.POSITIVE_INFINITY
            if (!(error <= HotPathSelfCheck.TOLERANCE)) return HotPathSelfCheck.Result(if (packed) "8 位音色检索" else "音色检索", false)
            worst = maxOf(worst, error)
        }
        return HotPathSelfCheck.Result(null, worst == 0f)
    }

    private fun sample(packed: Boolean): ByteBuffer {
        val starts = intArrayOf(0, 5, 5, TOTAL)
        val head = FaissIvfIndex.HEADER_BYTES + 4 * (starts.size + 3 * DIM)
        val rest = if (packed) 4 * DIM + (8 + DIM) * TOTAL else 4 * (1 + DIM) * TOTAL
        val out = ByteBuffer.allocateDirect(head + rest).order(ByteOrder.LITTLE_ENDIAN)
        out.put(if (packed) FaissIvfIndex.PACKED_MAGIC else FaissIvfIndex.MAGIC).putInt(3).putInt(DIM).putInt(TOTAL)
        for (at in starts) out.putInt(at)
        for (v in numbers(3 * DIM, 5)) out.putFloat(v)
        val values = numbers(TOTAL * DIM, 9)
        if (packed) {
            for (j in 0 until DIM) out.putFloat(0.3f + j * 0.01f)
            for (i in 0 until TOTAL) out.putFloat((1 + i) / 1_024f)
            for (i in 0 until TOTAL) out.putFloat(1f + i * 0.1f)
            for (v in values) out.put((v * 127f).toInt().toByte())
        } else {
            for (i in 0 until TOTAL) out.putInt(TOTAL - 1 - i)
            for (v in values) out.putFloat(v)
        }
        out.flip()
        return out
    }

    private fun numbers(n: Int, seed: Int): FloatArray {
        var x = seed
        return FloatArray(n) {
            x = x * 1_103_515_245 + 12_345
            ((x ushr 16) and 0x7FFF) / 16_384f - 1f
        }
    }

    private const val DIM = 40
    private const val TOTAL = 30
    private const val ROWS = 5
}
