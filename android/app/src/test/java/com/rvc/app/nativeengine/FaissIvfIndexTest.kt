package com.rvc.app.nativeengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ATRIIDX1 索引的加载与检索单测（FaissIvfIndex）。
 *
 * 文件格式（小端）：char[8] "ATRIIDX1" + int32 nlist,d,ntotal
 *   + int32 starts[nlist+1] + float32 centroids[nlist*d]
 *   + int32 ids[ntotal] + float32 vectors[ntotal*d]
 * 加载会校验：文件长度 == 20 + 4*((nlist+ntotal)*(d+1)+1)、starts 首 0 末 ntotal 且单调、ids 全部落在 [0,ntotal)。
 */
class FaissIvfIndexTest {

    private fun writeIndex(
        file: File,
        magic: String = "ATRIIDX1",
        nlist: Int,
        d: Int,
        ntotal: Int,
        starts: IntArray,
        centroids: FloatArray,
        ids: IntArray,
        vectors: FloatArray,
    ) {
        val words = starts.size + centroids.size + ids.size + vectors.size
        val buf = ByteBuffer.allocate(20 + 4 * words).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(magic.toByteArray(Charsets.US_ASCII))
        buf.putInt(nlist)
        buf.putInt(d)
        buf.putInt(ntotal)
        starts.forEach { buf.putInt(it) }
        centroids.forEach { buf.putFloat(it) }
        ids.forEach { buf.putInt(it) }
        vectors.forEach { buf.putFloat(it) }
        file.writeBytes(buf.array())
    }

    private fun tempIndex(prefix: String): File = File.createTempFile(prefix, ".bin")

    @Test
    fun `load roundtrip keeps header fields and checks expected dim`() {
        val f = tempIndex("atriidx-ok")
        try {
            writeIndex(
                f, nlist = 2, d = 4, ntotal = 8,
                starts = intArrayOf(0, 4, 8),
                centroids = FloatArray(8) { it.toFloat() },
                ids = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7),
                vectors = FloatArray(32) { it.toFloat() },
            )
            val idx = FaissIvfIndex.load(f)
            assertEquals(2, idx.nlist)
            assertEquals(4, idx.d)
            assertEquals(8, idx.ntotal)
            assertEquals(8, FaissIvfIndex.load(f, expectedDim = 4).ntotal)
            assertThrows(IllegalArgumentException::class.java) {
                FaissIvfIndex.load(f, expectedDim = 8)
            }
        } finally {
            f.delete()
        }
    }

    @Test
    fun `load rejects a wrong magic`() {
        val f = tempIndex("atriidx-magic")
        try {
            writeIndex(
                f, magic = "ATRIIDX2", nlist = 1, d = 2, ntotal = 2,
                starts = intArrayOf(0, 2),
                centroids = floatArrayOf(0f, 0f),
                ids = intArrayOf(0, 1),
                vectors = floatArrayOf(1f, 0f, 3f, 0f),
            )
            val ex = assertThrows(IllegalArgumentException::class.java) { FaissIvfIndex.load(f) }
            assertTrue(ex.message.orEmpty(), ex.message.orEmpty().contains("ATRIIDX1"))
        } finally {
            f.delete()
        }
    }

    @Test
    fun `load rejects invalid starts`() {
        val cases = listOf(
            intArrayOf(1, 2, 4), // 首 != 0
            intArrayOf(0, 2, 3), // 末 != ntotal
            intArrayOf(0, 3, 2), // 非单调且末 != ntotal
        )
        for (starts in cases) {
            val f = tempIndex("atriidx-starts")
            try {
                writeIndex(
                    f, nlist = 2, d = 2, ntotal = 4, starts = starts,
                    centroids = FloatArray(4),
                    ids = intArrayOf(0, 1, 2, 3),
                    vectors = FloatArray(8),
                )
                val ex = assertThrows(IllegalArgumentException::class.java) { FaissIvfIndex.load(f) }
                assertTrue("starts=${starts.joinToString()}", ex.message.orEmpty().contains("倒排表"))
            } finally {
                f.delete()
            }
        }
    }

    @Test
    fun `load rejects out of range vector ids`() {
        val f = tempIndex("atriidx-ids")
        try {
            writeIndex(
                f, nlist = 1, d = 2, ntotal = 2,
                starts = intArrayOf(0, 2),
                centroids = FloatArray(2),
                ids = intArrayOf(0, 2), // 2 >= ntotal
                vectors = FloatArray(4),
            )
            val ex = assertThrows(IllegalArgumentException::class.java) { FaissIvfIndex.load(f) }
            assertTrue(ex.message.orEmpty(), ex.message.orEmpty().contains("编号"))
        } finally {
            f.delete()
        }
    }

    @Test
    fun `search returns the exact match first and pads with minus one`() {
        val f = tempIndex("atriidx-search")
        try {
            writeIndex(
                f, nlist = 1, d = 2, ntotal = 2,
                starts = intArrayOf(0, 2),
                centroids = floatArrayOf(0f, 0f),
                ids = intArrayOf(0, 1),
                vectors = floatArrayOf(1f, 0f, 3f, 0f),
            )
            val idx = FaissIvfIndex.load(f)
            val r = idx.search(floatArrayOf(1f, 0f))
            assertEquals(0, r.indices[0])
            assertEquals(0.0, r.distances[0].toDouble(), 1e-5)
            assertEquals(1, r.indices[1])
            assertEquals(4.0, r.distances[1].toDouble(), 1e-5)
            for (i in 2 until 8) {
                assertEquals(-1, r.indices[i])
                assertEquals(Float.MAX_VALUE.toDouble(), r.distances[i].toDouble(), 0.0)
            }
        } finally {
            f.delete()
        }
    }

    @Test
    fun `mix honours index rate zero and one`() {
        val f = tempIndex("atriidx-mix")
        try {
            writeIndex(
                f, nlist = 1, d = 1, ntotal = 2,
                starts = intArrayOf(0, 2),
                centroids = floatArrayOf(0f),
                ids = intArrayOf(0, 1),
                vectors = floatArrayOf(0f, 2f),
            )
            val idx = FaissIvfIndex.load(f)
            fun mixed(rate: Float) = floatArrayOf(0.5f).also { idx.mixRows(it, 0, 1, floatArrayOf(rate)) }[0].toDouble()

            assertEquals(0.5, mixed(0f), 0.0)

            // dist0 = 0.25, dist1 = 2.25 => w = (1/d)^2 = 16 / 0.19753…
            val w1 = 1.0 / (2.25 * 2.25)
            val expected = 2.0 * w1 / (16.0 + w1)
            assertEquals(expected, mixed(1f), 1e-4)
        } finally {
            f.delete()
        }
    }
}
