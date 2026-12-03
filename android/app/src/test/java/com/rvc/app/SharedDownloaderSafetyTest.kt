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

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("expected URL validation rejection")
        } catch (_: Exception) {
            // expected
        }
    }
}
