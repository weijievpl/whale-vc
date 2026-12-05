package com.rvc.app

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PresetFilesTest {
    private fun tempFile(text: String): File {
        val f = Files.createTempFile("preset-", ".json").toFile()
        f.writeText(text)
        return f
    }

    @Test
    fun `reads a normal preset`() {
        val f = tempFile("""{"key":12,"rms":0.3,"idx":0.2,"prot":0.4,"f0":"rmvpe","src":"user"}""")
        try {
            val p = PresetFiles.read(f)!!
            assertEquals(12, p.key)
            assertEquals(0.3f, p.rms, 0.0001f)
            assertEquals("user", p.source)
        } finally { f.delete() }
    }

    @Test
    fun `rejects file larger than 64 KiB`() {
        val big = "x".repeat(PresetFiles.MAX_PRESET_BYTES + 1)
        val f = tempFile("""{"pad":"$big"}""")
        try { assertNull(PresetFiles.read(f)) } finally { f.delete() }
    }

    @Test
    fun `rejects malformed json`() {
        val f = tempFile("{not json")
        try { assertNull(PresetFiles.read(f)) } finally { f.delete() }
    }

    @Test
    fun `rejects missing file`() {
        assertNull(PresetFiles.read(File("/nonexistent/preset.json")))
    }
}
