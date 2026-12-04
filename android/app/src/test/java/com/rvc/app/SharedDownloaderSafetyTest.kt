package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
