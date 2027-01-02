/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 一段 WAV 的底细（纯 JVM）。只收 16 位 PCM、单声道或双声道；文件头写得比真的长、写得不通的整个不收。 */
internal class WavFacts private constructor(val rate: Int, val channels: Int, private val dataAt: Long, val frames: Long) {
    val seconds: Double get() = frames.toDouble() / rate

    /** 读成单声道，-1 到 1。 */
    fun mono(file: File): FloatArray = RandomAccessFile(file, "r").use { from ->
        from.seek(dataAt)
        val out = FloatArray(frames.toInt())
        val step = channels * 2
        val bytes = ByteArray(step * 8_192)
        var at = 0
        while (at < out.size) {
            val n = minOf(8_192, out.size - at)
            from.readFully(bytes, 0, n * step)
            val samples = ByteBuffer.wrap(bytes, 0, n * step).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            for (i in 0 until n) {
                var sum = 0
                for (c in 0 until channels) sum += samples.get(i * channels + c)
                out[at + i] = sum / (32_768f * channels)
            }
            at += n
        }
        out
    }

    companion object {
        const val LONGEST_SECONDS = 60
        private const val SHORTEST_SECONDS = 0.5

        /** 录音机和剪辑软件会用的那几种；稀奇的采样率不收，免得量音高时要现凑一大张表。 */
        private val RATES = setOf(8_000, 11_025, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000, 88_200, 96_000)

        /** 扩展写法里表示「普通 PCM」的那 16 个字节。 */
        private val PCM = byteArrayOf(1, 0, 0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xAA.toByte(), 0, 0x38, 0x9B.toByte(), 0x71)

        /** 声音后面多出来的东西不看也不算错：有的录音软件会在末尾添自己的一段。[slack] 是长短放宽几秒，量自己转出来的结果时用。 */
        fun of(file: File, slack: Double = 0.0): WavFacts = RandomAccessFile(file, "r").use { from ->
            val length = from.length()
            if (length == 0L) throw no("文件是空的")
            if (length < 44) throw no("不是完整的 WAV")
            fun bytes(at: Long, n: Int): ByteBuffer {
                if (at + n > length) throw no("WAV 没传完整")
                from.seek(at)
                return ByteBuffer.wrap(ByteArray(n).also { from.readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)
            }
            fun ByteBuffer.tag(at: Int) = String(array(), at, 4, Charsets.ISO_8859_1)
            fun ByteBuffer.size(at: Int) = getInt(at).toLong() and 0xFFFF_FFFFL

            val riff = bytes(0, 12)
            if (riff.tag(0) != "RIFF" || riff.tag(8) != "WAVE") throw no("不是 WAV 文件")
            val end = riff.size(4) + 8
            if (end > length) throw no("WAV 没传完整，或者文件头里的长度写错了")
            var rate = 0
            var channels = 0
            var at = 12L
            while (at + 8 <= end) {
                val chunk = bytes(at, 8)
                val size = chunk.size(4)
                val body = at + 8
                when (chunk.tag(0)) {
                    "fmt " -> {
                        if (channels != 0 || size !in 16L..256L) throw no("WAV 文件头不对")
                        val f = bytes(body, size.toInt())
                        val kind = f.getShort(0).toInt() and 0xFFFF
                        // 0xFFFE 是「看后面」：真正的格式写在扩展的那一段里。
                        val pcm = kind == 1 || kind == 0xFFFE && size >= 40 && f.array().copyOfRange(24, 40).contentEquals(PCM)
                        if (!pcm || f.getShort(14).toInt() != 16) throw no("要 16 位 PCM 的 WAV，别的先转换一下")
                        channels = f.getShort(2).toInt()
                        rate = f.getInt(4)
                        if (channels !in 1..2) throw no("要单声道或者双声道")
                        if (rate !in RATES) throw no("采样率只收这几种：${RATES.joinToString("、")}")
                        if (f.getShort(12).toInt() != channels * 2) throw no("WAV 文件头不对")
                    }
                    "data" -> {
                        if (channels == 0) throw no("WAV 文件头不对")
                        if (size == 0L || size % (channels * 2) != 0L || body + size > end) throw no("WAV 里的声音不完整")
                        val found = WavFacts(rate, channels, body, size / (channels * 2))
                        if (found.seconds > LONGEST_SECONDS + 0.05 + slack) throw no("太长了，最多 $LONGEST_SECONDS 秒")
                        if (found.seconds < SHORTEST_SECONDS - slack) throw no("太短了，至少半秒")
                        return found
                    }
                }
                at = body + size + (size and 1)
            }
            throw no("WAV 里没有声音")
        }

        private fun no(why: String) = McpNo(McpNo.ARGUMENT, why)
    }
}
