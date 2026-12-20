package com.rvc.app

import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 共享件(shared.zip)下载器。
 *
 * 策略:并行探测抱脸/魔塔两个源的连通性与延迟,选可达且延迟低的下载;
 * 都不可达/未配置时返回 null,由 UI 引导 SAF 手动导入。
 *
 * 注意:具体下载哪个包不再写死——由 Catalog 按本机 SoC 匹配出 shared 条目,
 * 把该条目的 mirrors 传给 probeAndPick 选源(见 MainActivity.downloadSharedFromCatalog)。
 */
object SharedDownloader {
    private const val TAG = "SharedDownloader"

    private class DownloadSizeLimitException(message: String) : IOException(message)
    private const val CONNECT_TIMEOUT_MS = 5000
    private const val READ_TIMEOUT_MS = 30000
    private const val MAX_DOWNLOAD_BYTES = 2L * 1024 * 1024 * 1024

    /** `.part-source` 续传元数据的读取上限（有界读取，防无界读入）。 */
    private const val MAX_RESUME_META_BYTES = 4096

    // 已废弃:多 SoC 后按 catalog 匹配,不再内置任何直链。
    private val SHARED_URLS = emptyList<Triple<String, String, Boolean>>()

    data class Source(val name: String, val url: String)

    /**
     * 下载源与重定向每一跳的统一校验：公网 HTTPS + 443，禁本机 / 内网 / CGNAT / 保留段与异常数字主机
     * （规则见 [PublicHttpsUrlPolicy]）。
     */
    fun validateHttpsSource(name: String, rawUrl: String): Source? {
        val uri = PublicHttpsUrlPolicy.parse(rawUrl, PublicHttpsUrlPolicy.MAX_DOWNLOAD_URL_LENGTH) ?: return null
        return Source(name.take(64), uri.toASCIIString())
    }

    fun availableSources(): List<Source> =
        SHARED_URLS.filter { it.third && !it.second.contains("<") }
            .map { Source(it.first, it.second) }

    /** 探测默认两个源,返回可达且延迟最低的;都不可达返回 null。 */
    fun probeAndPick(): Source? = probeAndPick(availableSources())

