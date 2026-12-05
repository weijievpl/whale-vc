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

    @Test
    fun `copies across multiple buffer blocks`() {
        val block = 64 * 1024
        val data = ByteArray(block * 3 + 100) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        BoundedStreams.copyBounded(ByteArrayInputStream(data), out, data.size.toLong(), "limit")
        assertArrayEquals(data, out.toByteArray())
    }

    @Test
    fun `over limit across blocks throws with message`() {
        val block = 64 * 1024
        val data = ByteArray(block * 3 + 1)
        val out = ByteArrayOutputStream()
        val e = runCatching {
            BoundedStreams.copyBounded(ByteArrayInputStream(data), out, (block * 3).toLong(), "头像文件超过 32 MiB 上限")
        }.exceptionOrNull()
        org.junit.Assert.assertTrue(e is IllegalArgumentException)
        org.junit.Assert.assertTrue(e!!.message!!.contains("32 MiB"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `negative limit rejected`() {
        BoundedStreams.copyBounded(ByteArrayInputStream(ByteArray(1)), ByteArrayOutputStream(), -1, "x")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `copy with zero limit rejected`() {
        BoundedStreams.copyBounded(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream(), 0, "x")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `copy with negative limit rejected`() {
        BoundedStreams.copyBounded(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream(), -5, "x")
    }
}
