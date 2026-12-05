package com.rvc.app

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveEntriesLimitTest {
    private fun tempDir(): File = Files.createTempDirectory("entry-limit-").toFile()

    @Test
    fun `rejects archive with more entries than MAX_ARCHIVE_ENTRIES`() {
        val base = tempDir()
        try {
            val n = SafeZipInstaller.MAX_ARCHIVE_ENTRIES + 1
            val zip = File(base, "many.zip")
            val emptySha = MessageDigest.getInstance("SHA-256").digest(ByteArray(0))
                .joinToString("") { "%02x".format(it) }
            val names = (0 until n).map { "f$it.bin" }
            ZipOutputStream(zip.outputStream()).use { zos ->
                for (name in names) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.closeEntry()
                }
            }
            val expected = names.associateWith { emptySha }
            val e = runCatching {
                SafeZipInstaller.extractAndVerify(zip, File(base, "stage"), expected)
            }.exceptionOrNull()
            assertTrue("应因条目数超限被拒，实际: $e", e is IllegalArgumentException)
            assertTrue("错误应提到条目，实际: ${e!!.message}", e.message!!.contains("条目"))
        } finally { base.deleteRecursively() }
    }
}
