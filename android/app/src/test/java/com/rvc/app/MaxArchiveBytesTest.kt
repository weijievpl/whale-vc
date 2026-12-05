package com.rvc.app

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MaxArchiveBytesTest {
    private fun tempDir(): File = Files.createTempDirectory("max-archive-").toFile()

    @Test
    fun `rejects archive larger than MAX_ARCHIVE_BYTES before reading`() {
        val dir = tempDir()
        try {
            val zip = File(dir, "too-big.zip")
            // 稀疏文件：只设长度，不实际占盘
            RandomAccessFile(zip, "rw").use { it.setLength(SafeZipInstaller.MAX_ARCHIVE_BYTES + 1L) }
            assertEquals(SafeZipInstaller.MAX_ARCHIVE_BYTES + 1L, zip.length())
            val e = runCatching { RoleManager.importZipFile(zip, dir) }.exceptionOrNull()
            assertTrue("应拒绝超上限文件，实际: $e", e is IllegalArgumentException)
            assertTrue("错误应提到 2 GiB，实际: ${e!!.message}", e.message!!.contains("2 GiB"))
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `rejects empty archive`() {
        val dir = tempDir()
        try {
            val zip = File(dir, "empty.zip").apply { writeBytes(ByteArray(0)) }
            val e = runCatching { RoleManager.importZipFile(zip, dir) }.exceptionOrNull()
            assertTrue(e is IllegalArgumentException)
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `exactly at MAX_ARCHIVE_BYTES passes the size gate`() {
        val dir = tempDir()
        try {
            val zip = File(dir, "at-max.zip")
            RandomAccessFile(zip, "rw").use { it.setLength(SafeZipInstaller.MAX_ARCHIVE_BYTES) }
            assertEquals(SafeZipInstaller.MAX_ARCHIVE_BYTES, zip.length())
            val e = runCatching { RoleManager.importZipFile(zip, dir) }.exceptionOrNull()
            assertTrue("不是尺寸错误即可，实际: $e", e != null)
            assertTrue("不应命中尺寸文案，实际: ${e!!.message}",
                e.message?.contains("2 GiB") != true)
        } finally { dir.deleteRecursively() }
    }
}
