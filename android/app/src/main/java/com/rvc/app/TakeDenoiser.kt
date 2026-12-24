/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.GtcrnDenoiser
import java.io.File
import kotlin.math.min

/**
 * 把录好的一段 48 kHz 声音过一遍实时变声的降噪：长度不变，出来的和进去的对在同一时刻。
 * 每次自己建一份，用完就关，不碰混音总线上正在用的那一份；较慢，只在后台线程上调用。
 */
internal object TakeDenoiser {
    /** AI 档没有模型或跑不起来时退回轻度，和实时变声一样；轻度也不行就原样返回。 */
    fun clean(level: DenoiseLevel, aiModel: File?, take: FloatArray): FloatArray {
        if (level == DenoiseLevel.OFF) return take
        val smart = if (level == DenoiseLevel.AI && aiModel != null) runCatching { ai(aiModel, take) }.getOrNull() else null
        return smart ?: runCatching { light(take) }.getOrNull() ?: take
    }

    private fun ai(model: File, take: FloatArray): FloatArray? = GtcrnDenoiser(model).use { net ->
        inStep(take, GtcrnDenoiser.LATENCY_SAMPLES) { input, output -> if (net.process48k(input, output, input.size)) input.size else -1 }
    }

    private fun light(take: FloatArray): FloatArray? {
        val net = RNNoiseDenoiser()
        if (!net.create()) return null
        return try {
            inStep(take, RNNoiseDenoiser.LATENCY_SAMPLES) { input, output -> net.process(input, output) }
        } finally {
            net.destroy()
        }
    }

    /**
     * 降噪器晚 [latency] 个样本才出声：录音后面补零把尾巴推出来，再去掉开头多出来的那一截。
     * [step] 返回这次写出了多少样本；报错（负数）或出不够时返回 null。
     */
    internal fun inStep(take: FloatArray, latency: Int, step: (input: FloatArray, output: FloatArray) -> Int): FloatArray? {
        val late = FloatArray(take.size + latency)
        val input = FloatArray(BLOCK)
        val output = FloatArray(BLOCK * 2)
        var fed = 0
        var made = 0
        // 有的降噪器攒够一帧才出声，多喂一块保证最后一帧也出来。
        repeat((late.size + BLOCK - 1) / BLOCK + 1) {
            input.fill(0f)
            take.copyInto(input, 0, min(fed, take.size), min(fed + BLOCK, take.size))
            fed += BLOCK
            val n = step(input, output)
            if (n < 0) return null
            val keep = min(n, late.size - made)
            output.copyInto(late, made, 0, keep)
            made += keep
        }
        return if (made == late.size) late.copyOfRange(latency, late.size) else null
    }

    private const val BLOCK = 960
}
