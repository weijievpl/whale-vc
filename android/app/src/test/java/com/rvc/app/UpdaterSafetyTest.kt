package com.rvc.app

import com.rvc.app.update.Updater
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class UpdaterSafetyTest {
    @Test
    fun acceptsTrustedReleaseManifestWithMandatoryDigestSizeAndVersionCode() {
        val info = Updater.parse(validManifest(), "https://raw.githubusercontent.com/weijievpl/whale-vc/main/update.json")
        assertEquals("0.6.0", info.version)
        assertEquals(BuildConfig.VERSION_CODE.toLong(), info.versionCode)
        assertEquals("a".repeat(64), info.sha256)
    }

    @Test
    fun rejectsMissingHashVersionCodeAndInvalidApkHosts() {
        val noHash = validManifest().apply { remove("sha256") }
        assertRejected { Updater.parse(noHash, "https://raw.githubusercontent.com/weijievpl/whale-vc/main/update.json") }
        val noCode = validManifest().apply { remove("version_code") }
        assertRejected { Updater.parse(noCode, "https://raw.githubusercontent.com/weijievpl/whale-vc/main/update.json") }
        val otherHost = validManifest().apply { put("apk_url", "https://example.com/app-debug.apk") }
        assertRejected { Updater.parse(otherHost, "https://raw.githubusercontent.com/weijievpl/whale-vc/main/update.json") }
        val cleartext = validManifest().apply { put("apk_url", "http://github.com/weijievpl/whale-vc/releases/download/v0.6.0/app-debug.apk") }
        assertRejected { Updater.parse(cleartext, "https://raw.githubusercontent.com/weijievpl/whale-vc/main/update.json") }
        val traversalAsset = validManifest().apply { put("apk_url", "https://github.com/weijievpl/whale-vc/releases/download/v0.6.0/../evil.apk") }
        assertRejected { Updater.parse(traversalAsset, "https://raw.githubusercontent.com/weijievpl/whale-vc/main/update.json") }
        assertRejected { Updater.requireHttpsUrl("https://user:pass@example.com/update.json") }
    }

    @Test
    fun rejectsDifferentOrMissingSignerSets() {
        assertEquals(true, Updater.signerHashesMatch(setOf("certificate"), setOf("certificate")))
        assertEquals(false, Updater.signerHashesMatch(setOf("attacker"), setOf("certificate")))
        assertEquals(false, Updater.signerHashesMatch(emptySet(), setOf("certificate")))
    }

    @Test
    fun requiresExactNonEmptySignerSetMatch() {
        assertEquals(true, Updater.signerHashesMatch(setOf("sha256-a"), setOf("sha256-a")))
        assertEquals(false, Updater.signerHashesMatch(setOf("sha256-b"), setOf("sha256-a")))
        assertEquals(false, Updater.signerHashesMatch(emptySet(), setOf("sha256-a")))
    }

    @Test
    fun rejectsVersionCodeRollback() {
        val stale = validManifest().put("version_code", 1)
        assertRejected { Updater.parse(stale, "https://raw.githubusercontent.com/weijievpl/whale-vc/main/update.json") }
    }

    private fun validManifest() = JSONObject()
        .put("tag", "v0.6.0")
        .put("version", "0.6.0")
        .put("version_code", BuildConfig.VERSION_CODE.toLong())
        .put("apk_url", "https://github.com/weijievpl/whale-vc/releases/download/v0.6.0/app-debug.apk")
        .put("page_url", "https://github.com/weijievpl/whale-vc/releases")
        .put("size", 1000)
        .put("sha256", "a".repeat(64))

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("expected invalid update metadata to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun `accepts current version code and asset fallback`() {
        val m = JSONObject()
            .put("tag", "v0.6.0")
            .put("version", "0.6.0")
            .put("version_code", BuildConfig.VERSION_CODE.toLong())
            .put("asset", "app-debug.apk")
            .put("size", 1000)
            .put("sha256", "b".repeat(64))
        val info = Updater.parse(m, "https://raw.githubusercontent.com/weijievpl/whale-vc/main/update.json")
        assertEquals(BuildConfig.VERSION_CODE.toLong(), info.versionCode)
        assertTrue(info.apkUrl.endsWith("/releases/download/v0.6.0/app-debug.apk"))
    }

    @Test
    fun `rejects invalid size page url and apk asset name`() {
        val sizeZero = validManifest().put("size", 0)
        assertRejected { Updater.parse(sizeZero, "https://raw.githubusercontent.com/weijievpl/whale-vc/main/update.json") }
        val sizeTooBig = validManifest().put("size", 512L * 1024 * 1024 + 1)
        assertRejected { Updater.parse(sizeTooBig, "https://raw.githubusercontent.com/weijievpl/whale-vc/main/update.json") }
        val httpPage = validManifest().put("page_url", "http://github.com/weijievpl/whale-vc/releases")
        assertRejected { Updater.parse(httpPage, "https://raw.githubusercontent.com/weijievpl/whale-vc/main/update.json") }
        val wrongAsset = validManifest().put("apk_url", "https://github.com/weijievpl/whale-vc/releases/download/v0.6.0/release.apk")
        assertRejected { Updater.parse(wrongAsset, "https://raw.githubusercontent.com/weijievpl/whale-vc/main/update.json") }
        val missingApk = validManifest().apply { remove("apk_url") }
        assertRejected { Updater.parse(missingApk, "https://raw.githubusercontent.com/weijievpl/whale-vc/main/update.json") }
    }

    // ── PR #60：正式签名资产 `app-release.apk` 放行，`app-debug.apk` 继续兼容 ──

    @Test
    fun `accepts release apk url and asset fallback`() {
        val releaseUrl = "https://github.com/weijievpl/whale-vc/releases/download/v0.5.1/app-release.apk"
        assertEquals(releaseUrl, Updater.requireGithubReleaseApkUrl(releaseUrl))

        val viaAsset = JSONObject()
            .put("tag", "v0.5.1")
            .put("version", "0.5.1")
            .put("version_code", BuildConfig.VERSION_CODE.toLong())
            .put("asset", "app-release.apk")
            .put("size", 1000)
            .put("sha256", "c".repeat(64))
        val info = Updater.parse(viaAsset, "https://raw.githubusercontent.com/weijievpl/whale-vc/main/update.json")
        assertTrue(info.apkUrl.endsWith("/releases/download/v0.5.1/app-release.apk"))

        // 历史资产名继续放行（旧 Release / 回滚场景）。
        val debugUrl = "https://github.com/weijievpl/whale-vc/releases/download/v0.5.1/app-debug.apk"
        assertEquals(debugUrl, Updater.requireGithubReleaseApkUrl(debugUrl))
        assertEquals(setOf("app-release.apk", "app-debug.apk"), Updater.ALLOWED_APK_ASSETS)
    }

    @Test
    fun `rejects assets outside the whitelist and nested or traversal paths`() {
        val prefix = "https://github.com/weijievpl/whale-vc/releases/download"
        listOf(
            "$prefix/v0.5.1/release.apk",
            "$prefix/v0.5.1/app-release.apk.bak",
            "$prefix/v0.5.1/sub/app-release.apk",
            "$prefix/v0.5.1/app-release.apk/extra",
            "$prefix/v0..5.1/app-release.apk",
            "$prefix/v0.5.1/../app-release.apk",
            "$prefix/v0.5.1%2F..%2Fapp-release.apk",
            "$prefix//app-release.apk",
        ).forEach { assertRejected { Updater.requireGithubReleaseApkUrl(it) } }
    }
}
