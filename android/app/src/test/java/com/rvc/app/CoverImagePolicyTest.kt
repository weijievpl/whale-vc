package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 内置模型封面联网加载：URL 校验 / 缓存命名 / 体积与缩放边界 / 格式嗅探 / LRU 淘汰 + 接线守卫。 */
class CoverImagePolicyTest {
    @Test fun acceptsPublicHttpsAndDropsFragment() {
        assertEquals("https://cdn.example.com/kiki.webp", CoverImagePolicy.validateUrl(" https://cdn.example.com/kiki.webp "))
        assertEquals("https://raw.githubusercontent.com/o/r/main/c%20d.png?x=1",
            CoverImagePolicy.validateUrl("https://raw.githubusercontent.com/o/r/main/c%20d.png?x=1#frag"))
        assertEquals("https://cdn.example.com:443/a.png", CoverImagePolicy.validateUrl("https://cdn.example.com:443/a.png"))
    }

    @Test fun rejectsUnsafeOrLocalUrls() {
        for (bad in listOf(
            null, "", "   ", "http://cdn.example.com/a.png", "ftp://cdn.example.com/a.png", "file:///sdcard/a.png",
            "content://media/a", "https://user:pw@cdn.example.com/a.png", "https://localhost/a.png",
            "https://127.0.0.1/a.png", "https://10.0.0.8/a.png", "https://192.168.1.2/a.png", "https://172.20.0.1/a.png",
            "https://169.254.169.254/latest", "https://[::1]/a.png", "https://printer.local/a.png",
            "https://cdn.example.com:8443/a.png", "https:///nohost.png", "https://cdn.example.com/" + "a".repeat(2100),
        )) assertNull("应拒绝: $bad", CoverImagePolicy.validateUrl(bad))
    }

    @Test fun cacheFileNameIsHexOnlyAndCannotTraverse() {
        val a = CoverImagePolicy.cacheFileName("https://cdn.example.com/a.png")
        assertTrue(Regex("[0-9a-f]{64}\\.img").matches(a))
        assertEquals(a, CoverImagePolicy.cacheFileName("https://cdn.example.com/a.png"))
        assertNotEquals(a, CoverImagePolicy.cacheFileName("https://cdn.example.com/b.png"))
        assertNotEquals(a, CoverImagePolicy.cacheFileName("https://cdn.example.com/../../a.png"))
        assertTrue(CoverImagePolicy.isCacheFileName(a))
        assertFalse(CoverImagePolicy.isCacheFileName("../x.img"))
        assertFalse(CoverImagePolicy.isCacheFileName("abc.img"))
    }

    @Test fun onlyPngJpegWebpPassTheMagicSniff() {
        fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
        assertEquals("png", CoverImagePolicy.sniffExtension(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0)))
        assertEquals("jpg", CoverImagePolicy.sniffExtension(bytes(0xFF, 0xD8, 0xFF, 0xE0)))
        assertEquals("webp", CoverImagePolicy.sniffExtension("RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray(Charsets.ISO_8859_1)))
        assertNull(CoverImagePolicy.sniffExtension("<html><body>".toByteArray()))
        assertNull(CoverImagePolicy.sniffExtension("GIF89a......".toByteArray()))
        assertNull(CoverImagePolicy.sniffExtension(bytes(0xFF, 0xD8)))
        assertNull("实际读到的长度不足时不得越界判定", CoverImagePolicy.sniffExtension(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A), length = 4))
    }

    @Test fun decodeBoundsRejectBombsAndCapLongestEdge() {
        assertTrue(CoverImagePolicy.acceptableSource(1024, 1024))
        assertFalse(CoverImagePolicy.acceptableSource(0, 100))
        assertFalse(CoverImagePolicy.acceptableSource(8193, 100))
        assertFalse(CoverImagePolicy.acceptableSource(100, 50_000))
        assertEquals(1, CoverImagePolicy.sampleSize(100, 100, 220))
        assertEquals(8, CoverImagePolicy.sampleSize(4000, 3000, 220))
        for (w in listOf(300, 1025, 2048, 4096, 8192)) for (h in listOf(300, 1500, 8192)) for (t in listOf(24, 220, 720, 5000)) {
            val s = CoverImagePolicy.sampleSize(w, h, t)
            assertTrue("s=$s 必须是 2 的幂", s > 0 && (s and (s - 1)) == 0)
            assertTrue("$w×$h@$t 解码后最长边必须 ≤ ${CoverImagePolicy.MAX_DECODE_PX}", maxOf(w, h) / s <= CoverImagePolicy.MAX_DECODE_PX)
        }
    }

