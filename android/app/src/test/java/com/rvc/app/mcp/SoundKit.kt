/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/** 单测用的声音：都是算出来的，没有任何人的录音。 */
internal object SoundKit {
    fun tone(hz: Double, seconds: Double, rate: Int, level: Double = 0.5) = FloatArray((seconds * rate).roundToInt()) { (level * sin(2 * PI * hz * it / rate)).toFloat() }

    /** 有泛音的一声，量得出音高。 */
    fun hum(hz: Double, seconds: Double, rate: Int, level: Double = 0.2) =
        FloatArray((seconds * rate).roundToInt()) { i -> (1..6).sumOf { k -> level / k * sin(2 * PI * hz * k * i / rate) }.toFloat() }

    /** 双声道的 [pcm] 要左右左右交错好。 */
    fun wav(pcm: FloatArray, rate: Int, channels: Int = 1): ByteArray {
        val data = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (x in pcm) data.putShort((x * 32_768f).roundToInt().coerceIn(-32_768, 32_767).toShort())
        return riff("fmt " to format(rate, channels), "data" to data.array())
    }

    fun format(rate: Int, channels: Int = 1, bits: Int = 16, kind: Int = 1): ByteArray = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        .putShort(kind.toShort()).putShort(channels.toShort()).putInt(rate).putInt(rate * channels * bits / 8).putShort((channels * bits / 8).toShort()).putShort(bits.toShort()).array()

    fun riff(vararg chunks: Pair<String, ByteArray>): ByteArray {
        val body = ByteArrayOutputStream()
        body.write("WAVE".toByteArray())
        for ((name, data) in chunks) {
            body.write(name.toByteArray())
            body.write(size(data.size))
            body.write(data)
            if (data.size % 2 == 1) body.write(0)
        }
        return "RIFF".toByteArray() + size(body.size()) + body.toByteArray()
    }

    private fun size(n: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
}
