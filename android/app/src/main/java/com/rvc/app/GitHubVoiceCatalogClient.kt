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
            ?: return Result(emptyList(), "地址不对，请填 GitHub 上 catalog.json 的 raw 地址")
        val connection = open(config.catalogUrl)
        return try {
            val code = connection.responseCode
            if (code == 404) return Result(emptyList(), "这个地址上没有音色目录")
            if (code !in 200..299) return Result(emptyList(), "目录打不开（错误 $code）")
            parseBody(connection)
        } catch (e: Exception) {
            Result(emptyList(), "目录读取失败：${PlainWords.why(e)}")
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
            ?: return Result(emptyList(), "地址不对，要以 https 开头、.json 结尾")
        repeat(MAX_CUSTOM_REDIRECTS + 1) {
            val connection = open(current)
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: return Result(emptyList(), "这个地址会跳到别处，为了安全没有读取")
                    val next = runCatching { URL(URL(current), location).toString() }.getOrNull()
                    current = next?.takeIf { PublicHttpsUrlPolicy.isPublicHttps(it) }
                        ?: return Result(emptyList(), "这个地址会跳到别处，为了安全没有读取")
                    return@repeat
                }
                if (code !in 200..299) return Result(emptyList(), "目录打不开（错误 $code）")
                return parseBody(connection)
            } catch (e: Exception) {
                return Result(emptyList(), "目录读取失败：${PlainWords.why(e)}")
            } finally {
                connection.disconnect()
            }
        }
        return Result(emptyList(), "这个地址会跳到别处，为了安全没有读取")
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
        if (declared > MAX_BYTES) return Result(emptyList(), "目录文件太大，读不了")
        val bytes = connection.inputStream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= MAX_BYTES) { "目录文件太大，读不了" }
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }
        val parsed = UniversalVoiceCatalog.parse(bytes.toString(Charsets.UTF_8))
        val entries = parsed.catalog?.voices.orEmpty()
        val error = when {
            parsed.catalog == null -> {
                PlainWords.keepOriginal(parsed.issues.joinToString("；"))
                "目录的格式不对"
            }
            entries.isEmpty() -> "目录里还没有音色"
            else -> null
        }
        return Result(entries, error)
    }
}
