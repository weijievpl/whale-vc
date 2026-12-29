/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

/**
 * T-205：交出去之前最后一道兜底：样本不超过 -1 dBFS（纯 JVM，播放线程上用，零分配）。
 * 前面各级都收过一遍，平时一个样本都不会碰；只有重采样的过冲、叠上去的底噪这类才走到这里，超了就停在上限，不再弯第二次。
 */
internal object OutputGuard {
    const val CEILING = PlaybackKneeLimiter.CEILING

    /** 换成 16 位整数的上限，正负一样。 */
    const val CEILING_PCM16 = 29_203

    fun capInPlace(buffer: FloatArray, length: Int) {
        for (i in 0 until length.coerceIn(0, buffer.size)) {
            val v = buffer[i]
            if (v > CEILING) buffer[i] = CEILING else if (v < -CEILING) buffer[i] = -CEILING
        }
    }

    /** 给注入流叠底噪之后：四舍五入，再停在上限。 */
    fun toPcm16(v: Float): Short = when {
        v >= CEILING_PCM16 -> CEILING_PCM16.toShort()
        v <= -CEILING_PCM16 -> (-CEILING_PCM16).toShort()
        else -> Math.round(v).toShort()
    }
}
