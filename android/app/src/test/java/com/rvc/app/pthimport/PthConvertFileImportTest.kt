package com.rvc.app.pthimport

import com.rvc.app.ArchivePathSafety
import com.rvc.app.UniversalVoiceCatalog
import com.rvc.app.UniversalVoiceImportPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * PthConvert.runFiles 本地 File 入口的纯 JVM 单测（U-03/U-04 关闭证据）。
 *
 * 只测纯 JVM 面：validateLocalInputs 前置校验、cleanVoiceId 路径安全、
 * checkAdmissible 回归锚点、UniversalVoiceImportPlan.localImportRequest
 * 落盘复核。runFiles 本体需 Android Context/ORT，不在此执行，以远端 CI
 * 编译 + 真机验收为准。
 */
class PthConvertFileImportTest {

    private fun tempDir(tag: String): File = Files.createTempDirectory("pth-file-$tag-").toFile()

    private fun writeFile(dir: File, name: String, bytes: ByteArray = byteArrayOf(1, 2, 3)): File =
        File(dir, name).apply { writeBytes(bytes) }

    @Test
    fun validateAcceptsPthWithoutIndex() {
        val dir = tempDir("no-index")
        try {
            val pth = writeFile(dir, "voice.pth")
            assertNull(PthConvert.validateLocalInputs(pth, null))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun validateAcceptsPthWithIndex() {
        val dir = tempDir("with-index")
        try {
            val pth = writeFile(dir, "voice.pth")
            val index = writeFile(dir, "voice.index")
            assertNull(PthConvert.validateLocalInputs(pth, index))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun validateRejectsMissingIndex() {
        val dir = tempDir("missing-index")
        try {
            val pth = writeFile(dir, "voice.pth")
            val reason = PthConvert.validateLocalInputs(pth, File(dir, "absent.index"))
            assertNotNull(reason)
            assertTrue(reason!!.contains(".index"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun validateRejectsIndexDirectoryOrUnreadable() {
        val dir = tempDir("bad-index")
        try {
            val pth = writeFile(dir, "voice.pth")
            val indexDir = File(dir, "voice.index").apply { mkdirs() }
            val dirReason = PthConvert.validateLocalInputs(pth, indexDir)
            assertNotNull(dirReason)
            assertTrue(dirReason!!.contains(".index"))
            val unreadable = writeFile(dir, "locked.index")
            if (unreadable.setReadable(false) && !unreadable.canRead()) {
                val reason = PthConvert.validateLocalInputs(pth, unreadable)
                assertNotNull(reason)
                assertTrue(reason!!.contains(".index"))
            }
            unreadable.setReadable(true)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun validateRejectsMissingPth() {
        val dir = tempDir("missing-pth")
        try {
            val reason = PthConvert.validateLocalInputs(File(dir, "absent.pth"), null)
            assertNotNull(reason)
            assertTrue(reason!!.contains(".pth"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun validateRejectsEmptyPth() {
        val dir = tempDir("empty-pth")
        try {
            val pth = writeFile(dir, "voice.pth", ByteArray(0))
            val reason = PthConvert.validateLocalInputs(pth, null)
            assertNotNull(reason)
            assertTrue(reason!!.contains(".pth"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun validateRejectsSymlinkPth() {
        val dir = tempDir("symlink-pth")
        try {
            val real = writeFile(dir, "real.pth")
            val link = File(dir, "link.pth")
            Files.createSymbolicLink(link.toPath(), real.toPath())
            val reason = PthConvert.validateLocalInputs(link, null)
            assertNotNull(reason)
            assertTrue(reason!!.contains(".pth"))
            val indexLink = File(dir, "link.index")
            Files.createSymbolicLink(indexLink.toPath(), real.toPath())
            val indexReason = PthConvert.validateLocalInputs(real, indexLink)
            assertNotNull(indexReason)
            assertTrue(indexReason!!.contains(".index"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cleanVoiceIdNeutralizesPathTraversal() {
        for (displayName in listOf("../../etc/passwd.pth", "..\\..\\evil.pth", "/abs/path/voice.pth", "...pth")) {
            val vid = PthConvert.cleanVoiceId(displayName)
            assertEquals(vid, ArchivePathSafety.validateModelId(vid))
            assertFalse(vid.contains('/'))
            assertFalse(vid.contains('\\'))
            assertFalse(vid.startsWith('.'))
        }
    }

    @Test
    fun checkAdmissibleUnchangedAndNoIndexSemanticsHold() {
        assertNull(PthConvert.checkAdmissible(PthImport.Info(version = "v2", sr = 40000, f0 = 1, upsample = emptyList())))
        assertNull("T-133：没有音高的也能转", PthConvert.checkAdmissible(PthImport.Info(version = "v2", sr = 40000, f0 = 0, upsample = emptyList())))
        assertNotNull(PthConvert.checkAdmissible(PthImport.Info(version = "v3", sr = 40000, f0 = 1, upsample = emptyList())))
        assertNotNull(PthConvert.checkAdmissible(PthImport.Info(version = "v1", sr = 22050, f0 = 1, upsample = emptyList())))
        val dir = tempDir("uri-compat")
        try {
            val pth = writeFile(dir, "voice.pth")
            // runFiles 默认 indexFile = null 的无 index 语义由前置校验覆盖，签名存在性由编译期保证。
            assertNull(PthConvert.validateLocalInputs(pth, null))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun localImportRequestRejectsDeclaredButMissingIndexAndPassesWithoutIndex() {
        val dir = tempDir("local-request")
        try {
            val sha = "a".repeat(64)
            fun entry(withIndex: Boolean) = UniversalVoiceCatalog.UniversalVoiceEntry(
                id = if (withIndex) "voice-with-index" else "voice-no-index",
                name = "voiceName",
                pth = UniversalVoiceCatalog.UniversalVoiceFile("https://example.com/voice.pth", sha, 1024),
                index = if (withIndex) {
                    UniversalVoiceCatalog.UniversalVoiceFile("https://example.com/voice.index", "b".repeat(64), 1024)
                } else {
                    null
                },
                refF0Hz = null,
                recommendedPitch = 0,
                recommendedIndexRate = 0.75f,
                license = "MIT",
                licenseUrl = "https://example.com/LICENSE",
                mirrors = emptyMap(),
                artifact = "pth",
                version = "v2",
                sampleRate = 40000,
                f0 = 1,
                schema = 2,
            )

            val withIndexPlan = UniversalVoiceImportPlan.build(entry(withIndex = true), dir)
            withIndexPlan.stagingDir.mkdirs()
            withIndexPlan.pthDest.writeBytes(byteArrayOf(1, 2, 3))
            // 声明了 index 但落盘缺失 -> 直接拒绝，绝不静默丢 index。
            assertNull(UniversalVoiceImportPlan.localImportRequest(withIndexPlan))
            // 声明了 index 但落盘为空 -> 同样拒绝。
            withIndexPlan.indexDest!!.writeBytes(ByteArray(0))
            assertNull(UniversalVoiceImportPlan.localImportRequest(withIndexPlan))
            // 落盘齐全 -> 放行且 indexFile 原样透传。
            withIndexPlan.indexDest.writeBytes(byteArrayOf(4, 5, 6))
            val request = UniversalVoiceImportPlan.localImportRequest(withIndexPlan)
            assertNotNull(request)
            assertEquals(withIndexPlan.pthDest, request!!.pthFile)
            assertEquals(withIndexPlan.indexDest, request.indexFile)
            assertEquals("voiceName", request.displayName)

            val noIndexPlan = UniversalVoiceImportPlan.build(entry(withIndex = false), dir)
            noIndexPlan.stagingDir.mkdirs()
            noIndexPlan.pthDest.writeBytes(byteArrayOf(1, 2, 3))
            // 角色本身无 index -> 正常放行，indexFile = null。
            val noIndexRequest = UniversalVoiceImportPlan.localImportRequest(noIndexPlan)
            assertNotNull(noIndexRequest)
            assertEquals(noIndexPlan.pthDest, noIndexRequest!!.pthFile)
            assertNull(noIndexRequest.indexFile)
        } finally {
            dir.deleteRecursively()
        }
    }
}
