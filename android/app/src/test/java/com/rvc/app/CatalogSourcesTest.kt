package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.9.6 PR 4：自定义模型仓库订阅源——默认只有官方、公网 HTTPS 边界、合并不冒名、同一下载流程、免责声明。
 */
class CatalogSourcesTest {
    private fun src(rel: String): String = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private val official = ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL

    private fun entry(id: String) = UniversalVoiceCatalog.UniversalVoiceEntry(
        id = id, name = id,
        pth = UniversalVoiceCatalog.UniversalVoiceFile("https://example.com/$id.pth", "a".repeat(64), 1L),
        index = null, refF0Hz = null, recommendedPitch = 0, recommendedIndexRate = 0.3f,
        license = "MIT", licenseUrl = null, mirrors = emptyMap(), artifact = "pth", version = "v2",
        sampleRate = 40_000, f0 = 1, schema = 2,
    )

    @Test fun normalizeOnlyAcceptsPublicHttpsJson() {
        assertEquals("https://cdn.example.com/voices/catalog.json?v=2", CatalogSources.normalize("  https://CDN.Example.com/voices/catalog.json?v=2#top "))
        assertEquals("https://example.com:443/a.JSON".let { CatalogSources.normalize(it) }, "https://example.com/a.JSON")
        for (bad in listOf(
            "http://example.com/catalog.json", "https://example.com:8443/catalog.json", "https://localhost/catalog.json",
            "https://10.0.0.8/catalog.json", "https://192.168.1.2/catalog.json", "https://user@example.com/catalog.json",
            "https://example.com/catalog.txt", "https://example.com/", "ftp://example.com/catalog.json", "", null,
        )) assertNull(bad, CatalogSources.normalize(bad))
    }

    @Test fun addRejectsOfficialDuplicatesInvalidAndOverflow() {
        assertEquals("官方源已默认启用，无需重复添加", CatalogSources.add(emptyList(), official, official).error)
        val override = "https://raw.githubusercontent.com/someone/mirror/main/catalog.json"
        assertTrue(CatalogSources.add(emptyList(), override, override).error.orEmpty().startsWith("官方源"))
        assertTrue(CatalogSources.add(emptyList(), "http://x.com/c.json", official).error.orEmpty().startsWith("地址无效"))
        var list = emptyList<CatalogSources.Source>()
        for (i in 1..CatalogSources.MAX_CUSTOM) {
            val change = CatalogSources.add(list, "https://s$i.example.org/catalog.json", official)
            assertNull(change.error)
            list = change.sources
        }
        assertEquals("该源已在列表中", CatalogSources.add(list, "https://S1.example.org/catalog.json", official).error)
        assertEquals("最多添加 8 个自定义源", CatalogSources.add(list, "https://s99.example.org/catalog.json", official).error)
        assertTrue(list.all { it.enabled })
    }

    @Test fun toggleRemoveAndPersistRoundTrip() {
        val a = "https://a.example.com/catalog.json"
        val b = "https://b.example.com/x/catalog.json"
        var list = CatalogSources.add(CatalogSources.add(emptyList(), a, official).sources, b, official).sources
        list = CatalogSources.setEnabled(list, a, false)
        assertEquals(listOf(false, true), list.map { it.enabled })
        assertEquals(list, CatalogSources.decode(CatalogSources.encode(list)))
        assertEquals(listOf(b), CatalogSources.remove(list, a).map { it.url })
        assertEquals("b.example.com/x/catalog.json", CatalogSources.labelOf(b))
    }

    @Test fun decodeIsDefensiveAndNeverPresetsThirdParties() {
        assertTrue("默认只有官方：没存过就是空列表", CatalogSources.decode(null).isEmpty())
        assertTrue(CatalogSources.decode("not json").isEmpty())
        val stored = """[{"url":"https://ok.example.com/c.json"},{"url":"http://bad.example.com/c.json"},
            {"url":"https://ok.example.com/c.json"},{"url":"$official"},{"enabled":false}]"""
        assertEquals(listOf(CatalogSources.Source("https://ok.example.com/c.json", true)), CatalogSources.decode(stored))
        val many = (1..20).joinToString(",", "[", "]") { """{"url":"https://h$it.example.com/c.json"}""" }
        assertEquals(CatalogSources.MAX_CUSTOM, CatalogSources.decode(many).size)
        val code = src("CatalogSources.kt")
        assertFalse("源码里不写死任何第三方目录地址", Regex("\"https://[a-z]").containsMatchIn(code))
        assertTrue(src("GlassRealModelScreen.kt").contains(
            "CatalogSources.decode(AppPrefs.of(context, PrefStore.MAIN).getString(CatalogSources.PREF_KEY, null))",
        ))
    }

