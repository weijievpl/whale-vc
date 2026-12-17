package com.rvc.app

import java.net.HttpURLConnection
import java.net.URL

/** Bounded HTTPS client for the user-configured GitHub raw universal catalog. */
object GitHubVoiceCatalogClient {
    const val MAX_BYTES = 2 * 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 7_000
    private const val READ_TIMEOUT_MS = 10_000

    data class Result(val entries: List<UniversalVoiceCatalog.UniversalVoiceEntry>, val error: String?)

    fun fetch(rawUrl: String): Result {
        val config = GitHubModelSource.fromRawCatalogUrl(rawUrl)
            ?: return Result(emptyList(), "请输入有效的 GitHub raw catalog.json 地址")
        val connection = (URL(config.catalogUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = false
            useCaches = false
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("User-Agent", "WhaleVC-ModelHub")
        }
        return try {
            val code = connection.responseCode
            if (code == 404) return Result(emptyList(), "仓库或目录尚未创建（HTTP 404）；请按目录格式添加 catalog.json")
            if (code !in 200..299) return Result(emptyList(), "GitHub 目录请求失败（HTTP $code）")
            val bytes = connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= MAX_BYTES) { "目录超过 2 MiB 上限" }
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            }
            val parsed = UniversalVoiceCatalog.parse(bytes.toString(Charsets.UTF_8))
            val entries = parsed.catalog?.voices.orEmpty()
            val error = when {
                parsed.catalog == null -> parsed.issues.joinToString("；").ifBlank { "catalog.json 格式无效" }
                entries.isEmpty() -> "目录有效但暂无模型；请参考专属仓库目录格式添加 roles 条目"
                else -> null
            }
            Result(entries, error)
        } catch (e: Exception) {
            Result(emptyList(), "GitHub 目录读取失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            connection.disconnect()
        }
    }
}