    /**
     * 真正并行探测任意源列表，返回最快可达源；都不可达返回 null。
     *
     * 旧实现是串行 for 循环：若列表首项（如 HuggingFace）在国内超时 5s，
     * 会白等 5s 才测 ModelScope。改为并发探测 + 首达短窗口竞速（180ms 内取最低延迟），
     * 国内网络下拉取模型广场目录可从 ~5s 降到 ~250ms。
     */
    fun probeAndPick(sources: List<Source>): Source? {
        val safeSources = sources.mapNotNull { validateHttpsSource(it.name, it.url) }
        if (safeSources.isEmpty()) return null
        if (safeSources.size == 1) {
            val source = safeSources.first()
            return if (probeOne(source) != null) source else null
        }
        val lock = Any()
        var best: Source? = null
        var bestMs = Long.MAX_VALUE
        val firstHit = java.util.concurrent.CountDownLatch(1)
        val allDone = java.util.concurrent.CountDownLatch(safeSources.size)

        for (s in safeSources) {
            Thread({
                try {
                    val ms = probeOne(s)
                    if (ms != null) {
                        synchronized(lock) {
                            if (ms < bestMs) {
                                bestMs = ms
                                best = s
                            }
                        }
                        firstHit.countDown()
                    }
                } finally {
                    allDone.countDown()
                }
            }, "whalevc-probe-${s.name}").apply { isDaemon = true }.start()
        }

        // 等首个可达源（最长 CONNECT_TIMEOUT_MS + 300ms）；拿到首达后再给兄弟镜像 180ms 竞速
        if (firstHit.await(CONNECT_TIMEOUT_MS + 300L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            allDone.await(180L, java.util.concurrent.TimeUnit.MILLISECONDS)
        } else {
            allDone.await(200L, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        return synchronized(lock) { best }
    }

    private fun openHttps(raw: String): HttpURLConnection {
        val safe = validateHttpsSource("source", raw) ?: error("仅允许 HTTPS 镜像 URL")
        val connection = URL(safe.url).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        return connection
    }

    /** 续传是否可与已有本地字节拼接：必须 206 且 Content-Range 起点等于已下载量。 */
    internal fun acceptsResume(code: Int, contentRange: String?, downloaded: Long): Boolean =
        downloaded > 0 && code == 206 && contentRange?.startsWith("bytes $downloaded-") == true

    /** 全新下载收到 206 时，Content-Range 必须从 0 开始。 */
    internal fun acceptsFresh206(contentRange: String?): Boolean =
        contentRange.orEmpty().startsWith("bytes 0-")

    internal data class ByteRange(val start: Long, val endInclusive: Long) { val length: Long get() = endInclusive - start + 1 }
    internal data class ParsedContentRange(val start: Long, val endInclusive: Long, val total: Long)
    internal const val RANGE_MIN_SIZE = 4L * 1024 * 1024

    internal fun planRanges(size: Long, concurrency: Int): List<ByteRange> {
        require(size > 0L)
        val count = minOf(concurrency.coerceIn(2, 4).toLong(), size).toInt()
        val base = size / count
        val rem = size % count
        var start = 0L
        return List(count) { index ->
            val length = base + if (index < rem) 1L else 0L
            ByteRange(start, start + length - 1).also { start += length }
        }
    }

    internal fun parseContentRange(value: String?): ParsedContentRange? {
        val match = Regex("^bytes (\\d+)-(\\d+)/(\\d+)$", RegexOption.IGNORE_CASE).matchEntire(value?.trim().orEmpty()) ?: return null
        val (a,b,c)=match.destructured
        val start=a.toLongOrNull()?:return null; val end=b.toLongOrNull()?:return null; val total=c.toLongOrNull()?:return null
        return if(start>=0 && end>=start && total>end) ParsedContentRange(start,end,total) else null
    }

    internal fun acceptsRangeResponse(code: Int, contentRange: String?, requestedStart: Long, requestedEnd: Long, expectedTotal: Long): Boolean {
        val parsed=parseContentRange(contentRange) ?: return false
        return code==206 && parsed.start==requestedStart && parsed.endInclusive==requestedEnd && parsed.total==expectedTotal
    }

    /**
     * 【A1】续传绑定键：把「能否复用本地 .part」绑定到**规范源 URL + 期望大小 + 归一化 SHA-256**，
     * 而不是重定向后的瞬态 URL。
     *
     * 背景：HuggingFace / ModelScope 的 LFS 大文件在 302 时签发带 `Expires` / `Signature`
     * 查询参数的临时 CDN URL，每次请求都不一样。旧实现拿 `effectiveUrl` 与 `.part-source`
     * 比对，于是「断网重试」几乎必然判定源变了 → 丢弃已下载的 `.part` 从 0 字节重下。
     *
     * 安全性不降级：绑定键比单纯比对 URL 更严——同一 URL 换了新版本文件时，
     * `expectedSize` / `expectedSha256` 也会变，旧 `.part` 立刻被判为不可复用；
     * 且落盘前后仍各有一次整份 SHA-256 强校验兜底。
     */
    internal fun resumeBindingKey(
        canonicalSourceUrl: String,
        expectedSize: Long,
        expectedSha256: String,
    ): String {
        require(expectedSize in 1..MAX_DOWNLOAD_BYTES) { "catalog 文件大小无效" }
        require(expectedSha256.matches(Regex("[0-9a-fA-F]{64}"))) { "catalog SHA-256 无效" }
        val url = validateHttpsSource("source", canonicalSourceUrl)?.url
            ?: throw IllegalArgumentException("仅允许 HTTPS 镜像 URL")
        return "v1\n" + url + "\n" + expectedSize + "\n" + expectedSha256.lowercase()
    }

    internal fun shouldDiscardRangeState(savedBinding: String?, currentBinding: String): Boolean = savedBinding != currentBinding

    internal fun clearStaleRangeState(savedBinding: String?, currentBinding: String, part: File, meta: File, segments: List<File>): Boolean {
        if (!shouldDiscardRangeState(savedBinding, currentBinding)) return false
        part.delete(); meta.delete(); segments.forEach { it.delete() }
        val destName = part.name.removeSuffix(".part")
        if (destName != part.name) cleanupRangeSegments(File(part.parentFile, destName))
        return true
    }

    /**
     * 【A1】本地 `.part` 能否与本次下载拼接。
     *
     * 仅当 `partBytes in 1..expectedSize` 且 `.part-source` 与期望绑定键**完全一致**时返回 true。
     * 旧版「单行 URL」格式、空白/损坏 meta、超限 meta 都不会等于 `v1\n...`，因此自动判为不匹配，
     * 由调用方安全清掉重下（向后兼容，不需要迁移逻辑）。
     */
    internal fun canReusePartial(
        metaText: String?,
        expectedKey: String,
        partBytes: Long,
        expectedSize: Long,
    ): Boolean {
        if (expectedKey.isEmpty()) return false
        if (expectedSize !in 1..MAX_DOWNLOAD_BYTES) return false
        if (partBytes <= 0L || partBytes > expectedSize) return false
        return metaText == expectedKey
    }

    /** 【A1】有界读取 `.part-source`：超限/读异常一律返回 null（视为不匹配，安全清掉重下）。 */
    internal fun readResumeMetaBounded(file: File): String? = runCatching {
        if (!file.isFile) return null
        val bytes = file.inputStream().use {
            BoundedStreams.readBounded(it, MAX_RESUME_META_BYTES, "续传元数据超长")
        }
        String(bytes, Charsets.UTF_8)
    }.getOrNull()

    /**
     * 【A1】「已下满待校验」短路：`.part` 已有 `expectedSize` 字节时，先本地校验，
     * 命中就直接走既有的 `.complete` → 二次校验 → 原子落盘流程（**零网络流量**），
     * 避免发出 `Range: bytes=<expectedSize>-` 这种按 RFC 9110 不可满足、必被 416 拒绝的请求。
     *
     * @return true = 已产出 dest；false = 哈希不匹配或落盘失败（脏 `.part` / `.part-source` 已清理）。
     */
    internal fun finishFromCompletePart(
        part: File,
        meta: File,
        dest: File,
        expectedSha256: String,
    ): Boolean {
        if (!part.isFile) return false
        if (!sha256(part).equals(expectedSha256, ignoreCase = true)) {
            part.delete()
            meta.delete()
            return false
        }
        return finalizePart(part, meta, dest, expectedSha256)
    }

    /** 把已通过校验的 `.part` 原子落盘为 dest，并清理 `.part` / `.part-source`。 */
    private fun finalizePart(part: File, meta: File, dest: File, expectedSha256: String): Boolean {
        dest.parentFile?.mkdirs()
        val complete = File(dest.parentFile, dest.name + ".complete")
        if (complete.exists()) complete.delete()
        if (!part.renameTo(complete)) {
            part.copyTo(complete, overwrite = true)
        }
        if (!sha256(complete).equals(expectedSha256, ignoreCase = true)) {
            complete.delete()
            part.delete()
            meta.delete()
            return false
        }
        if (dest.exists() && !dest.delete()) { complete.delete(); return false }
        if (!complete.renameTo(dest)) {
            complete.copyTo(dest, overwrite = true)
            complete.delete()
        }
        part.delete()
        meta.delete()
        return true
    }

    internal fun checkedNextDownloadSize(current: Long, chunkBytes: Int, expectedSize: Long): Long {
        require(current >= 0L && chunkBytes > 0 && expectedSize in 1..MAX_DOWNLOAD_BYTES)
        val next = try {
            Math.addExact(current, chunkBytes.toLong())
        } catch (_: ArithmeticException) {
            throw DownloadSizeLimitException("下载内容超过声明大小")
        }
        if (next > expectedSize || next > MAX_DOWNLOAD_BYTES) {
            throw DownloadSizeLimitException("下载内容超过声明大小")
        }
        return next
    }

    internal fun copyResponseBounded(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        initialBytes: Long,
        expectedSize: Long,
        onProgress: (Long) -> Unit = {},
    ): Long {
        require(initialBytes in 0..expectedSize && expectedSize in 1..MAX_DOWNLOAD_BYTES)
        var copied = initialBytes
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n == 0) continue
            val next = checkedNextDownloadSize(copied, n, expectedSize)
            output.write(buffer, 0, n)
            copied = next
            onProgress(copied)
        }
        return copied
    }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun resolveHttpsRedirect(currentUrl: String, location: String): String {
        val current = validateHttpsSource("current", currentUrl)?.url ?: error("当前地址不是 HTTPS")
        val resolved = URL(URL(current), location).toString()
        return validateHttpsSource("redirect", resolved)?.url ?: error("重定向目标不是 HTTPS")
    }

    private fun openFollowingHttpsRedirects(
        rawUrl: String,
        method: String,
        rangeStart: Long? = null,
        rangeEnd: Long? = null,
    ): Pair<HttpURLConnection, String> {
        var current = validateHttpsSource("source", rawUrl)?.url ?: error("仅允许 HTTPS 镜像 URL")
        repeat(6) { hop ->
            val connection = openHttps(current)
            connection.requestMethod = method
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (rangeStart != null) connection.setRequestProperty("Range", "bytes=$rangeStart-${rangeEnd ?: ""}")
            val status = connection.responseCode
            if (status !in 300..399) return connection to current
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            require(hop < 5 && !location.isNullOrBlank()) { "HTTPS 重定向链过长或缺少 Location" }
            current = resolveHttpsRedirect(current, location)
        }
        error("HTTPS 重定向链过长")
    }

    private fun probeOne(s: Source): Long? {
        var conn: HttpURLConnection? = null
        return try {
            val t0 = System.nanoTime()
            val opened = openFollowingHttpsRedirects(s.url, "HEAD")
            conn = opened.first
            val code = conn.responseCode
            val ms = (System.nanoTime() - t0) / 1_000_000
            Log.i(TAG, "probe ${s.name} code=$code ms=$ms")
            if (code in 200..299) ms else null
        } catch (e: Exception) {
            Log.w(TAG, "probe ${s.name} failed: $e")
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * 断点续传下载到 dest(临时文件 dest.part)。成功后 rename 为 dest。
     * onProgress 回调(已下载字节,总字节;总字节未知时 null)。
     */
    fun download(
        source: Source,
        dest: File,
        expectedSize: Long,
        expectedSha256: String,
        onProgress: (Long, Long?) -> Unit,
        parts: List<String> = emptyList(),
        concurrency: Int = 4,
    ): Boolean {
        require(expectedSize in 1..MAX_DOWNLOAD_BYTES) { "catalog 文件大小无效" }
        require(expectedSha256.matches(Regex("[0-9a-fA-F]{64}"))) { "catalog SHA-256 无效" }
        if (parts.isNotEmpty()) return downloadParts(parts, dest, expectedSize, expectedSha256, onProgress)
        if (concurrency > 1 && expectedSize >= RANGE_MIN_SIZE && tryDownloadRanges(source, dest, expectedSize, expectedSha256, onProgress, concurrency)) return true
        val part = File(dest.parentFile, dest.name + ".part")
        val meta = File(dest.parentFile, dest.name + ".part-source")
        val safe = validateHttpsSource(source.name, source.url) ?: return false
        // 【A1】续传一致性绑定到「规范源 URL + 期望大小 + 归一化 SHA-256」，不再比对
        // 重定向后的瞬态 CDN URL（HuggingFace / ModelScope 的 LFS 大文件每次 302 都会
        // 签发不同的 Expires/Signature 临时地址，旧逻辑因此几乎必然丢弃 .part 重下）。
        val bindingKey = resumeBindingKey(safe.url, expectedSize, expectedSha256)
        var downloaded = part.length()
        if (downloaded > expectedSize || downloaded > MAX_DOWNLOAD_BYTES) {
            part.delete()
            meta.delete()
            downloaded = 0L
        }
        if (downloaded > 0 && !canReusePartial(readResumeMetaBounded(meta), bindingKey, downloaded, expectedSize)) {
            // 换源 / 换版本 / 旧版单行 URL 格式 / meta 损坏或超限：在发任何 HTTP 请求之前
            // 就清掉旧 .part，既不白发一次带错误 Range 的无效请求，也不再被瞬态签名拖去重下。
            part.delete()
            meta.delete()
            downloaded = 0L
        }
        if (downloaded == expectedSize) {
            // 上次已写满但没来得及校验/落盘：先本地校验，命中就零流量完成；
            // 否则从 0 重下（发 bytes=<expectedSize>- 的 Range 必然被 416 拒绝）。
            if (finishFromCompletePart(part, meta, dest, expectedSha256)) return true
            downloaded = 0L
        }
        var conn: HttpURLConnection? = null
        try {
            var opened = openFollowingHttpsRedirects(safe.url, "GET", downloaded.takeIf { it > 0 })
            conn = opened.first
            var code = conn.responseCode
            val append = acceptsResume(code, conn.getHeaderField("Content-Range"), downloaded)
            if (downloaded > 0 && !append) {
                part.delete()
                meta.delete()
                downloaded = 0
                conn.disconnect()
                opened = openFollowingHttpsRedirects(safe.url, "GET")
                conn = opened.first
                code = conn.responseCode
            }
            if (code != 200 && code != 206) {
                Log.e(TAG, "download failed code=$code")
                return false
            }
            if (downloaded == 0L && code == 206 && !acceptsFresh206(conn.getHeaderField("Content-Range"))) return false
            meta.writeText(bindingKey)
            val total = conn.contentLengthLong.takeIf { it > 0 }?.plus(if (downloaded > 0) downloaded else 0L)
            val fos = FileOutputStream(part, downloaded > 0 && code == 206)
            conn.inputStream.use { ins ->
                fos.use { out ->
                    downloaded = copyResponseBounded(ins, out, downloaded, expectedSize) { bytes ->
                        onProgress(bytes, total)
                    }
                }
            }
            if (downloaded != expectedSize) return false
            if (total != null && downloaded != total) return false
            if (!sha256(part).equals(expectedSha256, ignoreCase = true)) {
                part.delete()
                meta.delete()
                return false
            }
            val finalized = finalizePart(part, meta, dest, expectedSha256)
            if (finalized) cleanupRangeSegments(dest)
            return finalized
        } catch (e: Exception) {
            if (e is DownloadSizeLimitException) {
                part.delete()
                meta.delete()
            }
            Log.e(TAG, "download failed: $e")
            return false
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun cleanupRangeSegments(dest: File) {
        for (index in 0 until 4) runCatching { File(dest.parentFile, dest.name + ".seg$index").delete() }
    }

    internal fun mergeRangeSegments(part: File, segments: List<File>, expectedSize: Long): Boolean {
        require(expectedSize in 1..MAX_DOWNLOAD_BYTES)
        part.parentFile?.mkdirs()
        part.delete()
        FileOutputStream(part, false).buffered(64 * 1024).use { output ->
            val buffer = ByteArray(64 * 1024)
            for (segment in segments) segment.inputStream().buffered(64 * 1024).use { input ->
                while (true) { val n = input.read(buffer); if (n < 0) break; output.write(buffer, 0, n) }
            }
        }
        if (part.length() != expectedSize) { part.delete(); return false }
        return true
    }

    /** Try parallel byte ranges. Returning false means safely fall back to the legacy stream. */
    private fun tryDownloadRanges(
        source: Source,
        dest: File,
        expectedSize: Long,
        expectedSha256: String,
        onProgress: (Long, Long?) -> Unit,
        concurrency: Int,
    ): Boolean {
        val safe = validateHttpsSource(source.name, source.url) ?: return false
        val binding = resumeBindingKey(safe.url, expectedSize, expectedSha256)
        val ranges = planRanges(expectedSize, concurrency)
        val part = File(dest.parentFile, dest.name + ".part")
        val meta = File(dest.parentFile, dest.name + ".part-source")
        val segments = ranges.indices.map { File(dest.parentFile, dest.name + ".seg$it") }
        dest.parentFile?.mkdirs()
        var probe: HttpURLConnection? = null
        try {
            val opened = openFollowingHttpsRedirects(safe.url, "GET", 0L, 0L)
            probe = opened.first
            if (!acceptsRangeResponse(probe.responseCode, probe.getHeaderField("Content-Range"), 0L, 0L, expectedSize)) return false
            probe.inputStream.use { it.read() }
        } catch (e: Exception) {
            Log.i(TAG, "Range not supported; use single-stream fallback: ${e.javaClass.simpleName}")
            return false
        } finally { probe?.disconnect() }

        try {
            val savedBinding = readResumeMetaBounded(meta)
            if (clearStaleRangeState(savedBinding, binding, part, meta, segments)) {
                // The old single-stream .part must never be appended after a failed Range probe.
            } else if (part.length() == expectedSize) {
                if (finishFromCompletePart(part, meta, dest, expectedSha256)) {
                    cleanupRangeSegments(dest)
                    return true
                }
                // A full-sized but hash-invalid range scratch file is not suitable for legacy resume.
                part.delete(); meta.delete()
            }
            meta.writeText(binding)
            val initial = ranges.indices.sumOf { index ->
                val file = segments[index]; val length = ranges[index].length
                if (file.length() < 0L || file.length() > length || (file.exists() && savedBinding != binding)) {
                    file.delete(); 0L
                } else file.length()
            }
            val completed = AtomicLong(initial)
            onProgress(initial, expectedSize)
            val pool = Executors.newFixedThreadPool(ranges.size)
            val futures = ArrayList<Future<Boolean>>(ranges.size)
            try {
                for (index in ranges.indices) {
                    val range = ranges[index]
                    val segment = segments[index]
                    futures += pool.submit(Callable {
                        var local = segment.length().coerceIn(0L, range.length)
                        if (local == range.length) return@Callable true
                        var conn: HttpURLConnection? = null
                        try {
                            val start = range.start + local
                            val response = openFollowingHttpsRedirects(safe.url, "GET", start, range.endInclusive)
                            conn = response.first
                            if (!acceptsRangeResponse(conn.responseCode, conn.getHeaderField("Content-Range"), start, range.endInclusive, expectedSize)) return@Callable false
                            val previous = AtomicLong(local)
                            FileOutputStream(segment, local > 0L).use { output ->
                                conn.inputStream.use { input ->
                                    local = copyResponseBounded(input, output, local, range.length) { bytes ->
                                        val delta = bytes - previous.getAndSet(bytes)
                                        if (delta > 0L) onProgress(completed.addAndGet(delta), expectedSize)
                                    }
                                }
                            }
                            local == range.length
                        } finally { conn?.disconnect() }
                    })
                }
                var successful = true
                for (future in futures) if (!future.get()) successful = false
                if (!successful) return false
            } finally {
                pool.shutdownNow()
                pool.awaitTermination(2, TimeUnit.SECONDS)
            }

            if (!mergeRangeSegments(part, segments, expectedSize) || !sha256(part).equals(expectedSha256, ignoreCase = true)) {
                part.delete(); meta.delete(); segments.forEach { it.delete() }; return false
            }
            val finalized = finalizePart(part, meta, dest, expectedSha256)
            if (finalized) segments.forEach { it.delete() }
            return finalized
        } catch (e: Exception) {
            Log.w(TAG, "Range transfer failed; safely fall back to single stream: $e")
            return false
        }
    }

    private fun downloadParts(
        parts: List<String>, dest: File, expectedSize: Long, expectedSha256: String,
        onProgress: (Long, Long?) -> Unit,
    ): Boolean {
        val safeParts = parts.mapIndexed { index, raw ->
            validateHttpsSource("part-$index", raw) ?: return false
        }
        val part = File(dest.parentFile, dest.name + ".part")
        val meta = File(dest.parentFile, dest.name + ".part-source")
        part.delete(); meta.delete()
        dest.parentFile?.mkdirs()
        var copied = 0L
        try {
            FileOutputStream(part, false).use { output ->
                for (source in safeParts) {
                    var conn: HttpURLConnection? = null
                    try {
                        val opened = openFollowingHttpsRedirects(source.url, "GET")
                        conn = opened.first
                        if (conn.responseCode !in 200..299) throw IOException("分片 HTTP ${conn.responseCode}")
                        copied = conn.inputStream.use { input ->
                            copyResponseBounded(input, output, copied, expectedSize) { bytes -> onProgress(bytes, expectedSize) }
                        }
                    } finally { conn?.disconnect() }
                }
            }
            if (copied != expectedSize || !sha256(part).equals(expectedSha256, ignoreCase = true)) {
                part.delete(); meta.delete(); return false
            }
            val finalized = finalizePart(part, meta, dest, expectedSha256)
            if (finalized) cleanupRangeSegments(dest)
            return finalized
        } catch (e: Exception) {
            part.delete(); meta.delete()
            Log.e(TAG, "multipart download failed: $e")
            return false
        }
    }
}
