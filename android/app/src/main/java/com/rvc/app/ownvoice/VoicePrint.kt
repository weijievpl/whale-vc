/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import kotlin.math.sqrt

/** 跑一次模型：148×80 的谱进，192 个数出。要么写满，要么抛错。 */
internal fun interface SpeakerNet {
    fun run(features: FloatArray, embedding: FloatArray)
}

/** T-220：1.5 秒声音（16 kHz）→ 一个长度为 1 的方向。缓冲建好就不再分配，只许一条线程用，用完要关。 */
internal class VoicePrint(private val front: KaldiFront, private val net: SpeakerNet) : AutoCloseable {
    constructor(net: SpeakerNet) : this(KaldiFront(), net)

    private val features = FloatArray(KaldiFbank.FRAMES * KaldiFbank.BINS)

    /** 写进 [out]；算出来的东西不能用（有不正常的数，或者几乎是零）时返回 false。 */
    fun of(pcm16: FloatArray, from: Int, out: FloatArray): Boolean {
        front.into(pcm16, from, features)
        net.run(features, out)
        return toUnit(out)
    }

    /** 用完就擦掉，内存里不留声谱。模型由开它的人关。 */
    override fun close() {
        features.fill(0f)
        front.close()
    }

    companion object {
        const val SIZE = 192
        private const val TINY = 1e-6

        fun toUnit(v: FloatArray): Boolean {
            var sum = 0.0
            for (x in v) sum += x.toDouble() * x
            val norm = sqrt(sum)
            if (!norm.isFinite() || norm < TINY) return false
            for (i in v.indices) v[i] = (v[i] / norm).toFloat()
            return true
        }

        fun likeness(a: FloatArray, b: FloatArray): Float {
            var sum = 0.0
            for (i in a.indices) sum += a[i].toDouble() * b[i]
            return sum.toFloat()
        }
    }
}
