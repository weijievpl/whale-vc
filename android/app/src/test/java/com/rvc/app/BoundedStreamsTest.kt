package com.rvc.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class BoundedStreamsTest {
    @Test
    fun `copies exactly at limit`() {
        val data = ByteArray(1024) { it.toByte() }
        val out = ByteArrayOutputStream()
        BoundedStreams.copyBounded(ByteArrayInputStream(data), out, 1024, "too big")
        assertArrayEquals(data, out.toByteArray())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `throws when exceeding limit`() {
        val out = ByteArrayOutputStream()
        BoundedStreams.copyBounded(ByteArrayInputStream(ByteArray(1025)), out, 1024, "头像文件超过上限")
    }

    @Test
    fun `empty stream is fine`() {
        val out = ByteArrayOutputStream()
        BoundedStreams.copyBounded(ByteArrayInputStream(ByteArray(0)), out, 1024, "x")
        assertEquals(0, out.size())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `non-positive limit rejected`() {
        BoundedStreams.copyBounded(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream(), 0, "x")
    }
}
