package com.rvc.app

import java.io.ByteArrayInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class BoundedStreamsUpToTest {
    @Test
    fun `reads only the first max bytes`() {
        val data = ByteArray(10_000) { (it % 251).toByte() }
        val out = BoundedStreams.readUpTo(ByteArrayInputStream(data), 4096)
        assertEquals(4096, out.size)
        assertArrayEquals(data.copyOf(4096), out)
    }

    @Test
    fun `short stream returns all`() {
        val data = ByteArray(10) { it.toByte() }
        assertArrayEquals(data, BoundedStreams.readUpTo(ByteArrayInputStream(data), 4096))
    }

    @Test
    fun `empty stream returns empty`() {
        assertEquals(0, BoundedStreams.readUpTo(ByteArrayInputStream(ByteArray(0)), 10).size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `zero max rejected`() {
        BoundedStreams.readUpTo(ByteArrayInputStream(ByteArray(0)), 0)
    }
}
