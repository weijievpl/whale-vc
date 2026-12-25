package com.rvc.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * 全芯片通用 .pth 音色广场解析模块（第 9 炮任务二）。
 *
 * 解析对象：第 8 炮交付的广场 catalog_v2.json 形态 —— schema=2，角色条目顶层带
 * `pth{url, sha256, size}` 与可选 `index{url, sha256, size}`，不依赖 SoC groupKey，
 * 骁龙 / 天玑 / 麒麟全通用。
 *
 * 与 PR #76 落地的 [Catalog]（android/app/src/main/java/com/rvc/app/Catalog.kt）的关系：
 * Catalog 只解析 `files` map（键为 SoC groupKey，如 "V69/42"，见 Catalog.compatibleRoles），
 * 没有任何顶层 pth/index 解析；本模块是**扩展而非重复**，不改动 Catalog.kt。
 * 门禁规则尽量与 Catalog.kt 对齐（出处见各处注释与分报告对照表）：
 *  - SHA-256：v2 只认 64 位小写十六进制（Catalog.canonicalSha256 的 v2 分支）；
 *  - 许可：仅接受严格 SPDX 白名单中的精确值（trim + lowercase 后比较）；未知值、
 *    自由文本、研究/非商用声明默认拒绝，不进入一键下载计划；
 *  - refF0Hz：70..500 Hz（Catalog.parse 与 RoleReferenceProfiler.writeCatalogReference
 *    的同一区间）；但本模块更严格——越界直接熔断条目，而 Catalog.kt 是静默置 null；
 *  - 镜像：只收 SharedDownloader.validateHttpsSource 放行的 HTTPS 源。
 *  许可准入：
 *  白名单外、含 research / non-commercial / CC BY-NC / “仅供…” / “非商业”等声明直接熔断。
 *
 * 纯 Kotlin + org.json，不引用任何 android.* API，可在纯 JVM 单测里跑。
 * 网络探测与下载不在本文件：见 UniversalVoiceImportPlan。
 *
 * 基线：WhaleVC main 0d24b738（2026-12-11 核对）。
 */
object UniversalVoiceCatalog {

    /** 单份广场目录正文上限，与 Catalog.MAX_CATALOG_BYTES 一致（Catalog.kt）。 */
    const val MAX_CATALOG_BYTES = 2 * 1024 * 1024

    /** 单份广场目录条目上限，与 Catalog.MAX_CATALOG_ENTRIES 一致（Catalog.kt）。 */
    const val MAX_CATALOG_ENTRIES = 4096

    /** 单个 .pth / .index 文件上限，与 SharedDownloader.MAX_DOWNLOAD_BYTES 一致（SharedDownloader.kt）。 */
    const val MAX_VOICE_FILE_BYTES = 2L * 1024 * 1024 * 1024

    /** 单个条目镜像上限，与 Catalog.parseRoleFile / Catalog.parse 的 16 上限一致。 */
    const val MAX_MIRRORS_PER_ENTRY = 16

    /** v2 SHA-256 只认 64 位小写十六进制，不做大小写归一（Catalog.canonicalSha256 的 v2 分支）。 */
    val SHA256_REGEX = Regex("[0-9a-f]{64}")

    /** 角色舒适基频合法区间（Catalog.parse 与 RoleReferenceProfiler.writeCatalogReference 同值）。 */
    const val MIN_REF_F0_HZ = 70f
    const val MAX_REF_F0_HZ = 500f

    /** M2 直导只接受的采样率（PthConvert.checkAdmissible，PthConvert.kt）。 */
    val SUPPORTED_SAMPLE_RATES = setOf(32000, 40000, 48000)

    /** M2 直导只接受的 RVC 版本（PthConvert.checkAdmissible，PthConvert.kt）。 */
    val SUPPORTED_VERSIONS = setOf("v1", "v2")

    /** 镜像优先级：先规范 pth.url，再按固定名次，最后其余镜像按名排序。 */
    private val MIRROR_PREFERENCE = listOf("huggingface", "modelscope")

