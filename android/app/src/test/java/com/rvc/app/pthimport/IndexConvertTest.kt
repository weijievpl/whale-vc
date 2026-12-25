package com.rvc.app.pthimport

import com.rvc.app.PlainWords
import com.rvc.app.nativeengine.FaissIvfIndex
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory

class IndexConvertTest {
    @Test fun singleVoicePassesThrough() { assertEquals("mira", IndexConvert.pickVoice("any.index", listOf("mira"))) }
    @Test fun longestVoiceMatchWins() { assertEquals("mira_blue", IndexConvert.pickVoice("MIRA_BLUE_v2.index", listOf("mira", "mira_blue"))) }
    @Test fun noMatchAndShortNamesReturnNull() {
        assertNull(IndexConvert.pickVoice("other.index", listOf("mira", "luna")))
        assertNull(IndexConvert.pickVoice("ab.index", listOf("a", "b")))
    }
    @Test fun validIwFlConvertsToAtriidx1() {
        val out = File.createTempFile("atriidx", ".bin")
        try {
            val info = FaissImport.convert(ByteArrayInputStream(iwFl()), out)
            assertEquals(8, info.d); assertEquals(4L, info.ntotal); assertEquals(4, info.kept); assertEquals(1, info.lists)
            assertEquals("ATRIIDX1", String(out.readBytes(), 0, 8, Charsets.US_ASCII)); assertEquals(204L, out.length())
        } finally { out.delete() }
    }
    @Test fun oversizedNlistAndQnAreRejectedBeforeCentroidAllocationForFileAndStream() {
        val bytes = iwFl(d = 768, nlist = 1).copyOf(98).also { b ->
            val le = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            le.putLong(37, 200_000L)
            le.putInt(57, 768)
            le.putLong(90, 153_600_000L)
        }
        val out = File.createTempFile("atriidx-hostile", ".bin")
        val input = File.createTempFile("atriidx-hostile-in", ".index")
        try {
            input.writeBytes(bytes)
            val fileError = assertThrows(IllegalArgumentException::class.java) {
                FaissImport.convert(input, out, maxBytes = 64L * 1024 * 1024)
            }
            assertTrue(fileError.message!!.contains("聚类中心超过"))
            val streamError = assertThrows(IllegalArgumentException::class.java) {
                FaissImport.convert(ByteArrayInputStream(bytes), out, maxBytes = 16L * 1024 * 1024)
            }
            assertTrue(streamError.message!!.contains("聚类中心超过"))
        } finally { out.delete(); input.delete() }
    }

