package com.rvc.app

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 在线目录(catalog.json)拉取与解析。
 *
 * 索引文件放在 rvc-mobile-share 仓库根目录(魔塔/抱脸各一份),App 先拉这个小 JSON,
 * 再按本机 SoC 过滤出能跑的共享件/角色,最后走 SharedDownloader 下载。
 */
object Catalog {
    private const val TAG = "Catalog"
    private const val CONNECT_TIMEOUT_MS = 5000
    private const val READ_TIMEOUT_MS = 30000
    private const val MAX_CATALOG_BYTES = 2 * 1024 * 1024
    private const val MAX_CATALOG_ENTRIES = 4096
    private const val MAX_CATALOG_DOWNLOAD_BYTES = 2L * 1024 * 1024 * 1024

    data class Device(val soc: String, val socId: Int, val v: String)

    data class SharedEntry(
        val id: String,
        val name: String,
        val soc: String,
        val version: Int,
        val file: String,
        val sha256: String,
        val size: Long,
        val mirrors: Map<String, String>
    )

    data class RoleFile(
        val file: String,
        val sha256: String,
        val size: Long,
        val mirrors: Map<String, String>,
        val parts: List<String> = emptyList()
    )

    data class RoleEntry(
        val id: String,
        val name: String,
        val license: String?,
        val permission: String,
        val sourceAuthor: String?,
        val files: Map<String, RoleFile>,
        val author: String? = null,
        val desc: String = "",
        val sr: Int = 0,
        val refF0Hz: Float? = null,
        val recommendedPitch: Int = 0,
        val recommendedIndexRate: Float = 0.75f,
        val licenseUrl: String? = null,
        val artifact: String = "pth",
        val mirrors: Map<String, String> = emptyMap(),
        val schema: Int = 1,
    ) {
        /** A v2 catalog must declare a meaningful license before one-tap download. */
        val canOneTapDownload: Boolean
            get() = schema < 2 || hasMeaningfulLicense(license)
    }

    data class CatalogData(
        val schema: Int,
        val appMinVersion: String,
        val devices: Map<String, Device>,
        val shared: List<SharedEntry>,
        val roles: List<RoleEntry>,
        val pitch: List<RoleFile> = emptyList()
    )

    data class CheckIssue(val level: Level, val message: String) {
        enum class Level { ERROR, WARNING }
    }

    private val CATALOG_URLS = listOf(
        Triple("huggingface",
            "https://huggingface.co/riorgord/rvc-mobile-share/resolve/main/catalog.json", true),
        Triple("modelscope",
            "https://www.modelscope.cn/models/rirogord/rvc-mobile-share/resolve/master/catalog.json", true)
    )

    fun validate(text: String): List<CheckIssue> {
        val issues = mutableListOf<CheckIssue>()
        val t = text.trimStart().removePrefix("\uFEFF")
        if (t.startsWith("<")) issues += CheckIssue(CheckIssue.Level.ERROR, "清单不是 JSON（收到了网页）")
        if (t.contains("version https://git-lfs.github.com")) issues += CheckIssue(CheckIssue.Level.ERROR, "清单是 Git LFS 指针，不是真实内容")
        val root = try { JSONObject(t) } catch (e: Exception) {
            issues += CheckIssue(CheckIssue.Level.ERROR, "清单 JSON 非法：${e.message}")
            return issues
        }
        val roles = root.optJSONArray("roles")
        if (roles == null || roles.length() == 0) issues += CheckIssue(CheckIssue.Level.ERROR, "清单中没有任何角色")
        val seen = mutableSetOf<String>()
        for (i in 0 until (roles?.length() ?: 0)) {
            val r = roles?.optJSONObject(i) ?: continue
            val id = r.optString("id", "")
            if (id.isBlank()) { issues += CheckIssue(CheckIssue.Level.ERROR, "第 ${i + 1} 个角色缺少 id"); continue }
            if (!seen.add(id)) issues += CheckIssue(CheckIssue.Level.WARNING, "角色 id 重复：$id")
            val files = r.optJSONObject("files")
            if (files == null || files.length() == 0) issues += CheckIssue(CheckIssue.Level.WARNING, "角色 $id 没有 files")
            files?.keys()?.forEach { key ->
                val f = files.optJSONObject(key) ?: return@forEach
                if (f.optString("sha256", "").isBlank()) issues += CheckIssue(CheckIssue.Level.WARNING, "角色 $id 的文件 $key 缺少 sha256")
                if (f.optLong("size", 0) <= 0) issues += CheckIssue(CheckIssue.Level.WARNING, "角色 $id 的文件 $key 缺少 size")
            }
        }
        return issues
    }

