package com.rvc.app

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SharedDownloaderSafetyTest {
    @Test
    fun rejectsCleartextAndCredentialBearingMirrorUrls() {
        assertNull(SharedDownloader.validateHttpsSource("bad", "http://example.com/file"))
        assertNull(SharedDownloader.validateHttpsSource("bad", "https://user:pw@example.com/file"))
        assertEquals("https://example.com/file", SharedDownloader.validateHttpsSource("good", "https://example.com/file")?.url)
    }

    @Test
    fun rejectsHttpsRedirectDowngradeAndCredentialInjection() {
        assertRejected { SharedDownloader.resolveHttpsRedirect("https://mirror.example/file", "http://attacker.example/evil") }
        assertRejected { SharedDownloader.resolveHttpsRedirect("https://mirror.example/file", "//user:pw@attacker.example/evil") }
        assertEquals(
            "https://cdn.example/file",
            SharedDownloader.resolveHttpsRedirect("https://mirror.example/release", "https://cdn.example/file"),
        )
    }

    @Test
    fun responseCopyStopsBeforeWritingChunkPastDeclaredSize() {
        val input = object : java.io.InputStream() {
            var position = 0
            override fun read(): Int = if (position++ < 10) 1 else -1
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (position >= 10) return -1
                val n = minOf(length, 2, 10 - position)
                java.util.Arrays.fill(buffer, offset, offset + n, 1.toByte())
                position += n
                return n
            }
        }
        val output = java.io.ByteArrayOutputStream()
        var rejected = false
        try {
            SharedDownloader.copyResponseBounded(input, output, 0, 4)
        } catch (_: Exception) {
            rejected = true
        }
        assertEquals(true, rejected)
        assertEquals(4, output.size())
        assertEquals(6, input.position)
    }

    @Test
    fun responseCopyPreservesOnlyPreviouslyAcceptedBytesWhenNextChunkIsTooLarge() {
        val input = java.io.ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5, 6))
        val output = java.io.ByteArrayOutputStream()
        var rejected = false
        try {
            SharedDownloader.copyResponseBounded(input, output, 0, 3)
        } catch (_: Exception) {
            rejected = true
        }
        assertEquals(true, rejected)
        assertEquals(0, output.size())
    }

    @Test
    fun rejectsOverflowWhenAddingDownloadedChunkSize() {
        try {
            SharedDownloader.checkedNextDownloadSize(Long.MAX_VALUE - 1, 4, 2L * 1024 * 1024 * 1024)
            fail("expected overflow rejection")
        } catch (_: Exception) { }
    }

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("expected URL validation rejection")
        } catch (_: Exception) {
            // expected
        }
    }

    @Test
    fun `resume only when 206 and content-range starts at downloaded offset`() {
        assertTrue(SharedDownloader.acceptsResume(206, "bytes 100-199/200", 100))
        assertTrue(!SharedDownloader.acceptsResume(200, "bytes 100-199/200", 100))
        assertTrue(!SharedDownloader.acceptsResume(206, "bytes 0-199/200", 100))
        assertTrue(!SharedDownloader.acceptsResume(206, null, 100))
        assertTrue(!SharedDownloader.acceptsResume(206, "bytes 100-199/200", 0))
    }

    @Test
    fun `fresh 206 must start at zero`() {
        assertTrue(SharedDownloader.acceptsFresh206("bytes 0-99/100"))
        assertTrue(!SharedDownloader.acceptsFresh206("bytes 10-99/100"))
        assertTrue(!SharedDownloader.acceptsFresh206(null))
    }

    @Test
    fun `resolves relative redirects against the current url`() {
        assertEquals(
            "https://mirror.example/c",
            SharedDownloader.resolveHttpsRedirect("https://mirror.example/a/b", "../c"),
        )
        assertEquals(
            "https://mirror.example/a/d",
            SharedDownloader.resolveHttpsRedirect("https://mirror.example/a/b", "d"),
        )
    }

    @Test
    fun `rejects non-http schemes and missing host`() {
        listOf("file:///etc/passwd", "javascript:alert(1)", "ftp://mirror.example/x", "https:///nohost").forEach {
            assertRejected { SharedDownloader.resolveHttpsRedirect("https://mirror.example/a", it) }
            assertNull(SharedDownloader.validateHttpsSource("bad", it))
        }
    }

    @Test
    fun `accepts uppercase https scheme`() {
        assertEquals("HTTPS://mirror.example/x", SharedDownloader.validateHttpsSource("good", "HTTPS://mirror.example/x")?.url)
    }

    // ---------------- A1：续传绑定键 / CDN 签名重定向兼容 ----------------

    private val mirror = "https://mirror.example/models/shared.zip"

    private fun tempDir(tag: String): File = Files.createTempDirectory("dl-$tag-").toFile()

    private fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    @Test
    fun `resume binding key is stable across sha case and differs per source size and sha`() {
        val sha = "a".repeat(64)
        val key = SharedDownloader.resumeBindingKey(mirror, 1024L, sha)
        assertEquals(key, SharedDownloader.resumeBindingKey(mirror, 1024L, sha.uppercase()))
        assertTrue(key.startsWith("v1\n"))
        assertTrue(key.contains("\n1024\n"))
        assertNotEquals(key, SharedDownloader.resumeBindingKey("https://other.example/models/shared.zip", 1024L, sha))
        assertNotEquals(key, SharedDownloader.resumeBindingKey(mirror, 1025L, sha))
        assertNotEquals(key, SharedDownloader.resumeBindingKey(mirror, 1024L, "b".repeat(64)))
    }

    @Test
    fun `resume binding key rejects invalid size sha and non https source`() {
        listOf(0L, -1L, 2L * 1024 * 1024 * 1024 + 1).forEach { size ->
            assertRejected { SharedDownloader.resumeBindingKey(mirror, size, "a".repeat(64)) }
        }
        assertRejected { SharedDownloader.resumeBindingKey(mirror, 10L, "abc") }
        assertRejected { SharedDownloader.resumeBindingKey("http://mirror.example/x", 10L, "a".repeat(64)) }
    }

    @Test
    fun `signed cdn redirect url no longer participates in resume reuse`() {
        val key = SharedDownloader.resumeBindingKey(mirror, 500L, "c".repeat(64))
        // 两次请求拿到的临时 CDN 地址完全不同（Expires/Signature 每次都变）。
        val signedA = "https://cdn.example/file?Expires=1&Signature=aaa"
        val signedB = "https://cdn.example/file?Expires=2&Signature=bbb"
        assertNotEquals(signedA, signedB)
        // 只要规范源 URL + size + sha 没变，本地 .part 依然可复用。
        assertTrue(SharedDownloader.canReusePartial(key, key, 1L, 500L))
        assertTrue(SharedDownloader.canReusePartial(key, key, 200L, 500L))
        assertTrue(SharedDownloader.canReusePartial(key, key, 500L, 500L))
    }

    @Test
    fun `legacy single line url meta blank meta and tampered meta are rejected`() {
        val key = SharedDownloader.resumeBindingKey(mirror, 500L, "d".repeat(64))
        listOf(
            "https://cdn.example/file?Expires=1",
            "",
            "   \n",
            "v1",
            key + "\n",
            key.replace("v1", "v2"),
        ).forEach { assertFalse("应拒绝复用：[$it]", SharedDownloader.canReusePartial(it, key, 100L, 500L)) }
        assertFalse(SharedDownloader.canReusePartial(null, key, 100L, 500L))
    }

    @Test
    fun `reuse requires part bytes inside one through expected size`() {
        val key = SharedDownloader.resumeBindingKey(mirror, 500L, "e".repeat(64))
        assertFalse(SharedDownloader.canReusePartial(key, key, 0L, 500L))
        assertFalse(SharedDownloader.canReusePartial(key, key, -1L, 500L))
        assertFalse(SharedDownloader.canReusePartial(key, key, 501L, 500L))
        assertFalse(SharedDownloader.canReusePartial(key, "", 100L, 500L))
        assertFalse(SharedDownloader.canReusePartial(key, key, 100L, 0L))
        assertTrue(SharedDownloader.canReusePartial(key, key, 1L, 500L))
        assertTrue(SharedDownloader.canReusePartial(key, key, 500L, 500L))
    }

    @Test
    fun `resume meta read is bounded and tolerates a missing file`() {
        val dir = tempDir("meta")
        try {
            val meta = File(dir, "m.bin.part-source")
            assertNull("文件不存在应返回 null", SharedDownloader.readResumeMetaBounded(meta))
            meta.writeText("ok")
            assertEquals("ok", SharedDownloader.readResumeMetaBounded(meta))
            meta.writeText("y".repeat(4096))
            assertEquals("恰好 4096 字节应允许", 4096, SharedDownloader.readResumeMetaBounded(meta)?.length)
            meta.writeText("y".repeat(4097))
            assertNull("超过 4096 字节必须拒绝", SharedDownloader.readResumeMetaBounded(meta))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `already complete part is finalized locally without any network`() {
        val dir = tempDir("full")
        try {
            val payload = ByteArray(4096) { (it % 251).toByte() }
            val sha = sha256Hex(payload)
            val dest = File(dir, "shared.zip")
            val part = File(dir, "shared.zip.part").apply { writeBytes(payload) }
            val meta = File(dir, "shared.zip.part-source").apply {
                writeText(SharedDownloader.resumeBindingKey(mirror, payload.size.toLong(), sha))
            }
            assertTrue(
                "已下满且绑定键匹配必须允许复用（短路的入口）",
                SharedDownloader.canReusePartial(
                    SharedDownloader.readResumeMetaBounded(meta),
                    SharedDownloader.resumeBindingKey(mirror, payload.size.toLong(), sha),
                    part.length(),
                    payload.size.toLong(),
                ),
            )
            assertTrue(SharedDownloader.finishFromCompletePart(part, meta, dest, sha))
            assertTrue(dest.isFile)
            assertArrayEquals(payload, dest.readBytes())
            assertFalse("成功落盘后 .part 必须清掉", part.exists())
            assertFalse("成功落盘后 .part-source 必须清掉", meta.exists())
            assertFalse("不应残留 .complete", File(dir, "shared.zip.complete").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `complete part with wrong hash is rejected and dirty files are removed`() {
        val dir = tempDir("bad")
        try {
            val payload = ByteArray(1024) { 7 }
            val dest = File(dir, "shared.zip")
            val part = File(dir, "shared.zip.part").apply { writeBytes(payload) }
            val meta = File(dir, "shared.zip.part-source").apply {
                writeText(SharedDownloader.resumeBindingKey(mirror, payload.size.toLong(), sha256Hex(payload)))
            }
            assertFalse(SharedDownloader.finishFromCompletePart(part, meta, dest, "0".repeat(64)))
            assertFalse("哈希不符不得产出目标文件", dest.exists())
            assertFalse("脏 .part 必须清掉", part.exists())
            assertFalse("脏 .part-source 必须清掉", meta.exists())
            assertFalse(File(dir, "shared.zip.complete").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `download no longer compares the transient redirect url`() {
        val src = listOf(
            File("src/main/java/com/rvc/app/SharedDownloader.kt"),
            File("app/src/main/java/com/rvc/app/SharedDownloader.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 SharedDownloader.kt")
        assertTrue("续传 meta 必须写绑定键", src.contains("meta.writeText(bindingKey)"))
        assertTrue("必须有已下满短路", src.contains("finishFromCompletePart(part, meta, dest, expectedSha256)"))
        assertTrue("meta 必须有界读取", src.contains("readResumeMetaBounded(meta)"))
        assertFalse("不得再用 effectiveUrl 做续传比对", src.contains("oldSource != effectiveUrl"))
        assertFalse("不得再把 effectiveUrl 写进 meta", src.contains("meta.writeText(effectiveUrl)"))
    }
}