    @Test fun mergeKeepsOfficialFirstAndCustomCannotImpersonate() {
        val s1 = CatalogSources.Source("https://one.example.com/catalog.json")
        val s2 = CatalogSources.Source("https://two.example.com/catalog.json")
        val merged = CatalogSources.merge(
            listOf(entry("hutao"), entry("vctk")),
            listOf(s1 to listOf(entry("hutao"), entry("alpha")), s2 to listOf(entry("alpha"), entry("beta"))),
        )
        assertEquals(listOf("hutao", "vctk", "alpha", "beta"), merged.entries.map { it.id })
        assertEquals(mapOf("alpha" to s1.label, "beta" to s2.label), merged.origins)
        assertEquals(2, merged.droppedDuplicates)
    }

    @Test fun customFetchRechecksEveryRedirectHopAndReusesTheSameParser() {
        val client = src("GitHubVoiceCatalogClient.kt")
        val custom = client.substringAfter("fun fetchCustom(url: String): Result {").substringBefore("private fun open(")
        assertTrue(custom.contains("CatalogSources.normalize(url)"))
        assertTrue("每一跳都过公网 HTTPS 边界", custom.contains("PublicHttpsUrlPolicy.isPublicHttps(it)"))
        assertTrue(custom.contains("repeat(MAX_CUSTOM_REDIRECTS + 1)"))
        assertEquals(3, GitHubVoiceCatalogClient.MAX_CUSTOM_REDIRECTS)
        assertTrue(custom.contains("return parseBody(connection)"))
        val open = client.substringAfter("private fun open(").substringBefore("private fun parseBody(")
        assertTrue("不自动跟随重定向", open.contains("instanceFollowRedirects = false") && open.contains("useCaches = false"))
        val body = client.substringAfter("private fun parseBody(")
        assertTrue("2 MiB 上限", body.contains("require(total <= MAX_BYTES)") && body.contains("declared > MAX_BYTES"))
        assertTrue("同一套目录校验（许可 / SHA-256 / HTTPS 文件地址）", body.contains("UniversalVoiceCatalog.parse("))
        assertTrue("官方源仍只认 raw.githubusercontent.com", client.substringAfter("fun fetch(rawUrl: String): Result {")
            .substringBefore("fun fetchCustom(").contains("GitHubModelSource.fromRawCatalogUrl(rawUrl)"))
    }

    @Test fun libraryShowsDisclaimerAndCustomEntriesUseTheOfficialCardAndDownloadFlow() {
        val screen = src("GlassRealModelScreen.kt")
        val refresh = screen.substringAfter("fun refreshBuiltInModels(force: Boolean = false) {").substringBefore("fun startBuiltinDownload(")
        assertTrue(refresh.contains("ModelHubNetwork.fetchCustomCatalog(source.url)"))
        assertTrue("只拉已启用的源", refresh.contains("customSources.filter { it.enabled }"))
        assertTrue("复审 #8：按代际应用、官方失败沿用最近成功的官方列表", refresh.contains("CatalogSources.applyRefresh("))
        assertTrue(refresh.contains("?: return@launch"))
        assertTrue(refresh.contains("vm.setCustomCatalogIds(applied.origins.keys)"))
        val note = screen.substringAfter("if (customSources.any { it.enabled }) {").substringBefore("if (githubLoading && githubEntries.isEmpty())")
        assertTrue("启用自定义源时常驻免责声明", note.contains("Text(CatalogSources.DISCLAIMER"))
        assertEquals("自定义仓库内容由源维护者负责，请确保仅使用已获授权的音色模型", CatalogSources.DISCLAIMER)
        // 合并后的条目进同一个网格：同一张卡、同一个下载入口（SHA-256 校验在 VoicePlazaController 安装流程里）。
        assertEquals(1, Regex(Regex.escape("gridItems(visibleEntries, key = { \"builtin:\${it.id}\" })")).findAll(screen).count())
        assertTrue(screen.contains("if (entry.id in catalogOrigins) \"自定义源 · \$size\" else size"))
        assertTrue(src("VoicePlazaController.kt").contains("expectedSha256 = entry.pth.sha256,"))
    }

    @Test fun customEntriesNeverClaimUserRolesByName() {
        val link = src("RvcViewModel.kt").substringAfter("fun linkBuiltinCatalog(").substringBefore("\n    }\n")
        assertTrue(link.contains(".filter { (entryId, m) -> !m.legacy || entryId !in customIds }"))
    }

    @Test fun sourcesDialogKeepsOfficialLockedAndDeletesInTwoSteps() {
        val dialog = src("GlassCatalogSources.kt")
        assertTrue(dialog.contains("WhaleDialog("))
        assertTrue(dialog.contains("默认启用 · 不可删除"))
        assertTrue("删除需二次确认", dialog.contains("if (confirming) \"确认删除\" else \"删除\""))
        assertTrue("改动后由页面保存并在关闭时重新拉取", src("GlassRealModelScreen.kt").contains("if (sourcesChanged) {"))
        assertTrue("按钮带读屏动作说明", Regex("onClickLabel = ").findAll(dialog).count() >= 3)
        assertFalse(dialog.contains("Color("))
    }
}
