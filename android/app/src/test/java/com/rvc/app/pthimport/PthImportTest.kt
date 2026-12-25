package com.rvc.app.pthimport

import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PthImportTest {
    private fun leInt(value: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
    private fun unicode(value: String): ByteArray = byteArrayOf(0x58) + leInt(value.toByteArray().size) + value.toByteArray()
    private fun intOpcode(value: Int): ByteArray = if (value in 0..255) byteArrayOf(0x4b, value.toByte()) else byteArrayOf(0x4a) + leInt(value)

    /** Minimal pickle protocol 2 root dict, enough for PthImport.info(). */
    private fun pickle(version: String? = "v2", srString: String? = null, configLast: Int? = 40000, f0: Int? = null): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x80.toByte(), 2, 0x7d)) // PROTO 2, EMPTY_DICT
        if (version != null) { out.write(unicode("version")); out.write(unicode(version)); out.write(0x73) }
        if (srString != null) { out.write(unicode("sr")); out.write(unicode(srString)); out.write(0x73) }
        if (configLast != null) {
            out.write(unicode("config")); out.write(0x5d); out.write(0x28)
            repeat(12) { out.write(intOpcode(it)) }
            out.write(intOpcode(configLast)); out.write(0x65); out.write(0x73)
        }
        if (f0 != null) { out.write(unicode("f0")); out.write(intOpcode(f0)); out.write(0x73) }
        out.write(0x2e)
        return out.toByteArray()
    }

    private fun zip(entries: Map<String, ByteArray>): File {
        val f = File.createTempFile("synthetic-pth", ".zip")
        ZipOutputStream(f.outputStream()).use { z -> entries.forEach { (name, bytes) ->
            z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry()
        } }
        return f
    }
    private fun model(pkl: ByteArray = pickle()): File = zip(mapOf("archive/data.pkl" to pkl, "archive/data/0" to ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(1f).array()))
    private fun info(file: File) = PthImport.openPth(file).use { PthImport.info(it) }

    @Test fun batchedMinMaxMatchesScalarReferenceAcrossChunks() {
        val values = FloatArray(20003) { ((it * 37) % 1009 - 500) / 7f }
        val expectedMin = values.minOrNull()!!; val expectedMax = values.maxOrNull()!!
        val result = PthImport.minMax(java.nio.FloatBuffer.wrap(values), FloatArray(8192))
        assertEquals(expectedMin, result.first, 0f); assertEquals(expectedMax, result.second, 0f)
    }
    @Test fun batchedMinMaxHonorsBufferPositionAndLimit() {
        val b = java.nio.FloatBuffer.wrap(floatArrayOf(99f, -2f, 7f, 88f))
        b.position(1); b.limit(3)
        assertEquals(-2f to 7f, PthImport.minMax(b, FloatArray(1)))
        assertEquals(3, b.position())
    }
    @Test fun batchedMinMaxHandlesSingleElement() {
        assertEquals(3.5f to 3.5f, PthImport.minMax(java.nio.FloatBuffer.wrap(floatArrayOf(3.5f))))
    }
    @Test fun batchedMinMaxEmptyBufferReturnsFiniteZeroRange() {
        assertEquals(0f to 0f, PthImport.minMax(java.nio.FloatBuffer.allocate(0)))
    }
    @Test fun batchedMinMaxAcceptsExactScratchChunk() {
        val values = FloatArray(8192) { if (it == 0) -17f else if (it == 8191) 23f else it.toFloat() }
        assertEquals(-17f to 8190f, PthImport.minMax(java.nio.FloatBuffer.wrap(values)))
    }

    @Test fun openPthParsesV2FortyKhz() { val f = model(pickle(version = "v2", configLast = 40000)); try { val i = info(f); assertEquals("v2", i.version); assertEquals(40000, i.sr) } finally { f.delete() } }
    @Test fun missingVersionWithStringSrDefaultsToV1ThirtyTwoKhz() { val f = model(pickle(version = null, srString = "32k", configLast = null)); try { val i = info(f); assertEquals("v1", i.version); assertEquals(32000, i.sr) } finally { f.delete() } }
    @Test fun configLastNumericSupportsFortyEightKhz() { val f = model(pickle(configLast = 48000)); try { assertEquals(48000, info(f).sr) } finally { f.delete() } }
    @Test fun missingF0DefaultsToOneAndIsAdmissible() { val f = model(pickle(f0 = null)); try { val i = info(f); assertEquals(1, i.f0); assertNull(PthConvert.checkAdmissible(i)) } finally { f.delete() } }
    @Test fun f0ZeroIsAdmissible() { val f = model(pickle(f0 = 0)); try { val i = info(f); assertEquals(0, i.f0); assertNull(PthConvert.checkAdmissible(i)) } finally { f.delete() } }
    @Test fun versionThreeRejected() { val f = model(pickle(version = "v3")); try { assertEquals("这个模型是 RVC v3 的，鲸变只认 v1 / v2，用不了", PthConvert.checkAdmissible(info(f))) } finally { f.delete() } }
    @Test fun twentyTwoKhzRejected() { val f = model(pickle(configLast = 22050)); try { assertEquals("这个模型是 22050 Hz 的，鲸变只认 32k / 40k / 48k，用不了", PthConvert.checkAdmissible(info(f))) } finally { f.delete() } }
    @Test fun nonPkMagicRejected() { val f = File.createTempFile("not-pth", ".bin"); try { f.writeBytes(byteArrayOf(1, 2, 3)); assertThrows(IllegalArgumentException::class.java) { PthImport.openPth(f) } } finally { f.delete() } }
    @Test fun missingDataPklRejected() { val f = zip(mapOf("archive/data/0" to byteArrayOf(1))); try { assertThrows(IllegalArgumentException::class.java) { PthImport.openPth(f) } } finally { f.delete() } }
    @Test fun unknownPickleOpcodeRejected() { val f = model(byteArrayOf(0x80.toByte(), 2, 0, 0x2e)); try { assertThrows(IllegalArgumentException::class.java) { PthImport.openPth(f) } } finally { f.delete() } }
    @Test fun oversizedDataPklDirectoryEntryRejectedBeforeRead() {
        val f = model(); try {
            val bytes = f.readBytes(); val sig = byteArrayOf(0x50, 0x4b, 0x01, 0x02); val cd = bytes.indices.first { i -> i + 4 <= bytes.size && (0..3).all { bytes[i + it] == sig[it] } }
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(cd + 24, 64 * 1024 * 1024 + 1); f.writeBytes(bytes)
            assertTrue(assertThrows(IllegalArgumentException::class.java) { PthImport.openPth(f) }.message!!.contains("64 MiB"))
        } finally { f.delete() }
    }
    @Test fun pthImportRejectsForgedDeflateExpansion() {
        val f = zip(mapOf("archive/data.pkl" to ByteArray(256 * 1024)))
        try {
            val bytes = f.readBytes(); val cd = bytes.indices.first { i ->
                i + 4 <= bytes.size && bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4b.toByte() &&
                    bytes[i + 2] == 0x01.toByte() && bytes[i + 3] == 0x02.toByte()
            }
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(cd + 24, 16); f.writeBytes(bytes)
            val error = assertThrows(IllegalArgumentException::class.java) { PthImport.openPth(f) }
            assertTrue(error.message!!.contains("超过"))
        } finally { f.delete() }
    }

    @Test fun parsesAllPlanRowTypesAndRejectsMalformedLine() {
        val p = PthImport.parsePlan("R\tw\tw\tcopy\t2,2\nW\tw\t1\nB\tb\tact\tw\nA\ta\nF\tb")
        assertEquals(listOf('R', 'W', 'B', 'A', 'F'), p.rows.map { it.kind })
        assertThrows(IllegalArgumentException::class.java) { PthImport.parsePlan("R\tw") }
    }
    @Test fun weightNormFoldsKnownVector() {
        val f = zip(mapOf("arc/data/0" to floats(10f), "arc/data/1" to floats(3f, 4f)))
        try {
            val tensors = mapOf("w_g" to tensor("0", intArrayOf(1)), "w_v" to tensor("1", intArrayOf(1, 2)))
            val p = PthImport.Pth(MiniZip(f), mapOf("weight" to tensors), "arc/")
            var actual: FloatArray? = null
            PthImport.weightsToSink(p, PthImport.parsePlan("R\tw\tw\twn\t2")) { _, data, _ -> actual = data }
            assertArrayEquals(floatArrayOf(6f, 8f), actual!!, 1e-5f)
        } finally { f.delete() }
    }
    @Test fun transposeAndRow0ProduceExpectedValues() {
        val f = zip(mapOf("arc/data/0" to floats(1f, 2f, 3f, 4f, 5f, 6f), "arc/data/1" to floats(7f, 8f, 9f, 10f, 11f, 12f)))
        try {
            val p = PthImport.Pth(MiniZip(f), mapOf("weight" to mapOf("t" to tensor("0", intArrayOf(2, 3)), "r" to tensor("1", intArrayOf(2, 3)))), "arc/")
            val values = mutableMapOf<String, FloatArray>()
            PthImport.weightsToSink(p, PthImport.parsePlan("R\tout_t\tt\tT\t3,2\nR\tout_r\tr\trow0\t3")) { name, data, _ -> values[name] = data }
            assertArrayEquals(floatArrayOf(1f, 4f, 2f, 5f, 3f, 6f), values.getValue("out_t"), 0f)
            assertArrayEquals(floatArrayOf(7f, 8f, 9f), values.getValue("out_r"), 0f)
        } finally { f.delete() }
    }
    @Test fun malformedPlanWeightAxisIsRejectedWithUsefulFailure() {
        assertThrows(IllegalArgumentException::class.java) { PthImport.parsePlan("W\tw\tx") }
    }
    @Test fun missingTensorErrorNamesTensorAndStreamingDeliversThenCloses() {
        val f = zip(mapOf("arc/data/0" to floats(1f), "arc/data/1" to floats(2f), "arc/data/2" to floats(3f)))
        try {
            val tensors = mapOf("a" to tensor("0", intArrayOf(1)), "b" to tensor("1", intArrayOf(1)), "c" to tensor("2", intArrayOf(1)))
            val p = PthImport.Pth(MiniZip(f), mapOf("weight" to tensors), "arc/")
            val missing = assertThrows(IllegalArgumentException::class.java) { PthImport.weightsToSink(p, PthImport.parsePlan("R\tout\tmissing\tcopy\t1")) { _, _, _ -> } }
            assertTrue(missing.message!!.contains("missing"))
            val delivered = mutableListOf<String>()
            PthImport.weightsToSink(p, PthImport.parsePlan("R\ta\ta\tcopy\t1\nR\tb\tb\tcopy\t1\nR\tc\tc\tcopy\t1")) { name, _, _ -> delivered += name }
            assertEquals(listOf("a", "b", "c"), delivered)
            p.close()
            assertThrows(IOException::class.java) { p.zip.openStream("arc/data/0") }
        } finally { f.delete() }
    }

    @Test fun pthkitQdqTemplatesMatchPlanWeightQuantizationContract() {
        val candidates = listOf(
            File("src/main/assets/pthkit.zip"),
            File("app/src/main/assets/pthkit.zip"),
            File("android/app/src/main/assets/pthkit.zip"),
        )
        val kit = candidates.first { it.isFile }
        java.util.zip.ZipFile(kit).use { z ->
            val plans = z.entries().asSequence().map { it.name }.filter { it.endsWith(".plan") }.toList()
            assertEquals("expected 12 bundled pthkit plans", 12, plans.size)
            for (planName in plans) {
                val stem = planName.removeSuffix(".plan")
                val qdqBytes = z.getInputStream(z.getEntry("${stem}_qdq.onnx")).use { it.readBytes() }
                val qdqText = String(qdqBytes, Charsets.ISO_8859_1)
                val plan = PthImport.parsePlan(z.getInputStream(z.getEntry(planName)).bufferedReader().use { it.readText() })
                val weightRows = plan.rows.filter { it.kind == 'W' }
                assertTrue("$planName must declare quantized weights", weightRows.isNotEmpty())
                for (row in weightRows) {
                    val policy = PthImport.weightQuantizationPolicy(plan, row.name)
                    if (qdqText.contains("${row.name}_quantized")) {
                        assertTrue(
                            "$stem QDQ graph expects ${row.name}_quantized; policy must emit INT8 initializers",
                            policy.quantizeInt8,
                        )
                    }
                }
            }
        }
    }

    private fun floats(vararg values: Float): ByteArray = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { b -> values.forEach { b.putFloat(it) } }.array()
    private fun tensor(key: String, dims: IntArray) = PthImport.Tensor(PthImport.Storage("FloatStorage", key), 0, dims.map(Int::toLong).toLongArray(), LongArray(dims.size) { i -> dims.drop(i + 1).fold(1L) { a, b -> a * b } })
}