    private val NON_DECLARED_LICENSES = setOf("", "unknown", "tbd", "n/a", "na", "none", "null", "noassertion", "unlicensed", "proprietary", "all rights reserved", "-", "?")

    private fun hasMeaningfulLicense(license: String?): Boolean {
        val normalized = license?.trim()?.lowercase() ?: return false
        return normalized !in NON_DECLARED_LICENSES && !normalized.startsWith("unknown")
    }

    private fun inferredLegacySchema(root: JSONObject): Int {
        // Preserve schema-1 JSON that predates the version field, but fail closed if an unversioned
        // payload already carries v2-only metadata such as artifact/licenseUrl/refF0Hz.
        val v2Keys = setOf("refF0Hz", "recommendedPitch", "recommendedIndexRate", "licenseUrl", "artifact", "mirrors")
        val roles = root.optJSONArray("roles") ?: return 1
        for (i in 0 until roles.length()) {
            val role = roles.optJSONObject(i) ?: continue
            if (v2Keys.any { key -> role.has(key) && !role.isNull(key) }) return 2
        }
        return 1
    }

    private fun schemaValue(root: JSONObject): Int? {
        if (!root.has("schema") || root.isNull("schema")) return inferredLegacySchema(root)
        val raw = root.opt("schema") as? Number ?: return null
        val value = raw.toDouble()
        if (!value.isFinite() || value % 1.0 != 0.0) return null
        return value.toInt().takeIf { it == 1 || it == 2 }
    }

    internal fun shouldAllowEmptyRolesOnly(issues: List<CheckIssue>, root: JSONObject?): Boolean =
        issues.isNotEmpty() && issues.all {
            it.level == CheckIssue.Level.ERROR && it.message == "清单中没有任何角色"
        } && root != null && schemaValue(root) != null && (root.optJSONArray("shared")?.length() ?: 0) > 0

    private fun canonicalSha256(raw: String, schema: Int): String? {
        // v1 historically normalized hex case; preserve that wire-compatibility. v2 is canonical lowercase.
        val normalized = if (schema == 1) raw.lowercase() else raw
        return normalized.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
    }

    private fun parseRoleFile(f: JSONObject, schema: Int): RoleFile {
        val mirrors = mutableMapOf<String, String>()
        val m = f.optJSONObject("mirrors") ?: JSONObject()
        val mKeys = m.keys()
        while (mKeys.hasNext()) {
            val mk = mKeys.next()
            SharedDownloader.validateHttpsSource(mk, m.getString(mk))?.let { mirrors[mk] = it.url }
        }
        require(mirrors.size <= 16) { "角色镜像过多" }
        val roleSize = f.optLong("size")
        val roleSha = canonicalSha256(f.optString("sha256"), schema)
        require(roleSize in 1..MAX_CATALOG_DOWNLOAD_BYTES && roleSha != null) {
            "角色目录中的大小或 SHA-256 无效"
        }
        val partsJson = f.optJSONArray("parts") ?: JSONArray()
        require(partsJson.length() <= 4096) { "角色分片数过多" }
        val parts = (0 until partsJson.length()).mapNotNull { i ->
            val raw = partsJson.optString(i)
            SharedDownloader.validateHttpsSource("part-$i", raw)?.url
                ?: throw IllegalArgumentException("分片 URL 必须是 HTTPS")
        }
        return RoleFile(f.optString("file"), roleSha, roleSize, mirrors, parts)
    }