    /**
     * 一键下载允许的 SPDX 标识符；比较前只做 trim + lowercase，禁止模糊匹配和自由文本。
     * GPL/LGPL 在此处表示许可证本身允许商业使用，不代表目录中的模型没有其他权利限制。
     */
    private val COMMERCIAL_LICENSE_ALLOWLIST = setOf(
        "apache-2.0", "mit", "bsd-2-clause", "bsd-3-clause", "cc0-1.0",
        "cc-by-4.0", "isc", "unlicense", "gpl-3.0", "gpl-3.0-only", "lgpl-3.0",
    )

    /** 明确的研究/非商用标记：命中即熔断（白名单之外的值同样默认拒绝）。 */
    private val NON_COMMERCIAL_MARKERS = listOf(
        "research", "non-commercial", "noncommercial", "cc-by-nc", "cc by-nc", "仅供", "非商业",
    )

    /** 校验通过的单个 .pth / .index 文件描述。 */
    data class UniversalVoiceFile(
        val url: String,
        val sha256: String,
        val size: Long,
        /** 同一个文件的别的下载地址（名字 → 地址），下不动时按顺序换。 */
        val mirrors: Map<String, String> = emptyMap(),
    )

    /** 校验通过的通用音色条目（不依赖 SoC groupKey）。 */
    data class UniversalVoiceEntry(
        val id: String,
        val name: String,
        val pth: UniversalVoiceFile,
        val index: UniversalVoiceFile?,
        val refF0Hz: Float?,
        val recommendedPitch: Int,
        val recommendedIndexRate: Float,
        val license: String,
        val licenseUrl: String?,
        val mirrors: Map<String, String>,
        val artifact: String,
        val version: String,
        val sampleRate: Int,
        val f0: Int,
        val schema: Int,
        val attribution: String? = null,
        val defaultPreset: ModelPreset? = null,
        /** 可选分类标签（如 男声/女声/角色），旧目录没有该字段时为空，向后兼容。 */
        val tags: List<String> = emptyList(),
        /**
         * 可选下载前试听（4–6 秒 .m4a/.mp3）。只收公网 HTTPS，不合规时置空、不影响条目本身；
         * 旧目录没有该字段时为 null，向后兼容。
         */
        val previewAudioUrl: String? = null,
        /** 试听放的是真人原声还是转换结果（目录字段 previewSource，可缺省）；没有试听时为 null。 */
        val previewSource: PreviewAudioPolicy.Source? = null,
    ) {
        /** 一键下载前置条件：许可已声明且可商用（与 Catalog.RoleEntry.canOneTapDownload 同义）。 */
        val canOneTapDownload: Boolean get() = hasMeaningfulLicense(license) && isCommerciallyUsable(license)
    }

    /** 解析通过的通用广场目录。 */
    data class UniversalVoiceCatalogData(
        val schema: Int,
        val voices: List<UniversalVoiceEntry>,
    )

    /** 被熔断的单个条目（其余条目不受影响，继续解析）。 */
    data class RejectedEntry(val id: String, val reason: String)

    /** 解析结果：整份目录级问题进 issues；单个条目级问题进 rejected，不阻断其余条目。 */
    data class ParseResult(
        val catalog: UniversalVoiceCatalogData?,
        val rejected: List<RejectedEntry>,
        val issues: List<String>,
    )

    /** 许可是否为白名单中的精确 SPDX 标识符。 */
    fun hasMeaningfulLicense(license: String?): Boolean {
        val normalized = license?.trim()?.lowercase() ?: return false
        return normalized in COMMERCIAL_LICENSE_ALLOWLIST
    }

    /** 许可是否可商用：白名单外或含研究/非商用标记都拒绝。 */
    fun isCommerciallyUsable(license: String?): Boolean {
        val normalized = license?.trim()?.lowercase() ?: return false
        return normalized in COMMERCIAL_LICENSE_ALLOWLIST &&
            NON_COMMERCIAL_MARKERS.none { normalized.contains(it) }
    }

