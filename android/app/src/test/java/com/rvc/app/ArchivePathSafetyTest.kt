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
}