    /** 拉 catalog.json,成功返回解析结果,失败返回 null。 */
    fun fetch(): CatalogData? {
        val trusted = CATALOG_URLS.filter { it.third }.mapNotNull { (name, url, _) ->
            SharedDownloader.validateHttpsSource(name, url)
        }
        val src = SharedDownloader.probeAndPick(trusted) ?: return null
        return try {
            val conn = openFollowingHttpsRedirects(src.url)
            try {
                if (conn.responseCode in 200..299) {
                    val bytes = conn.inputStream.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(16 * 1024)
                        var total = 0
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            require(total <= MAX_CATALOG_BYTES) { "在线目录超过 2 MiB" }
                            out.write(buffer, 0, n)
                        }
                        out.toByteArray()
                    }
                    val text = bytes.toString(Charsets.UTF_8)
                    val issues = validate(text)
                    val root = runCatching { JSONObject(text.trimStart().removePrefix("\uFEFF")) }.getOrNull()
                    val allowEmptyRoles = shouldAllowEmptyRolesOnly(issues, root)
                    if (issues.any { it.level == CheckIssue.Level.ERROR } && !allowEmptyRoles) {
                        throw IllegalArgumentException(issues.filter { it.level == CheckIssue.Level.ERROR }.joinToString("; ") { it.message })
                    }
                    if (allowEmptyRoles) Log.w(TAG, "catalog has no roles; allowing a supported shared-only catalog")
                    parse(text)
                } else {
                    Log.w(TAG, "fetch ${src.name} code=${conn.responseCode}")
                    null
                }
            } finally { conn.disconnect() }
        } catch (e: Exception) {
            Log.w(TAG, "fetch failed: $e")
            null
        }
    }

    private fun openFollowingHttpsRedirects(raw: String): HttpURLConnection {
        var url = SharedDownloader.validateHttpsSource("catalog", raw)?.url ?: error("目录 URL 必须是 HTTPS")
        repeat(5) { hop ->
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            if (code !in 300..399) return conn
            val location = conn.getHeaderField("Location")
            conn.disconnect()
            require(hop < 4 && !location.isNullOrBlank()) { "目录重定向无效" }
            url = SharedDownloader.validateHttpsSource("catalog-redirect", URL(URL(url), location).toString())?.url
                ?: error("目录重定向目标必须是 HTTPS")
        }
        error("目录重定向过多")
    }

    fun parse(text: String): CatalogData? {
        return try {
            val root = JSONObject(text)

            val schema = schemaValue(root) ?: throw IllegalArgumentException("不支持或格式无效的目录 schema")
            val devices = mutableMapOf<String, Device>()
            val dObj = root.optJSONObject("devices") ?: JSONObject()
            val dKeys = dObj.keys()
            while (dKeys.hasNext()) {
                val soc = dKeys.next()
                val v = dObj.getJSONObject(soc)
                devices[soc] = Device(soc, v.optInt("soc_id"), v.optString("v"))
            }

            val shared = mutableListOf<SharedEntry>()
            val sArr = root.optJSONArray("shared") ?: JSONArray()
            require(sArr.length() <= MAX_CATALOG_ENTRIES) { "共享件目录条目过多" }
            for (i in 0 until sArr.length()) {
                val o = sArr.getJSONObject(i)
                val mirrors = mutableMapOf<String, String>()
                val m = o.optJSONObject("mirrors") ?: JSONObject()
                val mKeys = m.keys()
                while (mKeys.hasNext()) {
                    val k = mKeys.next()
                    SharedDownloader.validateHttpsSource(k, m.getString(k))?.let { mirrors[k] = it.url }
                }
                require(shared.size < MAX_CATALOG_ENTRIES) { "目录共享件条目过多" }
                require(mirrors.size <= 16) { "共享件镜像过多" }
                val sharedSize = o.optLong("size")
                val sharedSha = canonicalSha256(o.optString("sha256"), schema)
                require(sharedSize in 1..MAX_CATALOG_DOWNLOAD_BYTES && sharedSha != null) {
                    "共享件目录中的大小或 SHA-256 无效"
                }
                shared.add(SharedEntry(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    soc = o.optString("soc"),
                    version = o.optInt("version", 1),
                    file = o.optString("file"),
                    sha256 = sharedSha,
                    size = sharedSize,
                    mirrors = mirrors
                ))
            }

            val roles = mutableListOf<RoleEntry>()
            val rArr = root.optJSONArray("roles") ?: JSONArray()
            require(rArr.length() <= MAX_CATALOG_ENTRIES) { "角色目录条目过多" }
            for (i in 0 until rArr.length()) {
                val o = rArr.getJSONObject(i)
                val files = mutableMapOf<String, RoleFile>()
                val fo = o.optJSONObject("files") ?: JSONObject()
                val fKeys = fo.keys()
                while (fKeys.hasNext()) {
                    val key = fKeys.next()
                    val f = fo.getJSONObject(key)
                    require(files.size < MAX_CATALOG_ENTRIES) { "角色文件目录条目过多" }
                    files[key] = parseRoleFile(f, schema)
                }
                val roleMirrors = mutableMapOf<String, String>()
                val roleMirrorObject = o.optJSONObject("mirrors") ?: JSONObject()
                val roleMirrorKeys = roleMirrorObject.keys()
                while (roleMirrorKeys.hasNext()) {
                    val mirrorKey = roleMirrorKeys.next()
                    SharedDownloader.validateHttpsSource(mirrorKey, roleMirrorObject.optString(mirrorKey))
                        ?.let { roleMirrors[mirrorKey] = it.url }
                }
                require(roleMirrors.size <= 16) { "角色镜像过多" }
                val refF0 = (o.opt("refF0Hz") as? Number)?.toFloat()
                    ?.takeIf { it.isFinite() && it in 70f..500f }
                val rawIndexRate = (o.opt("recommendedIndexRate") as? Number)?.toFloat()
                val indexRate = rawIndexRate?.takeIf { it.isFinite() && it in 0f..1f } ?: 0.75f
                val rawArtifact = o.optString("artifact", "pth").trim().lowercase()
                val artifact = rawArtifact.takeIf { it == "pth" || it == "qdq" } ?: "pth"
                val roleLicense = if (o.isNull("license")) null else o.optString("license").trim().ifEmpty { null }
                roles.add(RoleEntry(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    license = roleLicense,
                    permission = o.optString("permission", "local-only"),
                    sourceAuthor = o.optString("source_author").ifEmpty { null },
                    files = files,
                    author = o.optString("author").takeIf { it.isNotBlank() },
                    desc = o.optString("desc", ""),
                    sr = o.optInt("sr", 0).takeIf { it in setOf(32000, 40000, 48000) } ?: 0,
                    refF0Hz = refF0,
                    recommendedPitch = o.optInt("recommendedPitch", 0).coerceIn(-24, 24),
                    recommendedIndexRate = indexRate,
                    licenseUrl = o.optString("licenseUrl").takeIf { it.isNotBlank() && it.startsWith("https://", true) },
                    artifact = artifact,
                    mirrors = roleMirrors,
                    schema = schema,
                ))
            }
            val pitchArray = root.optJSONArray("pitch") ?: JSONArray()
            require(pitchArray.length() <= MAX_CATALOG_ENTRIES) { "pitch 目录条目过多" }
            val pitch = (0 until pitchArray.length()).map { i -> parseRoleFile(pitchArray.getJSONObject(i), schema) }

            CatalogData(schema, root.optString("app_min_version", "0.0.0"),
                devices, shared, roles, pitch)
        } catch (e: Exception) {
            Log.w(TAG, "parse failed: $e")
            null
        }
    }

    /** 本机 SoC 对应的共享件(catalog 里没这设备就返回 null)。 */
    fun compatibleShared(catalog: CatalogData, soc: String): SharedEntry? =
        catalog.shared.firstOrNull { it.soc.equals(soc, ignoreCase = true) }

    /** 本机 SoC 能跑的授权角色列表(按 V/soc_id 匹配)。 */
    fun compatibleRoles(catalog: CatalogData, soc: String): List<Pair<RoleEntry, RoleFile>> {
        val dev = catalog.devices[soc.lowercase()] ?: return emptyList()
        val groupKey = "${dev.v}/${dev.socId}"
        return catalog.roles.filter { it.permission == "authorized" }.mapNotNull { role ->
            role.files[groupKey]?.let { role to it }
        }
    }
}