    /**
     * 逐条校验一个已解析条目，返回全部不合格原因；空列表表示可进入下载计划。
     * 供下载前二次复核用（UniversalVoiceImportPlan.build 会先调它）。
     */
    fun checkEntry(entry: UniversalVoiceEntry): List<String> {
        val reasons = mutableListOf<String>()
        if (entry.schema != 2) reasons += "schema 必须为 2，实际 ${entry.schema}"
        if (!hasMeaningfulLicense(entry.license)) reasons += "license 未声明有效许可：${entry.license}"
        if (!isCommerciallyUsable(entry.license)) reasons += "license 未命中可商用 SPDX 白名单或含研究/非商用声明：${entry.license}"
        if (!entry.canOneTapDownload) reasons += "不满足一键下载许可门禁"
        checkFile(entry.pth, "pth", reasons)
        entry.index?.let { checkFile(it, "index", reasons) }
        entry.refF0Hz?.let {
            if (!it.isFinite() || it !in MIN_REF_F0_HZ..MAX_REF_F0_HZ) {
                reasons += "refF0Hz 超出 $MIN_REF_F0_HZ..$MAX_REF_F0_HZ Hz：$it"
            }
        }
        if (entry.artifact != "pth") reasons += "artifact 必须为 pth，实际 ${entry.artifact}"
        if (entry.version !in SUPPORTED_VERSIONS) reasons += "version 必须为 v1/v2，实际 ${entry.version}"
        if (entry.sampleRate !in SUPPORTED_SAMPLE_RATES) reasons += "sampleRate 必须为 32000/40000/48000，实际 ${entry.sampleRate}"
        if (entry.f0 != 1) reasons += "仅支持 f0=1 模型，实际 f0=${entry.f0}"
        runCatching { ArchivePathSafety.validateModelId(entry.id) }
            .onFailure { reasons += "id 不是合法单级目录名：${entry.id}" }
        if (entry.mirrors.size > MAX_MIRRORS_PER_ENTRY) reasons += "镜像超过 $MAX_MIRRORS_PER_ENTRY 个"
        return reasons
    }

    private fun checkFile(file: UniversalVoiceFile, label: String, reasons: MutableList<String>) {
        if (SharedDownloader.validateHttpsSource(label, file.url) == null) {
            reasons += "$label.url 必须是 HTTPS：${file.url}"
        }
        if (!SHA256_REGEX.matches(file.sha256)) reasons += "$label.sha256 必须是 64 位小写十六进制"
        if (file.size !in 1..MAX_VOICE_FILE_BYTES) reasons += "$label.size 必须为正整数且不超过 2 GiB：${file.size}"
    }

    /**
     * 解析 schema=2 通用广场目录正文。
     * 整份目录级错误（JSON 非法、schema 缺失/非 2、条目超限）返回 catalog=null；
     * 单个条目级错误只进 rejected，不阻断其余条目。
     */
    fun parse(text: String): ParseResult {
        val issues = mutableListOf<String>()
        if (text.toByteArray(Charsets.UTF_8).size > MAX_CATALOG_BYTES) {
            return ParseResult(null, emptyList(), listOf("广场目录超过 2 MiB"))
        }
        val root = try {
            JSONObject(text.trimStart().removePrefix("\uFEFF"))
        } catch (e: Exception) {
            return ParseResult(null, emptyList(), listOf("广场目录 JSON 非法：${e.message}"))
        }
        val schemaRaw = root.opt("schema") as? Number
        val schema = schemaRaw?.toDouble()?.takeIf { it.isFinite() && it % 1.0 == 0.0 }?.toInt()
        if (schema != 2) {
            return ParseResult(
                null, emptyList(),
                listOf("本模块只解析 schema=2 通用广场目录，实际 schema=${schemaRaw ?: "缺失"}"),
            )
        }
        val roles = root.optJSONArray("roles") ?: JSONArray()
        if (roles.length() > MAX_CATALOG_ENTRIES) {
            return ParseResult(null, emptyList(), listOf("广场目录条目超过 $MAX_CATALOG_ENTRIES"))
        }
        val voices = mutableListOf<UniversalVoiceEntry>()
        val rejected = mutableListOf<RejectedEntry>()
        for (i in 0 until roles.length()) {
            val obj = roles.optJSONObject(i)
            if (obj == null) {
                rejected += RejectedEntry("#$i", "条目不是 JSON 对象")
                continue
            }
            val id = obj.optString("id", "")
            try {
                voices += parseEntry(obj, schema)
            } catch (e: IllegalArgumentException) {
                rejected += RejectedEntry(id.ifEmpty { "#$i" }, e.message ?: "条目校验失败")
            } catch (e: Exception) {
                rejected += RejectedEntry(id.ifEmpty { "#$i" }, "条目解析失败：${e.message}")
            }
        }
        return ParseResult(UniversalVoiceCatalogData(schema, voices), rejected, issues)
    }

