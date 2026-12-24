/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.util.Locale
import kotlin.math.abs

/** T-134 ①：内核在 `cpp/whale_uvb_blend.hpp`，编进既有的 libwhale_dsp.so；签名须与 `whale_audio_hotpath_jni.cpp` 同步。 */
internal object UvbKernel {
    /** 块长 [blockSamples] 需要多长的 memory；不支持这个块长时为负数。 */
    external fun nativeMemoryFloats(blockSamples: Int): Int

    /**
     * 原地改写 [samples]（一块模型输出），每块只跨一次 JNI。
     *
     * @param following 模型输出的延续，从 [followingStart] 起至少还有 1 ms
     * @param voice 麦克风声：与本块同一段时间，前后各多 [UvbBlend.MARGIN] 个样本
     * @param memory 跨块状态与工作区，长度见 [nativeMemoryFloats]，全零就是初始状态
     * @param fresh 刚开始或上一块是静音，不承接上一块末尾
     * @param open false = 开关关了，把还开着的门收回来
     * @return 负数 = 参数不对或混进了 NaN / 无穷大，本块没有动过；
     *   否则低 8 位是换成真声的清辅音跳数，往上 8 位是呼吸跳数，第 17 位 = 为了不削波收窄过。一跳 5 ms。
     */
    external fun nativeBlend(
        samples: FloatArray, following: FloatArray, followingStart: Int, voice: FloatArray, memory: FloatArray,
        fresh: Boolean, open: Boolean,
    ): Int
}

/**
 * T-134 ①：浊音 / 清辅音 / 真呼吸三路分频混合（UVB，实验，默认关）。
 *
 * 元音与浊辅音全部用模型的声音，一个样本都不动；清辅音（s、sh、k…）与呼吸的 4–16 kHz 换成说话人自己的（已经降过噪）。
 * 真声取自与本块输出同一个窗口的同一段时间，所以不用估时差，也不多加延迟。
 *
 * [capture] 只在特征线程调用，[blend] / [silence] 只在合成线程调用；缓冲在创建时一次建好，每块零分配。
 */
internal class UvbBlend private constructor(blockSamples: Int, memoryFloats: Int, private val stats: UvbStats) {
    private val voices = FeatureWindowPool(NativeRvcEngine.MAX_IN_FLIGHT, blockSamples + 2 * MARGIN)
    private val memory = FloatArray(memoryFloats)
    private var fresh = true

    /** 从 [window] 里取出本块输出那一段时间（从 [start] 起）的麦克风声，前后各多 50 ms 供判断。 */
    fun capture(window: FloatArray, start: Int): FloatArray {
        val slot = voices.next()
        System.arraycopy(window, start - MARGIN, slot, 0, slot.size)
        return slot
    }

    /** 混合一块。混进坏样本的那一块保持模型原样，状态从头来过。 */
    fun blend(block: FloatArray, following: FloatArray, followingStart: Int, voice: FloatArray, open: Boolean) {
        val from = System.nanoTime()
        val result = UvbKernel.nativeBlend(block, following, followingStart, voice, memory, fresh, open)
        fresh = result < 0
        stats.add(result, System.nanoTime() - from)
    }

    /** 这一块是静音：下一块不承接更早的声音。 */
    fun silence() {
        fresh = true
    }

    companion object {
        /** 判断一块要多看的前后各 50 ms（与内核的 kMargin 相同）；后 50 ms 正好是引擎本来就有的前视。 */
        const val MARGIN = 2_400

        /** 开发者 A/B 开关，下一块生效。 */
        @Volatile var enabled = false

        /** 试过但没能启用；开关界面据此如实显示。 */
        @Volatile var unavailable = false
            private set

        /** 建不起来（库加载失败、自检没过）时为 null：声音照旧全部用模型的，原因写进诊断报告。 */
        fun create(
            blockSamples: Int,
            stats: UvbStats,
            load: () -> Unit = { System.loadLibrary("whale_dsp") },
        ): UvbBlend? {
            var made: UvbBlend? = null
            val failure = try {
                load()
                val size = UvbKernel.nativeMemoryFloats(blockSamples)
                when {
                    size <= 0 -> "块长 $blockSamples 不支持"
                    !worksOnAShortNoise() -> "自检没过"
                    else -> {
                        made = UvbBlend(blockSamples, size, stats)
                        null
                    }
                }
            } catch (t: Throwable) {
                "C++ 库不可用：${t.javaClass.simpleName}"
            }
            unavailable = failure != null
            stats.failure = failure
            return made
        }

        /** 前半安静、后半是一段噪声：安静处必须原样，噪声处必须换过，而且不出坏样本。 */
        private fun worksOnAShortNoise(): Boolean {
            var x = 1
            fun noise(): Float {
                x = x * 1_103_515_245 + 12_345
                return ((x ushr 8) and 0xFFFF) / 65_536f - 0.5f
            }
            val block = FloatArray(SELF_CHECK) { 0.1f * noise() }
            val voice = FloatArray(SELF_CHECK + 2 * MARGIN) { if (it < MARGIN + SELF_CHECK / 2) 0f else 0.2f * noise() }
            val output = block.copyOf()
            val memory = FloatArray(UvbKernel.nativeMemoryFloats(SELF_CHECK))
            val result = UvbKernel.nativeBlend(output, FloatArray(SELF_CHECK), 0, voice, memory, true, true)
            val quiet = SELF_CHECK / 4
            return result > 0 && output.all { it.isFinite() && abs(it) <= 1f } &&
                (0 until quiet).all { output[it] == block[it] } &&
                (SELF_CHECK - quiet until SELF_CHECK).any { output[it] != block[it] }
        }

        private const val SELF_CHECK = 9_600
    }
}

/** 本次变声里 UVB 实际做了多少、花了多久：合成线程写，报告生成时读。 */
internal class UvbStats {
    @Volatile private var blocks = 0L
    @Volatile private var consonantHops = 0L
    @Volatile private var breathHops = 0L
    @Volatile private var limitedBlocks = 0L
    @Volatile private var rejectedBlocks = 0L
    @Volatile private var totalNanos = 0L
    @Volatile private var worstNanos = 0L

    /** 没能启用的原因；null = 没有出过问题。 */
    @Volatile var failure: String? = null

    fun add(result: Int, nanos: Long) {
        blocks += 1
        totalNanos += nanos
        if (nanos > worstNanos) worstNanos = nanos
        if (result < 0) {
            rejectedBlocks += 1
            return
        }
        consonantHops += result and 0xFF
        breathHops += (result shr 8) and 0xFF
        if (result shr 16 != 0) limitedBlocks += 1
    }

    /** 诊断报告里的一段；这次变声从没用过时为空。 */
    fun describe(): String {
        failure?.let { return "没能启用（$it），全部用模型的声音" }
        if (blocks == 0L) return ""
        val text = String.format(
            Locale.US, "清辅音 %.1f 秒 · 呼吸 %.1f 秒换成真声 · 每块 %.2f ms，最长 %.2f ms",
            consonantHops * HOP_SECONDS, breathHops * HOP_SECONDS, totalNanos / 1e6 / blocks, worstNanos / 1e6,
        )
        return buildString {
            append(text)
            if (limitedBlocks > 0) append(" · 防削波 ").append(limitedBlocks).append(" 块")
            if (rejectedBlocks > 0) append(" · 坏样本跳过 ").append(rejectedBlocks).append(" 块")
        }
    }

    private companion object {
        const val HOP_SECONDS = 0.005
    }
}
