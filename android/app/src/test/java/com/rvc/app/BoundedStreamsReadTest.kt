package com.rvc.app

import java.io.ByteArrayInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class BoundedStreamsReadTest {
    @Test
    fun `reads exactly at limit`() {
        val data = ByteArray(9000) { (it % 251).toByte() }
        val out = BoundedStreams.readBounded(ByteArrayInputStream(data), data.size, "too big")
        assertArrayEquals(data, out)
    }

    @Test
    fun `empty stream returns empty array`() {
        assertEquals(0, BoundedStreams.readBounded(ByteArrayInputStream(ByteArray(0)), 10, "x").size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `over limit throws`() {
        BoundedStreams.readBounded(ByteArrayInputStream(ByteArray(11)), 10, "manifest.json 超过 1 KiB 限制")
    }

    @Test
    fun `over limit message propagates`() {
        val e = runCatching {
            BoundedStreams.readBounded(ByteArrayInputStream(ByteArray(11)), 10, "manifest.json 超过 1 KiB 限制")
        }.exceptionOrNull()
        org.junit.Assert.assertTrue(e is IllegalArgumentException && e.message!!.contains("1 KiB"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `zero limit rejected`() {
        BoundedStreams.readBounded(ByteArrayInputStream(ByteArray(0)), 0, "x")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `negative limit rejected`() {
        BoundedStreams.readBounded(ByteArrayInputStream(ByteArray(0)), -1, "x")
    }
}
