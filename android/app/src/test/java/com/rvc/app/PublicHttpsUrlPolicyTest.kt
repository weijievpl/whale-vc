package com.rvc.app

import com.rvc.app.update.Updater
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 安全加固 S1–S3：公网 HTTPS + 443 统一边界，以及更新包「先临时文件、验签后改名」。 */
class PublicHttpsUrlPolicyTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }
            .replace("\r\n", "\n")

    private fun updaterRejects(url: String): Boolean = try {
        Updater.requireHttpsUrl(url); false
    } catch (_: IllegalArgumentException) { true }

    @Test fun acceptsPublicHttpsHostsAndPublicIpv4() {
        for (ok in listOf(
            "https://raw.githubusercontent.com/weijievpl/whale-vc-models/main/catalog.json",
            "https://github.com:443/a/b",
            "https://8.8.8.8/x",
            "https://100.63.255.1/x",
            "https://100.128.0.1/x",
            "https://223.255.255.1/x",
            "https://cdn-1.example.com./x",
        )) assertNotNull("应接受: $ok", PublicHttpsUrlPolicy.parse(ok))
    }

    @Test fun rejectsCgnatMulticastReservedAndDocumentationRanges() {
        for (bad in listOf(
            "https://100.64.0.1/x", "https://100.127.255.254/x",
            "https://224.0.0.1/x", "https://239.255.255.250/x", "https://240.0.0.1/x", "https://255.255.255.255/x",
            "https://192.0.2.10/x", "https://198.51.100.7/x", "https://203.0.113.9/x", "https://198.18.0.1/x",
            "https://192.0.0.8/x", "https://0.0.0.0/x", "https://169.254.169.254/latest/meta-data",
            "https://10.1.2.3/x", "https://172.31.0.1/x", "https://192.168.0.1/x", "https://127.0.0.1/x",
        )) assertNull("应拒绝: $bad", PublicHttpsUrlPolicy.parse(bad))
    }

    @Test fun rejectsAbnormalNumericHostsThatAliasLoopback() {
        for (bad in listOf(
            "https://2130706433/x", "https://0x7f000001/x", "https://0x7f.0.0.1/x", "https://0177.0.0.1/x",
            "https://127.1/x", "https://1.2.3/x", "https://256.1.1.1/x", "https://01.2.3.4/x", "https://[::ffff:127.0.0.1]/x",
            "https://router.internal/x", "https://nas.home.arpa/x", "https://a..b.com/x",
        )) assertNull("应拒绝: $bad", PublicHttpsUrlPolicy.parse(bad))
    }

    @Test fun coverPreviewDownloaderAndUpdaterAllEnforceTheSameBoundary() {
        for (bad in listOf("https://100.64.1.1/x", "https://2130706433/x", "https://example.com:8443/x", "https://239.1.1.1/x")) {
            assertNull(bad, CoverImagePolicy.validateUrl(bad))
            assertNull(bad, PreviewAudioPolicy.validateUrl(bad))
            assertNull(bad, SharedDownloader.validateHttpsSource("bad", bad))
            assertTrue(bad, updaterRejects(bad))
        }
        try {
            SharedDownloader.resolveHttpsRedirect("https://mirror.example/a", "https://100.100.100.100/evil")
            fail("重定向到 CGNAT 必须被拒绝")
        } catch (_: IllegalStateException) {
        }
        assertEquals("https://mirror.example/x", SharedDownloader.validateHttpsSource("ok", "https://mirror.example/x")?.url)
        assertEquals("https://example.com/update.json", Updater.requireHttpsUrl("https://example.com/update.json"))
    }

    @Test fun downloadUrlsMayBeLongButDisplayUrlsStayCapped() {
        val long = "https://objects.example.com/a?sig=" + "x".repeat(3_000)
        assertNull("封面 / 试听仍限 2048", CoverImagePolicy.validateUrl(long))
        assertNotNull("CDN 签名重定向可以较长", SharedDownloader.validateHttpsSource("cdn", long))
        assertFalse(updaterRejects(long))
        assertTrue(updaterRejects(long + "x".repeat(PublicHttpsUrlPolicy.MAX_DOWNLOAD_URL_LENGTH)))
    }

    @Test fun redirectsAreRevalidatedHopByHopThroughThePolicy() {
        assertTrue(src("CoverImagePolicy.kt").contains("PublicHttpsUrlPolicy.parse(raw, MAX_URL_LENGTH)"))
        assertTrue(src("SharedDownloader.kt").contains("PublicHttpsUrlPolicy.parse(rawUrl, PublicHttpsUrlPolicy.MAX_DOWNLOAD_URL_LENGTH)"))
        val updater = src("update/Updater.kt")
        assertTrue(updater.contains("com.rvc.app.PublicHttpsUrlPolicy.parse(raw, com.rvc.app.PublicHttpsUrlPolicy.MAX_DOWNLOAD_URL_LENGTH)"))
        assertTrue("更新重定向每跳复核", updater.contains("current = requireHttpsUrl(URL(URL(current), location).toString())"))
    }

    @Test fun updateApkIsVerifiedAsTempFileBeforeAtomicRename() {
        val updater = src("update/Updater.kt")
        val download = updater.substringAfter("suspend fun download(").substringBefore("private fun fetch(")
        assertTrue(Updater.TMP_SUFFIX.endsWith(".apk"))
        assertTrue(download.contains("val tmp = File(dir, out.name.removeSuffix(\".apk\") + TMP_SUFFIX)"))
        assertFalse("不得直接下载到最终文件名", download.contains("fetch(src, out,"))
        val fetch = download.indexOf("fetch(src, tmp, info.size, onProgress, cancelled = { !isActive })")
        val sha = download.indexOf("sha256(tmp).equals(info.sha256, ignoreCase = true)")
        val identity = download.indexOf("apkMatchesInstalledIdentity(ctx, tmp, info.versionCode)")
        val rename = download.indexOf("tmp.renameTo(out)")
        assertTrue("下载 → SHA-256 → 包名签名版本 → 改名", fetch in 0 until sha && sha < identity && identity < rename)
        assertTrue("取消不被当成换源失败吞掉", download.contains("} catch (c: CancellationException) {\n                    throw c"))
        assertTrue("失败与取消都清理临时文件", download.contains("} finally {\n            tmp.delete()\n        }"))
        assertTrue("清理上次残留", download.contains("dir.listFiles { f -> f.name.endsWith(TMP_SUFFIX) }?.forEach { it.delete() }"))
        assertTrue(updater.contains("if (cancelled()) throw CancellationException(\"更新下载已取消\")"))
    }
}
