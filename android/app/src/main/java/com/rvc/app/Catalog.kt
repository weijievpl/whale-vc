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
        val mirrors: Map<String, String>
    )

    data class RoleEntry(
        val id: String,
        val name: String,
        val license: String?,
        val permission: String,
        val sourceAuthor: String?,
        val files: Map<String, RoleFile>
    )

    data class CatalogData(
        val schema: Int,
        val appMinVersion: String,
        val devices: Map<String, Device>,
        val shared: List<SharedEntry>,
        val roles: List<RoleEntry>
    )

    private val CATALOG_URLS = listOf(
        Triple("huggingface",
            "https://huggingface.co/riorgord/rvc-mobile-share/resolve/main/catalog.json", true),
        Triple("modelscope",
            "https://www.modelscope.cn/models/rirogord/rvc-mobile-share/resolve/master/catalog.json", true)
    )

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
                    parse(bytes.toString(Charsets.UTF_8))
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
                val sharedSha = o.optString("sha256").lowercase()
                require(sharedSize in 1..MAX_CATALOG_DOWNLOAD_BYTES && sharedSha.matches(Regex("[0-9a-f]{64}"))) {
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
                    val mirrors = mutableMapOf<String, String>()
                    val m = f.optJSONObject("mirrors") ?: JSONObject()
                    val mKeys = m.keys()
                    while (mKeys.hasNext()) {
                        val mk = mKeys.next()
                        SharedDownloader.validateHttpsSource(mk, m.getString(mk))?.let { mirrors[mk] = it.url }
                    }
                    require(files.size < MAX_CATALOG_ENTRIES) { "角色文件目录条目过多" }
                    require(mirrors.size <= 16) { "角色镜像过多" }
                    val roleSize = f.optLong("size")
                    val roleSha = f.optString("sha256").lowercase()
                    require(roleSize in 1..MAX_CATALOG_DOWNLOAD_BYTES && roleSha.matches(Regex("[0-9a-f]{64}"))) {
                        "角色目录中的大小或 SHA-256 无效"
                    }
                    files[key] = RoleFile(
                        file = f.optString("file"),
                        sha256 = roleSha,
                        size = roleSize,
                        mirrors = mirrors
                    )
                }
                roles.add(RoleEntry(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    license = o.optString("license").ifEmpty { null },
                    permission = o.optString("permission", "local-only"),
                    sourceAuthor = o.optString("source_author").ifEmpty { null },
                    files = files
                ))
            }

            CatalogData(root.optInt("schema"), root.optString("app_min_version", "0.0.0"),
                devices, shared, roles)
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
