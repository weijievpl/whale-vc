package com.rvc.app

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BenchmarkActiveFileTest {
    private fun temp(text: String): File = Files.createTempFile("bench-active-", ".json").toFile().apply { writeText(text) }

    @Test
    fun `reads a small json`() {
        val f = temp("""{"task_id":"t1","result_dir":"/tmp/x"}""")
        try { assertEquals("t1", BenchmarkActiveFile.read(f)!!.getString("task_id")) } finally { f.delete() }
    }

    @Test
    fun `rejects oversized and malformed`() {
        val big = temp("""{"pad":"${"x".repeat(BenchmarkActiveFile.MAX_BYTES)}"}""")
        val bad = temp("{oops")
        try {
            assertNull(BenchmarkActiveFile.read(big))
            assertNull(BenchmarkActiveFile.read(bad))
            assertNull(BenchmarkActiveFile.read(File("/nope/active.json")))
        } finally { big.delete(); bad.delete() }
    }
}