    @Test fun nlistLongThatWouldWrapToSmallIntIsRejected() {
        val bytes = iwFl().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putLong(37, 0x1_0000_0001L) }
        val out = File.createTempFile("atriidx-wrap", ".bin")
        try {
            val error = assertThrows(IllegalArgumentException::class.java) { FaissImport.convert(ByteArrayInputStream(bytes), out) }
            assertTrue(error.message!!.contains("nlist"))
        } finally { out.delete() }
    }

    @Test fun centroidMemoryBudgetIsCheckedBeforeAllocationAndValidIndexStillConverts() {
        val out = File.createTempFile("atriidx-budget", ".bin")
        try {
            val error = assertThrows(IllegalArgumentException::class.java) {
                FaissImport.convert(ByteArrayInputStream(iwFl()), out, maxBytes = 64)
            }
            assertTrue(error.message!!.contains("内存预算"))
            val valid = FaissImport.convert(ByteArrayInputStream(iwFl()), out, maxBytes = 1024 * 1024)
            assertEquals(4, valid.kept)
        } finally { out.delete() }
    }

    @Test fun fileLengthPreflightRejectsTruncatedCentroidsBeforeAllocation() {
        val bytes = iwFl().copyOf(98)
        val input = File.createTempFile("atriidx-truncated", ".index")
        val out = File.createTempFile("atriidx-truncated-out", ".bin")
        try {
            input.writeBytes(bytes)
            val error = assertThrows(IllegalArgumentException::class.java) {
                FaissImport.convert(input, out, maxBytes = 1024 * 1024)
            }
            assertTrue(error.message!!.contains("文件截断"))
        } finally { input.delete(); out.delete() }
    }

    @Test fun nonL2MetricIsRejected() {
        val out = File.createTempFile("atriidx-metric", ".bin")
        try { assertTrue(assertThrows(IllegalArgumentException::class.java) { FaissImport.convert(ByteArrayInputStream(iwFl(metric = 0)), out) }.message!!.contains("L2")) }
        finally { out.delete() }
    }
    @Test fun legacyIvSqFourccIsRejected() {
        val out = File.createTempFile("atriidx-ivsq", ".bin")
        try { assertTrue(assertThrows(IllegalArgumentException::class.java) { FaissImport.convert(ByteArrayInputStream("IvSQ".toByteArray(Charsets.US_ASCII)), out) }.message!!.contains("IvSQ")) }
        finally { out.delete() }
    }

    // ---- T-133：装进角色目录的索引 ----

    private fun inFolder(block: (File) -> Unit) {
        val root = createTempDirectory("index").toFile()
        try { block(File(root, "胡桃 v2·试听")) } finally { root.deleteRecursively() }
    }

    private fun convert(bytes: ByteArray, dir: File, dim: Int = 256): IndexConvert.Result =
        IndexConvert.convert(ByteArrayInputStream(bytes), bytes.size.toLong(), dir, dim)

    @Test fun chineseNamesNeverReachTheIndexFileAndSearchStillFindsTheNearest() = inFolder { dir ->
        val made = convert(iwFl(d = 256, vectors = 16) { v, j -> if (j == v) 1f else 0f }, dir)
        assertEquals("voice_index.bin", made.outputFile.name)
        assertTrue("只用英文字母、数字和下划线", made.outputFile.name.all { it.code in 33..126 })
        assertEquals("放在中文名的角色文件夹里照样读得到", listOf("voice_index.bin"), dir.list()?.toList())
        val index = FaissIvfIndex.load(made.outputFile, 256)
        for (want in listOf(0, 5, 15)) {
            val hit = index.search(FloatArray(256) { if (it == want) 1f else 0f })
            assertEquals(want, hit.indices[0])
            assertEquals(0f, hit.distances[0], 1e-6f)
        }
    }

    @Test fun anIndexThatCannotHelpIsRefusedWithTheReason() = inFolder { dir ->
        fun refusal(bytes: ByteArray, dim: Int) = assertThrows(IndexConvert.Unusable::class.java) { convert(bytes, dir, dim) }.message
        val trained = refusal(iwFl(d = 768, vectors = 0), 768)
        assertTrue(trained, trained!!.contains("是空的") && trained.contains("added_"))
        assertEquals("索引是 v1 的（256 维），模型是 v2 的（768 维），配不上", refusal(iwFl(d = 256), 768))
        assertEquals("索引是 v2 的（768 维），模型是 v1 的（256 维），配不上", refusal(iwFl(d = 768), 256))
        assertEquals("索引是 1024 维的，模型是 v2 的（768 维），配不上", refusal(iwFl(d = 1024), 768))
        val kept = ArrayList<String>()
        PlainWords.keepOriginal = { kept.add(it) }
        val poisoned = try {
            refusal(iwFl(d = 256) { _, _ -> Float.NaN }, 256)
        } finally {
            PlainWords.keepOriginal = {}
        }
        assertEquals("装得下但搜不出东西的也不算数", "这个索引用不了，请换一个", poisoned)
        assertTrue("查到的原因留给诊断报告：$kept", kept.single().contains("搜不到"))
        assertEquals("都不留下文件", 0, dir.list()?.size ?: 0)
    }

    @Test fun aDamagedIndexLeavesNothingBehind() = inFolder { dir ->
        val whole = iwFl(d = 256, vectors = 16)
        assertThrows(IllegalArgumentException::class.java) { convert(whole.copyOf(whole.size - 500), dir) }
        assertThrows(IllegalArgumentException::class.java) { convert("not an index at all, just text".toByteArray(), dir) }
        assertThrows("太短的也说得出原因，不是崩溃", IllegalArgumentException::class.java) { convert(ByteArray(3), dir) }
        assertEquals(0, dir.list()?.size ?: 0)
    }

    @Test fun theFirstBytesAreEnoughToJudgeAnIndex() {
        val head = checkNotNull(FaissImport.peek(ByteArrayInputStream(iwFl(d = 768, vectors = 12))))
        assertEquals(listOf<Any>(true, 768, 12L), listOf(head.known, head.d, head.vectors))
        assertFalse("读不懂的种类不下结论", checkNotNull(FaissImport.peek(ByteArrayInputStream("IxPQ".toByteArray() + ByteArray(40)))).known)
        assertNull(FaissImport.peek(ByteArrayInputStream(ByteArray(15))))
        assertNull(IndexConvert.mismatch(256, 1, 256))
    }

    private fun iwFl(d: Int = 8, vectors: Int = 4, metric: Int = 1, nlist: Int = 1, at: ((Int, Int) -> Float)? = null): ByteArray =
        FaissFixture.iwFl(d, vectors, metric, nlist, at = at)
}
