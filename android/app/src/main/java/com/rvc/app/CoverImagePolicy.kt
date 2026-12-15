package com.rvc.app

import java.net.URI
import java.security.MessageDigest

/**
 * 内置模型封面联网加载的纯 JVM 策略（可单测，不依赖 Android）：
 * URL 白名单校验、缓存文件名、体积 / 解码上限、图片格式嗅探与磁盘缓存淘汰。
 */
object CoverImagePolicy {
    /** 单张封面下载上限：封面是展示图，不应超过 2 MiB。 */
    const val MAX_BYTES = 2 * 1024 * 1024
    /** 源图边长上限：超过即视为异常 / 解压炸弹，不解码。 */
    const val MAX_SOURCE_DIMENSION = 8192
    /** 解码后的最长边上限（再大也只按此解码，防 OOM）。 */
    const val MAX_DECODE_PX = 1024
    /** 磁盘缓存总预算。 */
    const val MAX_DISK_BYTES = 24L * 1024 * 1024
    const val MAX_REDIRECTS = 3
    const val MAX_URL_LENGTH = 2048
    const val CONNECT_TIMEOUT_MS = 8_000
    const val READ_TIMEOUT_MS = 10_000

    /** 只接受公网 HTTPS：拒绝其他协议、带账号密码、本机 / 内网字面地址与超长 URL。返回规范化后的 URL。 */
    fun validateUrl(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.length > MAX_URL_LENGTH) return null
        val uri = runCatching { URI(text) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.rawUserInfo != null) return null
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
        if (host.isEmpty() || isLocalHost(host)) return null
        if (uri.port != -1 && uri.port != 443) return null
        // 原样保留路径与查询（不解码再编码，避免破坏签名 URL），只去掉片段。
        val ascii = uri.toASCIIString()
        return ascii.substringBefore('#')
    }

    private fun isLocalHost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return true
        if (host.startsWith("[")) return true // IPv6 字面地址一律不接受
        val parts = host.split('.')
        if (parts.size != 4 || parts.any { it.toIntOrNull() == null }) return false
        val (a, b) = parts[0].toInt() to parts[1].toInt()
        return a == 10 || a == 127 || a == 0 || (a == 169 && b == 254) || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }

    /** 缓存文件名：URL 的 SHA-256 十六进制，只含 [0-9a-f]，杜绝路径穿越。 */
    fun cacheFileName(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) } + ".img"
    }

    fun isCacheFileName(name: String): Boolean = Regex("[0-9a-f]{64}\\.img").matches(name)

    /** 由文件头魔数识别格式；不是 PNG / JPEG / WebP 一律拒绝。返回扩展名（与 RoleAvatar.EXTS 一致）。 */
    fun sniffExtension(header: ByteArray, length: Int = header.size): String? {
        val n = length.coerceAtMost(header.size)
        fun b(i: Int) = header[i].toInt() and 0xFF
        if (n >= 8 && b(0) == 0x89 && b(1) == 0x50 && b(2) == 0x4E && b(3) == 0x47 &&
            b(4) == 0x0D && b(5) == 0x0A && b(6) == 0x1A && b(7) == 0x0A) return "png"
        if (n >= 3 && b(0) == 0xFF && b(1) == 0xD8 && b(2) == 0xFF) return "jpg"
        if (n >= 12 && b(0) == 0x52 && b(1) == 0x49 && b(2) == 0x46 && b(3) == 0x46 &&
            b(8) == 0x57 && b(9) == 0x45 && b(10) == 0x42 && b(11) == 0x50) return "webp"
        return null
    }

    /** 源图尺寸是否可安全解码。 */
    fun acceptableSource(width: Int, height: Int): Boolean =
        width in 1..MAX_SOURCE_DIMENSION && height in 1..MAX_SOURCE_DIMENSION

    /**
     * 2 的幂次降采样：先保证最长边不超过 [MAX_DECODE_PX]，再在不小于目标尺寸的前提下尽量缩小。
     */
    fun sampleSize(width: Int, height: Int, targetPx: Int): Int {
        val target = targetPx.coerceIn(1, MAX_DECODE_PX)
        var sample = 1
        var w = width
        var h = height
        while (maxOf(w, h) > MAX_DECODE_PX) { w /= 2; h /= 2; sample *= 2 }
        while (w / 2 >= target && h / 2 >= target) { w /= 2; h /= 2; sample *= 2 }
        return sample
    }

    data class CachedFile(val name: String, val bytes: Long, val lastUsedMs: Long)

    /** LRU 淘汰：总量超预算时按最久未用先删，返回要删除的文件名（非缓存命名的文件不碰）。 */
    fun evictions(files: List<CachedFile>, budgetBytes: Long = MAX_DISK_BYTES): List<String> {
        val owned = files.filter { isCacheFileName(it.name) }
        var total = owned.sumOf { it.bytes }
        if (total <= budgetBytes) return emptyList()
        val out = ArrayList<String>()
        for (f in owned.sortedBy { it.lastUsedMs }) {
            if (total <= budgetBytes) break
            out += f.name
            total -= f.bytes
        }
        return out
    }
}
