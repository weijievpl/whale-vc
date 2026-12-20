package com.rvc.app

import java.net.HttpURLConnection
import java.net.URL

/** Bounded HTTPS client for the official GitHub raw catalog and the user's custom catalog sources. */
object GitHubVoiceCatalogClient {
    const val MAX_BYTES = 2 * 1024 * 1024
    /** 自定义源的重定向上限：每一跳都重新过公网 HTTPS 边界。 */
    const val MAX_CUSTOM_REDIRECTS = 3
    private const val CONNECT_TIMEOUT_MS = 7_000
    private const val READ_TIMEOUT_MS = 10_000

    data class Result(val entries: List<UniversalVoiceCatalog.UniversalVoiceEntry>, val error: String?)

    fun fetch(rawUrl: String): Result {
        val config = GitHubModelSource.fromRawCatalogUrl(rawUrl)
            ?: return Result(emptyList(), "请输入有效的 GitHub raw catalog.json 地址")
        val connection = open(config.catalogUrl)
        return try {
            val code = connection.responseCode
            if (code == 404) return Result(emptyList(), "仓库或目录尚未创建（HTTP 404）；请按目录格式添加 catalog.json")
            if (code !in 200..299) return Result(emptyList(), "GitHub 目录请求失败（HTTP $code）")
            parseBody(connection)
        } catch (e: Exception) {
            Result(emptyList(), "GitHub 目录读取失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            connection.disconnect()
        }
    }

    /**
     * 自定义源（v0.9.6 PR 4）：任意公网 HTTPS 的 catalog.json。手动跟随重定向（最多 [MAX_CUSTOM_REDIRECTS] 跳），
     * 每一跳都按 [PublicHttpsUrlPolicy] 复核；正文同样 2 MiB 上限、同一套 [UniversalVoiceCatalog.parse] 校验。
     */
    fun fetchCustom(url: String): Result {
        var current = CatalogSources.normalize(url)
            ?: return Result(emptyList(), "源地址无效：需公网 HTTPS 且以 .json 结尾")
        repeat(MAX_CUSTOM_REDIRECTS + 1) {
            val connection = open(current)
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: return Result(emptyList(), "源重定向缺少目标地址")
                    val next = runCatching { URL(URL(current), location).toString() }.getOrNull()
                    current = next?.takeIf { PublicHttpsUrlPolicy.isPublicHttps(it) }
                        ?: return Result(emptyList(), "源重定向到非公网 HTTPS 地址，已拒绝")
                    return@repeat
                }
                if (code !in 200..299) return Result(emptyList(), "目录请求失败（HTTP $code）")
                return parseBody(connection)
            } catch (e: Exception) {
                return Result(emptyList(), "目录读取失败：${e.message ?: e.javaClass.simpleName}")
            } finally {
                connection.disconnect()
            }
        }
        return Result(emptyList(), "源重定向次数过多，已拒绝")
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = false
            useCaches = false
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("User-Agent", "WhaleVC-ModelHub")
        }

    private fun parseBody(connection: HttpURLConnection): Result {
        val declared = connection.contentLengthLong
        if (declared > MAX_BYTES) return Result(emptyList(), "目录超过 2 MiB 上限")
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
        return Result(entries, error)
    }
}