    private fun parseEntry(obj: JSONObject, schema: Int): UniversalVoiceEntry {
        val id = obj.optString("id", "")
        ArchivePathSafety.validateModelId(id)
        val license = if (obj.isNull("license")) null else obj.optString("license").trim().ifEmpty { null }
        require(hasMeaningfulLicense(license)) { "license 未声明有效许可" }
        require(isCommerciallyUsable(license)) { "license 未命中可商用 SPDX 白名单或含研究/非商用声明：$license" }
        val artifact = obj.optString("artifact", "pth").trim().lowercase()
        require(artifact == "pth") { "artifact 必须为 pth，实际 $artifact" }
        val version = obj.optString("version", "").trim().lowercase()
        require(version in SUPPORTED_VERSIONS) { "version 必须为 v1/v2，实际 ${version.ifEmpty { "缺失" }}" }
        val sampleRate = parseSampleRate(obj)
        val f0 = if (obj.isNull("f0")) 1 else obj.optInt("f0", 1)
        require(f0 == 1) { "仅支持 f0=1 模型，实际 f0=$f0" }
        val pth = parseFile(obj.optJSONObject("pth"), "pth")
        val index = if (obj.isNull("index")) null else parseFile(obj.optJSONObject("index"), "index")
        val refF0Hz = if (obj.isNull("refF0Hz")) {
            null
        } else {
            val value = (obj.opt("refF0Hz") as? Number)?.toFloat()
                ?: throw IllegalArgumentException("refF0Hz 不是数字")
            require(value.isFinite() && value in MIN_REF_F0_HZ..MAX_REF_F0_HZ) {
                "refF0Hz 超出 $MIN_REF_F0_HZ..$MAX_REF_F0_HZ Hz：$value"
            }
            value
        }
        val mirrors = parseMirrors(obj.optJSONObject("mirrors"))
        val licenseUrl = obj.optString("licenseUrl").takeIf {
            it.isNotBlank() && it.startsWith("https://", ignoreCase = true)
        }
        val attribution = if (obj.isNull("attribution")) null else obj.optString("attribution").trim().ifEmpty { null }
        fun parseTags(arr: org.json.JSONArray?): List<String> {
            if (arr == null) return emptyList()
            // 只接受短的纯文本标签：去空白、去重、最多 8 个、每个最多 12 个字符，坏值直接丢弃。
            return (0 until arr.length()).mapNotNull { i -> (arr.opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 12 } }
                .distinct().take(8)
        }
        val preset = obj.optJSONObject("defaultPreset")?.let { p ->
            val value = ModelPreset(
                key = p.optInt("pitch", p.optInt("key", 0)),
                rms = p.optDouble("rms", .25).toFloat(),
                idx = p.optDouble("index", p.optDouble("idx", .2)).toFloat(),
                prot = p.optDouble("protect", p.optDouble("prot", .4)).toFloat(),
                source = "builtin",
            )
            require(value.key in -24..24 && value.rms in 0f..1f && value.idx in 0f..1f && value.prot in 0f..1f) {
                "defaultPreset 参数超出范围"
            }
            value
        }
        val previewAudioUrl = PreviewAudioPolicy.validateUrl(obj.optString("previewAudioUrl").trim().takeIf { it.isNotEmpty() })
        val entry = UniversalVoiceEntry(
            id = id,
            name = obj.optString("name", id).ifBlank { id },
            pth = pth,
            index = index,
            refF0Hz = refF0Hz,
            recommendedPitch = obj.optInt("recommendedPitch", 0).coerceIn(-24, 24),
            recommendedIndexRate = (obj.opt("recommendedIndexRate") as? Number)?.toFloat()
                ?.takeIf { it.isFinite() && it in 0f..1f } ?: 0.75f,
            license = requireNotNull(license) { "license 缺失" },
            licenseUrl = licenseUrl,
            mirrors = mirrors,
            artifact = artifact,
            version = version,
            sampleRate = sampleRate,
            f0 = f0,
            schema = schema,
            attribution = attribution,
            defaultPreset = preset,
            tags = parseTags(obj.optJSONArray("tags")),
            previewAudioUrl = previewAudioUrl,
            previewSource = previewAudioUrl?.let { PreviewAudioPolicy.sourceOf(obj.optString("previewSource"), it) },
        )
        val problems = checkEntry(entry)
        require(problems.isEmpty()) { problems.joinToString("; ") }
        return entry
    }

