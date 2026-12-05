package com.rvc.app

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Test

class SymlinkContainmentTest {
    @Test
    fun `resolveContained rejects symlink that escapes root`() {
        val root = Files.createTempDirectory("sym-root-").toFile()
        val outside = Files.createTempDirectory("sym-out-").toFile()
        try {
            val link = File(root, "link")
            val created = runCatching { Files.createSymbolicLink(link.toPath(), outside.toPath()) }.isSuccess
            org.junit.Assume.assumeTrue("文件系统不支持符号链接，跳过", created)
            val e = runCatching { ArchivePathSafety.resolveContained(root, "link/evil.bin") }.exceptionOrNull()
            org.junit.Assert.assertTrue("符号链接逃逸应被拒绝，实际: $e", e is IllegalArgumentException)
            assertFalse(ArchivePathSafety.isContainedDirectory(root, link))
        } finally { root.deleteRecursively(); outside.deleteRecursively() }
    }
}
