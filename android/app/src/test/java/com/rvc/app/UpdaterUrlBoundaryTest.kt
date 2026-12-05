package com.rvc.app

import com.rvc.app.update.Updater
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdaterUrlBoundaryTest {
    private fun rejected(block: () -> Unit) {
        try { block(); org.junit.Assert.fail("expected rejection") } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun `accepts canonical release apk url`() {
        val u = "https://github.com/weijievpl/whale-vc/releases/download/v0.6.0/app-debug.apk"
        assertEquals(u, Updater.requireGithubReleaseApkUrl(u))
    }

    @Test
    fun `rejects non-canonical hosts ports and paths`() {
        listOf(
            "https://evil.com/weijievpl/whale-vc/releases/download/v1/app-debug.apk",
            "http://github.com/weijievpl/whale-vc/releases/download/v1/app-debug.apk",
            "https://github.com:8443/weijievpl/whale-vc/releases/download/v1/app-debug.apk",
            "https://github.com/weijievpl/whale-vc/releases/download/v1/extra/app-debug.apk",
            "https://github.com/weijievpl/whale-vc/releases/download/v1/app-release.apk",
            "https://github.com/weijievpl/whale-vc/releases/download/v1/../app-debug.apk",
            "https://github.com/weijievpl/whale-vc/releases/download/v1%2F..%2Fapp-debug.apk",
        ).forEach { rejected { Updater.requireGithubReleaseApkUrl(it) } }
    }

    @Test
    fun `accepts explicit 443 and uppercase host`() {
        val u = "https://GitHub.com:443/weijievpl/whale-vc/releases/download/v1/app-debug.apk"
        assertEquals(u, Updater.requireGithubReleaseApkUrl(u))
    }

    @Test
    fun `requireHttpsUrl rejects ftp and blank and accepts uppercase`() {
        listOf("ftp://x/y", "", "https:///nohost").forEach { rejected { Updater.requireHttpsUrl(it) } }
        assertEquals("HTTPS://example.com/x", Updater.requireHttpsUrl("HTTPS://example.com/x"))
    }
}
