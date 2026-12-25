package com.rvc.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * UniversalVoiceCatalog / UniversalVoiceImportPlan 纯 JVM 单测。
 *
 * 不碰网络、不碰 Android API、不依赖真机与 Gradle 以外的任何环境：
 * 只用 org.json（testImplementation 已有 org.json:json:20160810）与 java.io.File。
 * 覆盖：schema=2 解析、无 index 兼容、HTTPS 校验、SHA-256/size 拦截、
 * unknown/非商用许可熔断、refF0Hz 范围校验、镜像优先级顺序、计划构建与本地复验。
 */
class UniversalVoiceCatalogTest {

    private val sha = "a".repeat(64)
    private val shaIndex = "b".repeat(64)

    private fun voiceFile(url: String, sha256: String, size: Long): JSONObject =
        JSONObject().put("url", url).put("sha256", sha256).put("size", size)

    private fun entry(fields: JSONObject = JSONObject()): JSONObject {
        val base = JSONObject()
            .put("id", "kiki-v1-40k")
            .put("name", "kikiV1")
            .put("artifact", "pth")
            .put("version", "v1")
            .put("sampleRate", "40k")
            .put("f0", 1)
            .put("pth", voiceFile("https://huggingface.co/licyk/rvc-model/resolve/main/kikiV1.pth", sha, 55_025_320L))
            .put("index", voiceFile("https://huggingface.co/licyk/rvc-model/resolve/main/kikiV1.index", shaIndex, 58_956_235L))
            .put("refF0Hz", 210)
            .put("recommendedPitch", 0)
            .put("recommendedIndexRate", 0.75)
            .put("license", "MIT")
            .put("licenseUrl", "https://example.com/LICENSE")
            .put("mirrors", JSONObject().put("huggingface", "https://huggingface.co/licyk/rvc-model/resolve/main/kikiV1.pth"))
        val keys = fields.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (fields.isNull(key)) base.put(key, JSONObject.NULL) else base.put(key, fields.get(key))
        }
        return base
    }

    private fun catalog(vararg entries: JSONObject, schema: Any = 2): String {
        val roles = JSONArray()
        entries.forEach { roles.put(it) }
        return JSONObject().put("schema", schema).put("roles", roles).toString()
    }

    private fun singleEntry(fields: JSONObject = JSONObject()): UniversalVoiceCatalog.UniversalVoiceEntry {
        val result = UniversalVoiceCatalog.parse(catalog(entry(fields)))
        assertTrue("解析不应有目录级问题：${result.issues}", result.issues.isEmpty())
        assertTrue("条目不应被熔断：${result.rejected}", result.rejected.isEmpty())
        return result.catalog!!.voices.single()
    }

    private fun rejectedIds(fields: JSONObject = JSONObject()): List<UniversalVoiceCatalog.RejectedEntry> {
        val result = UniversalVoiceCatalog.parse(catalog(entry(fields)))
        assertTrue("目录本身应解析成功：${result.issues}", result.catalog != null)
        return result.rejected
    }

    private fun tempDir(tag: String): File = Files.createTempDirectory("uvc-$tag-").toFile()

    // ---------- schema=2 解析 ----------

    @Test
    fun schema2EntryWithPthAndIndexParses() {
        val voice = singleEntry()
        assertEquals("kiki-v1-40k", voice.id)
        assertEquals("kikiV1", voice.name)
        assertEquals("https://huggingface.co/licyk/rvc-model/resolve/main/kikiV1.pth", voice.pth.url)
        assertEquals(sha, voice.pth.sha256)
        assertEquals(55_025_320L, voice.pth.size)
        assertNotNull(voice.index)
        assertEquals(shaIndex, voice.index!!.sha256)
        assertEquals(58_956_235L, voice.index!!.size)
        assertEquals(210f, voice.refF0Hz!!, 0.001f)
        assertEquals("MIT", voice.license)
        assertEquals(40000, voice.sampleRate)
        assertEquals("v1", voice.version)
        assertEquals(1, voice.f0)
        assertTrue(voice.canOneTapDownload)
        assertTrue(UniversalVoiceCatalog.checkEntry(voice).isEmpty())
    }

    @Test
    fun optionalCoverAndDefaultPresetParseWithStrictRanges() {
        val voice = singleEntry(JSONObject()
            .put("coverUrl", "https://cdn.example.com/kiki.webp")
            .put("defaultPreset", JSONObject().put("pitch", 4).put("rms", .3).put("index", .2).put("protect", .4)))
        assertEquals("https://cdn.example.com/kiki.webp", voice.coverUrl)
        assertEquals(4, voice.defaultPreset?.key)
        assertEquals(.2f, voice.defaultPreset?.idx ?: -1f, .001f)
    }

    @Test
    fun optionalTagsParseAndStayBackwardCompatible() {
        assertTrue(singleEntry().tags.isEmpty())
        val voice = singleEntry(JSONObject().put("tags", JSONArray().put("女声").put(" 角色 ").put("女声").put(3).put("").put("x".repeat(13))))
        assertEquals(listOf("女声", "角色"), voice.tags)
        val many = JSONArray().also { a -> (1..12).forEach { a.put("t$it") } }
        assertEquals(8, singleEntry(JSONObject().put("tags", many)).tags.size)
        assertTrue(singleEntry(JSONObject().put("tags", "男声")).tags.isEmpty())
    }

    @Test
    fun invalidCoverUrlAndPresetAreRejected() {
        assertEquals(1, rejectedIds(JSONObject().put("coverUrl", "http://example.com/a.webp")).size)
        assertEquals(1, rejectedIds(JSONObject().put("defaultPreset", JSONObject().put("pitch", 99))).size)
    }

    @Test
    fun schema1CatalogRejectedAsWhole() {
        val result = UniversalVoiceCatalog.parse(catalog(entry(), schema = 1))
        assertNull(result.catalog)
        assertTrue(result.issues.isNotEmpty())
    }

    @Test
    fun unknownSchemaRejectedAsWhole() {
        val result = UniversalVoiceCatalog.parse(catalog(entry(), schema = 99))
        assertNull(result.catalog)
        assertTrue(result.issues.isNotEmpty())
    }

    @Test
    fun invalidJsonRejectedAsWhole() {
        val result = UniversalVoiceCatalog.parse("{not json")
        assertNull(result.catalog)
        assertTrue(result.issues.isNotEmpty())
    }

    @Test
    fun oneBadEntryDoesNotBlockOtherEntries() {
        val good = entry()
        val bad = entry(JSONObject().put("license", "unknown"))
        val result = UniversalVoiceCatalog.parse(catalog(good, bad))
        assertEquals(1, result.catalog!!.voices.size)
        assertEquals("kiki-v1-40k", result.catalog!!.voices.single().id)
        assertEquals(1, result.rejected.size)
    }

    // ---------- 无 index 兼容 ----------

    @Test
    fun entryWithoutIndexIsCompatible() {
        val voice = singleEntry(JSONObject().put("index", JSONObject.NULL))
        assertNull(voice.index)
        assertTrue(UniversalVoiceCatalog.checkEntry(voice).isEmpty())
        val dir = tempDir("no-index")
        try {
            val plan = UniversalVoiceImportPlan.build(voice, dir)
            assertNull(plan.indexDest)
            assertFalse(plan.steps.any { it.kind == UniversalVoiceImportPlan.ImportStepKind.DOWNLOAD_INDEX })
            assertTrue(plan.steps.any { it.kind == UniversalVoiceImportPlan.ImportStepKind.DOWNLOAD_PTH })
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------- HTTPS / SHA-256 / size 拦截 ----------

    @Test
    fun httpPthUrlRejected() {
        val rejected = rejectedIds(
            JSONObject().put("pth", voiceFile("http://example.com/kikiV1.pth", sha, 1024)),
        )
        assertEquals(1, rejected.size)
        assertTrue(rejected.single().reason.contains("HTTPS"))
    }

    @Test
    fun uppercaseSha256Rejected() {
        val rejected = rejectedIds(
            JSONObject().put("pth", voiceFile("https://example.com/kikiV1.pth", "A".repeat(64), 1024)),
        )
        assertEquals(1, rejected.size)
        assertTrue(rejected.single().reason.contains("sha256"))
    }

    @Test
    fun shortSha256Rejected() {
        val rejected = rejectedIds(
            JSONObject().put("pth", voiceFile("https://example.com/kikiV1.pth", "abc123", 1024)),
        )
        assertEquals(1, rejected.size)
    }

    @Test
    fun zeroSizeRejected() {
        val rejected = rejectedIds(
            JSONObject().put("pth", voiceFile("https://example.com/kikiV1.pth", sha, 0)),
        )
        assertEquals(1, rejected.size)
        assertTrue(rejected.single().reason.contains("size"))
    }

    @Test
    fun indexWithHttpUrlRejected() {
        val rejected = rejectedIds(
            JSONObject().put("index", voiceFile("http://example.com/kikiV1.index", shaIndex, 1024)),
        )
        assertEquals(1, rejected.size)
    }

    // ---------- 许可熔断 ----------

    @Test
    fun unknownLicenseRejected() {
        val rejected = rejectedIds(JSONObject().put("license", "unknown"))
        assertEquals(1, rejected.size)
        assertTrue(singleEntry().canOneTapDownload)
    }

    @Test
    fun nullLicenseRejected() {
        val rejected = rejectedIds(JSONObject().put("license", JSONObject.NULL))
        assertEquals(1, rejected.size)
    }

    @Test
    fun nonCommercialLicenseRejected() {
        assertEquals(1, rejectedIds(JSONObject().put("license", "CC BY-NC 4.0")).size)
        assertEquals(1, rejectedIds(JSONObject().put("license", "MIT（仅供研究使用）")).size)
        assertFalse(UniversalVoiceCatalog.isCommerciallyUsable("CC BY-NC 4.0"))
        val allowed = listOf(
            "Apache-2.0", "MIT", "BSD-2-Clause", "BSD-3-Clause", "CC0-1.0", "CC-BY-4.0",
            "ISC", "Unlicense", "GPL-3.0", "GPL-3.0-only", "LGPL-3.0",
        )
        for (license in allowed) {
            assertTrue(license, singleEntry(JSONObject().put("license", "  ${license.lowercase()}  ")).canOneTapDownload)
        }
        val denied = listOf(
            "Research Only", "unknown", "Custom commercial license", "Apache-2.0 OR MIT",
            "MIT research", "MIT non-commercial", "MIT noncommercial", "MIT 仅供测试", "MIT 非商业",
        )
        for (license in denied) {
            assertFalse(license, UniversalVoiceCatalog.isCommerciallyUsable(license))
            assertFalse(license, singleEntry().copy(license = license).canOneTapDownload)
            assertEquals(license, 1, rejectedIds(JSONObject().put("license", license)).size)
        }
        assertTrue(UniversalVoiceCatalog.isCommerciallyUsable("MIT"))
        assertFalse(UniversalVoiceCatalog.hasMeaningfulLicense("unknown"))
        assertTrue(UniversalVoiceCatalog.hasMeaningfulLicense("Apache-2.0"))
    }

    // ---------- refF0Hz 范围校验 ----------

    @Test
    fun outOfRangeRefF0HzRejected() {
        assertEquals(1, rejectedIds(JSONObject().put("refF0Hz", 1200)).size)
        assertEquals(1, rejectedIds(JSONObject().put("refF0Hz", 69)).size)
        assertEquals(1, rejectedIds(JSONObject().put("refF0Hz", 501)).size)
    }

    @Test
    fun refF0HzBoundariesAccepted() {
        assertEquals(70f, singleEntry(JSONObject().put("refF0Hz", 70)).refF0Hz!!, 0.001f)
        assertEquals(500f, singleEntry(JSONObject().put("refF0Hz", 500)).refF0Hz!!, 0.001f)
        assertNull(singleEntry(JSONObject().put("refF0Hz", JSONObject.NULL)).refF0Hz)
    }

    // ---------- 镜像优先级顺序 ----------

    @Test
    fun mirrorPriorityOrderIsDeterministic() {
        val mirrors = JSONObject()
            .put("modelscope", "https://modelscope.cn/models/x/kikiV1.pth")
            .put("zzz-other", "https://other.example/kikiV1.pth")
            .put("huggingface", "https://huggingface.co/licyk/rvc-model/resolve/main/kikiV1.pth")
            .put("aaa-other", "https://aaa.example/kikiV1.pth")
            .put("empty", "")
        val voice = singleEntry(JSONObject().put("mirrors", mirrors))
        val sources = UniversalVoiceCatalog.rankedSources(voice)
        // canonical pth.url 与 huggingface 镜像同一 URL，去重后只出现一次且排第一
        assertEquals("canonical", sources.first().name)
        assertEquals("https://huggingface.co/licyk/rvc-model/resolve/main/kikiV1.pth", sources.first().url)
        assertEquals(listOf("canonical", "modelscope", "aaa-other", "zzz-other"), sources.map { it.name })
    }

    // ---------- 计划构建与本地复验 ----------

    @Test
    fun buildPlanContainsDownloadAndReferenceSteps() {
        val dir = tempDir("plan")
        try {
            val plan = UniversalVoiceImportPlan.build(singleEntry(), dir)
            assertEquals("kiki-v1-40k", plan.roleId)
            assertEquals(File(File(dir, "roles"), "kiki-v1-40k"), plan.roleDir)
            assertEquals(File(File(dir, ".universal-voice-kiki-v1-40k"), "kiki-v1-40k.pth"), plan.pthDest)
            assertNotNull(plan.indexDest)
            assertEquals(55_025_320L + 58_956_235L, plan.totalBytes)
            val kinds = plan.steps.map { it.kind }
            assertEquals(
                listOf(
                    UniversalVoiceImportPlan.ImportStepKind.PROBE_SOURCES,
                    UniversalVoiceImportPlan.ImportStepKind.DOWNLOAD_PTH,
                    UniversalVoiceImportPlan.ImportStepKind.DOWNLOAD_INDEX,
                    UniversalVoiceImportPlan.ImportStepKind.VERIFY_FILES,
                    UniversalVoiceImportPlan.ImportStepKind.INSPECT_PTH,
                    UniversalVoiceImportPlan.ImportStepKind.QUANTIZE_AND_REGISTER,
                    UniversalVoiceImportPlan.ImportStepKind.WRITE_REFERENCE,
                ),
                kinds,
            )
            val handoff = UniversalVoiceImportPlan.quantizeHandoff(plan)
            assertEquals(plan.pthDest, handoff.pthFile)
            assertEquals("kiki-v1-40k", handoff.suggestedVid)
            assertEquals(40000, handoff.sampleRate)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun buildPlanRejectsIneligibleEntry() {
        val parsed = UniversalVoiceCatalog.parse(
            catalog(entry(JSONObject().put("license", "unknown"))),
        )
        assertEquals(1, parsed.rejected.size)
        val bad = UniversalVoiceCatalog.UniversalVoiceEntry(
            id = "bad", name = "bad",
            pth = UniversalVoiceCatalog.UniversalVoiceFile("https://example.com/a.pth", sha, 100),
            index = null, refF0Hz = null, recommendedPitch = 0, recommendedIndexRate = 0.75f,
            license = "unknown", licenseUrl = null, mirrors = emptyMap(),
            artifact = "pth", version = "v1", sampleRate = 40000, f0 = 1, schema = 2,
        )
        try {
            UniversalVoiceImportPlan.build(bad, tempDir("bad-plan"))
            fail("不合格条目建计划必须抛错")
        } catch (_: IllegalArgumentException) {
            // 预期：许可熔断
        }
    }

    @Test
    fun sha256HexMatchesKnownVectorAndVerifyDetectsMismatch() {
        val dir = tempDir("verify")
        try {
            val file = File(dir, "abc.txt").apply { writeText("abc") }
            assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                UniversalVoiceImportPlan.sha256Hex(file),
            )
            assertTrue(UniversalVoiceImportPlan.verifyDownloaded(file, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", 3L))
            assertFalse(UniversalVoiceImportPlan.verifyDownloaded(file, "a".repeat(64), 3L))
            assertFalse(UniversalVoiceImportPlan.verifyDownloaded(file, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", 4L))
            assertFalse(UniversalVoiceImportPlan.verifyDownloaded(File(dir, "missing.bin"), "a".repeat(64), 1L))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun previewAudioUrlIsOptionalAndOnlyPublicHttps() {
        assertNull("旧目录没有该字段", singleEntry().previewAudioUrl)
        val url = "https://github.com/weijievpl/whale-vc-models/releases/download/voices-v1/maobailing.m4a"
        assertEquals(url, singleEntry(JSONObject().put("previewAudioUrl", url)).previewAudioUrl)
        for (bad in listOf("http://example.com/a.mp3", "https://192.168.1.2/a.m4a", "https://localhost/a.mp3", "https://example.com:8443/a.mp3", "not a url")) {
            val entry = singleEntry(JSONObject().put("previewAudioUrl", bad))
            assertNull("不合规的试听地址只置空、不熔断条目：$bad", entry.previewAudioUrl)
            assertNull("没有试听就没有来源", entry.previewSource)
        }
    }

    @Test
    fun theCatalogSaysWhatThePreviewIsAndOldOfficialCatalogsAreRecognisedByFile() {
        val base = "https://raw.githubusercontent.com/weijievpl/whale-vc-models/main/previews/"
        fun source(url: String, declared: String? = null) =
            singleEntry(JSONObject().put("previewAudioUrl", url).apply { declared?.let { put("previewSource", it) } }).previewSource
        for (id in listOf("vctk_p226_male", "vctk_p274_male", "vctk_p280_mature_female", "vctk_p323_young_female", "vctk_p340_young_female")) {
            assertEquals("$id 是真人录音", PreviewAudioPolicy.Source.SPEAKER, source("$base$id.m4a"))
            assertEquals("带版本参数也认得", PreviewAudioPolicy.Source.SPEAKER, source("$base$id.m4a?v=20261218"))
        }
        for (id in listOf("yinlai_female_gentle", "yinlai_female_bright", "yinlai_male_deep", "yinlai_male_young", "maobailing", "rio")) {
            assertEquals("$id 是转换结果", PreviewAudioPolicy.Source.CONVERSION, source("$base$id.m4a?v=20261218"))
        }
        assertEquals("以后换成转换结果，目录说了算", PreviewAudioPolicy.Source.CONVERSION, source("${base}vctk_p226_male.m4a", "conversion"))
    }

    @Test
    fun aPreviewNobodyVouchesForIsNeverShownAsAConversion() {
        val url = "https://example.com/previews/vctk_p226_male.m4a"
        assertEquals("别人的源同名文件不沾官方的光", PreviewAudioPolicy.Source.UNKNOWN, PreviewAudioPolicy.sourceOf(null, url))
        assertEquals(PreviewAudioPolicy.Source.SPEAKER, PreviewAudioPolicy.sourceOf(" Speaker ", url))
        assertEquals("看不懂的取值算没写明", PreviewAudioPolicy.Source.UNKNOWN, PreviewAudioPolicy.sourceOf("real", url))
        assertEquals("空串等于没写", PreviewAudioPolicy.Source.UNKNOWN, PreviewAudioPolicy.sourceOf("", null))
        assertTrue(PreviewAudioPolicy.Source.SPEAKER.note.contains("非变声结果"))
        assertTrue(PreviewAudioPolicy.Source.CONVERSION.note.contains("非男转女"))
    }
}
