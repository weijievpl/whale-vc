/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-235：什么样的 WAV 收、什么样的不收。 */
class WavFactsTest {
    @get:Rule val folder = TemporaryFolder()

    private fun file(bytes: ByteArray): File = folder.newFile().apply { writeBytes(bytes) }
    private fun refused(bytes: ByteArray): String = assertThrows(McpNo::class.java) { WavFacts.of(file(bytes)) }.also { assertEquals(McpNo.ARGUMENT, it.code) }.say
    private val second = SoundKit.tone(200.0, 1.0, 16_000)
    private val data = SoundKit.wav(second, 16_000).drop(44).toByteArray()

    @Test fun anOrdinaryRecordingReadsBackAsItWas() {
        val from = file(SoundKit.wav(second, 16_000))
        val facts = WavFacts.of(from)
        assertEquals(listOf(16_000, 1), listOf(facts.rate, facts.channels))
        assertEquals(1.0, facts.seconds, 0.0)
        assertArrayEquals(second, facts.mono(from), 1f / 32_768)
    }

    @Test fun stereoIsMixedDown() {
        val from = file(SoundKit.wav(FloatArray(32_000) { if (it % 2 == 0) 0.5f else -0.25f }, 16_000, channels = 2))
        val facts = WavFacts.of(from)
        assertEquals(1.0, facts.seconds, 0.0)
        val mono = facts.mono(from)
        assertEquals(16_000, mono.size)
        assertTrue(mono.all { it == 0.125f })
    }

    /** 剪辑软件会在声音前面塞别的段，长度是单数的后面补一个字节；有的把格式写成「看扩展」。 */
    @Test fun extraChunksAndTheLongFormatAreFine() {
        val format = SoundKit.format(16_000)
        assertEquals(1.0, WavFacts.of(file(SoundKit.riff("LIST" to ByteArray(7), "fmt " to format, "fact" to ByteArray(4), "data" to data))).seconds, 0.0)
        fun long(sub: Byte, last: Int = 0x71) = SoundKit.format(16_000, kind = 0xFFFE) + byteArrayOf(22, 0, 16, 0, 4, 0, 0, 0, sub, 0, 0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xAA.toByte(), 0, 0x38, 0x9B.toByte(), last.toByte())
        assertEquals(1.0, WavFacts.of(file(SoundKit.riff("fmt " to long(1), "data" to data))).seconds, 0.0)
        assertTrue("只有开头像，不算", "16 位" in refused(SoundKit.riff("fmt " to long(1, last = 0), "data" to data)))
        assertTrue("扩展里写的是浮点", "16 位" in refused(SoundKit.riff("fmt " to long(3), "data" to data)))
    }

    @Test fun whatIsNotAPlainRecordingIsRefused() {
        assertEquals("文件是空的", refused(ByteArray(0)))
        refused(ByteArray(20))
        refused(ByteArray(4_096) { it.toByte() })
        refused("ID3".toByteArray() + ByteArray(4_096))
        for (format in listOf(SoundKit.format(16_000, bits = 24), SoundKit.format(16_000, bits = 32, kind = 3), SoundKit.format(16_000, bits = 8))) assertTrue("16 位" in refused(SoundKit.riff("fmt " to format, "data" to data)))
        refused(SoundKit.riff("fmt " to SoundKit.format(16_000, channels = 3), "data" to data))
        refused(SoundKit.riff("fmt " to SoundKit.format(16_000, channels = 0), "data" to data))
        refused(SoundKit.riff("fmt " to SoundKit.format(0), "data" to data))
        refused(SoundKit.riff("fmt " to SoundKit.format(44_099), "data" to data))
        refused(SoundKit.riff("data" to data, "fmt " to SoundKit.format(16_000)))
        refused(SoundKit.riff("fmt " to SoundKit.format(16_000)))
        refused(SoundKit.riff("fmt " to SoundKit.format(16_000), "data" to ByteArray(0)))
        refused(SoundKit.riff("fmt " to SoundKit.format(16_000), "data" to ByteArray(16_001)))
    }

    /** 文件头里写的长度是对方说的，不能照着它去读、去占内存。 */
    @Test fun aHeaderThatLiesAboutItsLengthIsRefused() {
        val fine = SoundKit.wav(second, 16_000)
        refused(fine.copyOf(fine.size - 10))
        refused(fine.copyOf().also { for (i in 40..43) it[i] = -1 })
        refused(fine.copyOf().also { for (i in 4..7) it[i] = -1 })
        refused(fine.copyOf().also { for (i in 16..19) it[i] = -1 })
    }

    @Test fun lengthIsKeptBetweenHalfASecondAndAMinute() {
        fun seconds(n: Double) = SoundKit.wav(FloatArray((n * 8_000).toInt()), 8_000)
        assertEquals(60.0, WavFacts.of(file(seconds(60.0))).seconds, 0.0)
        assertTrue("太长" in refused(seconds(60.5)))
        assertTrue("太短" in refused(seconds(0.4)))
    }
}