    private fun parseSampleRate(obj: JSONObject): Int {
        val raw = obj.opt("sampleRate")
        val rate = when (raw) {
            is Number -> raw.toInt()
            is String -> when (raw.trim().lowercase()) {
                "32k" -> 32000
                "40k" -> 40000
                "48k" -> 48000
                else -> raw.trim().toIntOrNull()
            }
            else -> obj.optInt("sr", 0)
        }
        require(rate != null && rate in SUPPORTED_SAMPLE_RATES) {
            "sampleRate 必须为 32k/40k/48k，实际 ${raw ?: "缺失"}"
        }
        return requireNotNull(rate)
    }

    private fun parseFile(obj: JSONObject?, label: String): UniversalVoiceFile {
        require(obj != null) { "$label 缺失" }
        val url = SharedDownloader.validateHttpsSource(label, obj.optString("url", ""))?.url
            ?: throw IllegalArgumentException("$label.url 必须是 HTTPS")
        val sha256 = obj.optString("sha256", "")
        require(SHA256_REGEX.matches(sha256)) { "$label.sha256 必须是 64 位小写十六进制" }
        val size = obj.optLong("size", 0L)
        require(size in 1..MAX_VOICE_FILE_BYTES) { "$label.size 必须为正整数且不超过 2 GiB：$size" }
        return UniversalVoiceFile(url, sha256, size, parseMirrors(obj.optJSONObject("mirrors")))
    }

    private fun parseMirrors(obj: JSONObject?): Map<String, String> {
        val mirrors = LinkedHashMap<String, String>()
        if (obj == null) return mirrors
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val raw = obj.optString(key, "")
            SharedDownloader.validateHttpsSource(key, raw)?.let { mirrors[key] = it.url }
        }
        require(mirrors.size <= MAX_MIRRORS_PER_ENTRY) { "镜像超过 $MAX_MIRRORS_PER_ENTRY 个" }
        return mirrors
    }

    /**
     * 镜像优先级顺序（确定性，不依赖 JSONObject 的键顺序）：
     *  1. 规范 pth.url（canonical）；
     *  2. mirrors 中 huggingface、modelscope 依次；
     *  3. 其余镜像按名排序；
     *  4. 同一 URL 只保留首次出现。
     * 供 SharedDownloader.probeAndPick 探活选源。
     */
    fun rankedSources(entry: UniversalVoiceEntry): List<SharedDownloader.Source> =
        rankedSources(entry.pth, entry.mirrors)

    /** 一个文件的全部下载地址，排法同上。[shared] 是写在条目上、只指 .pth 的那一组。 */
    fun rankedSources(file: UniversalVoiceFile, shared: Map<String, String> = emptyMap()): List<SharedDownloader.Source> {
        val mirrors = file.mirrors + shared
        val ordered = ArrayList<SharedDownloader.Source>()
        val seenUrls = HashSet<String>()
        fun add(name: String, url: String) {
            val source = SharedDownloader.validateHttpsSource(name, url) ?: return
            if (seenUrls.add(source.url)) ordered += source
        }
        add("canonical", file.url)
        for (name in MIRROR_PREFERENCE) {
            mirrors[name]?.let { add(name, it) }
        }
        mirrors.keys.sorted()
            .filter { it !in MIRROR_PREFERENCE }
            .forEach { name -> mirrors[name]?.let { add(name, it) } }
        return ordered
    }

    /**
     * 对条目的全部候选源做并行探活，返回最快可达源；都不可达返回 null。
     * 需要联网，不在纯 JVM 单测里调用。
     */
    fun probeBestSource(entry: UniversalVoiceEntry): SharedDownloader.Source? =
        SharedDownloader.probeAndPick(rankedSources(entry))
}
