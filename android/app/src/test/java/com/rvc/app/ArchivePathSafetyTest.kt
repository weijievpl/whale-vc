package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ArchivePathSafetyTest {
    @Test
    fun modelIdAcceptsNormalDirectoryNames() {
        assertEquals("hutao_v2-48k", ArchivePathSafety.validateModelId("hutao_v2-48k"))
        assertEquals("胡桃", ArchivePathSafety.validateModelId("胡桃"))
    }

    @Test
    fun modelIdRejectsPathSyntax() {
        listOf("", " ", ".", "..", "../victim", "a/b", "a\\b", "/tmp/x", "C:temp").forEach {
            assertRejected { ArchivePathSafety.validateModelId(it) }
        }
    }

    @Test
    fun resolvesNestedFilesOnlyInsideRoot() {
        val root = java.nio.file.Files.createTempDirectory("archive-safe-").toFile()
        try {
            val nested = ArchivePathSafety.resolveContained(root, "model/weights.onnx")
            assertTrue(nested.path.startsWith(root.canonicalPath + File.separator))
            listOf("../victim", "model/../../victim", "/tmp/victim", "C:/victim", "model\\victim", "model//x").forEach {
                assertRejected { ArchivePathSafety.resolveContained(root, it) }
                assertRejected { ArchivePathSafety.validateRelativePath(it) }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("expected path to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun `modelId utf8 byte limit boundary`() {
        val ascii178 = "a".repeat(178)
        assertEquals(ascii178, ArchivePathSafety.validateModelId(ascii178))
        assertRejected { ArchivePathSafety.validateModelId("a".repeat(179)) }
        val han59 = "胡".repeat(59) // 177 bytes
        assertEquals(han59, ArchivePathSafety.validateModelId(han59))
        assertRejected { ArchivePathSafety.validateModelId("胡".repeat(60)) } // 180 bytes
    }

    @Test
    fun `modelId rejects control and delete characters`() {
        listOf("a\u0001b", "a\u001fb", "a\u007fb", "a\tb").forEach {
            assertRejected { ArchivePathSafety.validateModelId(it) }
        }
    }

    @Test
    fun `disk directory name rejects path syntax and controls`() {
        assertEquals("hutao_v2", ArchivePathSafety.validateDiskDirectoryName("hutao_v2"))
        assertEquals("胡桃", ArchivePathSafety.validateDiskDirectoryName("胡桃"))
        listOf("", " ", ".", "..", "a/b", "a\\b", "C:x", "a\u0001b", "a\u007fb").forEach {
            assertRejected { ArchivePathSafety.validateDiskDirectoryName(it) }
        }
    }

    @Test
    fun `relative path rejects control chars and empty segments`() {
        assertEquals("a/b/c.bin", ArchivePathSafety.validateRelativePath("a/b/c.bin"))
        listOf("a//b", "/a", "\\a", "a\\b", "a:b", "a\u0001b", "a\u007fb", "./a", "a/./b").forEach {
            assertRejected { ArchivePathSafety.validateRelativePath(it) }
        }
    }

    @Test
    fun `isContainedDirectory is true only beneath root`() {
        val root = java.nio.file.Files.createTempDirectory("contained-").toFile()
        try {
            val inside = File(root, "inside").apply { mkdirs() }
            val outside = java.nio.file.Files.createTempDirectory("outside-").toFile()
            try {
                assertTrue(ArchivePathSafety.isContainedDirectory(root, inside))
                assertTrue(!ArchivePathSafety.isContainedDirectory(root, outside))
                assertTrue(!ArchivePathSafety.isContainedDirectory(root, File(root, "missing")))
            } finally { outside.deleteRecursively() }
        } finally { root.deleteRecursively() }
    }
}