    @Test fun diskCacheEvictsLeastRecentlyUsedOwnedFilesOnly() {
        val mb = 1024L * 1024
        val h = { c: Char -> c.toString().repeat(64) + ".img" }
        val files = listOf(
            CoverImagePolicy.CachedFile(h('a'), 10 * mb, 300),
            CoverImagePolicy.CachedFile(h('b'), 10 * mb, 100),
            CoverImagePolicy.CachedFile(h('c'), 10 * mb, 200),
            CoverImagePolicy.CachedFile("foreign.bin", 50 * mb, 1),
        )
        assertEquals(listOf(h('b')), CoverImagePolicy.evictions(files, budgetBytes = 24 * mb))
        assertEquals(listOf(h('b'), h('c')), CoverImagePolicy.evictions(files, budgetBytes = 10 * mb))
        assertTrue(CoverImagePolicy.evictions(files.take(2), budgetBytes = 24 * mb).isEmpty())
    }

    // ---------------------------------------------------------------- 接线守卫

    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }

    @Test fun loaderUsesBoundedStdlibHttpsWithPerHopValidation() {
        val loader = src("CoverImageLoader.kt")
        assertTrue(loader.contains("instanceFollowRedirects = false"))
        assertTrue("重定向逐跳复核", loader.contains("current = CoverImagePolicy.validateUrl(URL(URL(current), location).toString()) ?: return false"))
        assertTrue(loader.contains("if (declared > CoverImagePolicy.MAX_BYTES) return false"))
        assertTrue(loader.contains("if (total > CoverImagePolicy.MAX_BYTES) return false"))
        assertTrue("落盘前必须通过魔数嗅探", loader.contains("sniff(tmp) == null"))
        assertTrue(loader.contains("CoverImagePolicy.acceptableSource(bounds.outWidth, bounds.outHeight)"))
        assertTrue(loader.contains("withContext(Dispatchers.IO)"))
        val gradle = File("build.gradle.kts").let { if (it.exists()) it.readText() else File("android/app/build.gradle.kts").readText() }
        for (lib in listOf("coil", "glide", "picasso", "fresco")) assertFalse("不引入重依赖 $lib", gradle.contains(lib, ignoreCase = true))
    }

    @Test fun installSavesCoverIntoRoleDirWithoutBlockingOrOverwriting() {
        val plaza = src("VoicePlazaController.kt")
        val afterRegister = plaza.substringAfter("RoleManager.registerImportedRoleDetailed(").substringBefore("publish(\"安装完成\", 100)")
        assertTrue(afterRegister.contains("runCatching { CoverImageLoader.saveCoverInto(appCtx, entry.coverUrl, installedDir) }"))
        val loader = src("CoverImageLoader.kt")
        val save = loader.substringAfter("fun saveCoverInto(").substringBefore("private fun fetchToDisk(")
        assertTrue("用户自己放的头像 / 封面不覆盖", save.contains("RoleAvatar.find(roleDir) != null) return false"))
        assertTrue("沿用 RoleAvatar 的 cover.<ext> 约定", save.contains("File(roleDir, \"cover.\$ext\")"))
        assertTrue(save.contains(".getOrDefault(false)"))
        assertTrue(RoleAvatar.PREFER.contains("cover") && RoleAvatar.EXTS.containsAll(listOf("png", "jpg", "webp")))
    }

    @Test fun builtinGridShowsRealCoversWithLocalFirstFallback() {
        val screen = src("GlassRealModelScreen.kt")
        assertTrue(screen.contains("else RemoteCoverView(entry.name, entry.coverUrl, m)"))
        assertTrue(screen.contains("fallbackCoverUrl = entry.coverUrl"))
        assertFalse(screen.contains("else AstraArtwork("))
        val library = src("GlassModelLibrary.kt")
        val remote = library.substringAfter("internal fun RemoteCoverView(").substringBefore("/** 内嵌在网格里的虚线")
        assertTrue("失败才换成默认插画，加载中只铺底板", remote.contains("} else if (settled) {\n        AstraArtwork(AstraArt.forVoice(name), modifier)") &&
            remote.contains("ArtworkPlate(name, modifier)"))
        assertFalse("UI 层不得直接发起网络请求", remote.contains("HttpURLConnection"))
    }
}
