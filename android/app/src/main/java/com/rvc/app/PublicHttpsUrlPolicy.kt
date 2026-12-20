package com.rvc.app

import java.net.URI

/**
 * 联网地址的统一边界（纯 JVM，可单测）：只接受**公网 HTTPS + 443 端口**。
 *
 * 封面 / 试听（[CoverImagePolicy]、[PreviewAudioPolicy]）、共享件与模型下载（[SharedDownloader]）、
 * 应用更新（`update.Updater`）都经过这里，重定向链的**每一跳**也重新过一遍。
 *
 * 拒绝：非 HTTPS、带账号密码、非 443 端口、超长 URL、本机 / 内网 / 链路本地 / CGNAT / 文档保留 / 组播与保留段
 * 的 IPv4 字面地址、所有 IPv6 字面地址，以及十进制 / 十六进制 / 八进制 / 省略段这类「异常数字主机」
 * （例如 `2130706433`、`0x7f.1`、`0177.0.0.1`、`127.1`，它们在部分解析器里等于 127.0.0.1）。
 *
 * 边界说明（如实）：这里只检查 URL 字面；域名解析到内网地址（DNS rebinding）不在本层拦截。
 */
object PublicHttpsUrlPolicy {
    /** 展示类资源（封面、试听）的 URL 长度上限。 */
    const val MAX_URL_LENGTH = 2048
    /** 下载与更新的 URL 长度上限：CDN 签名重定向（GitHub Release / HuggingFace）可能较长。 */
    const val MAX_DOWNLOAD_URL_LENGTH = 8192

    private val CANONICAL_OCTET = Regex("0|[1-9][0-9]{0,2}")
    private val NUMERIC_LABEL = Regex("[0-9]+|0[xX][0-9a-fA-F]*")

    /** 校验通过返回解析后的 [URI]，否则返回 null。 */
    fun parse(raw: String?, maxLength: Int = MAX_URL_LENGTH): URI? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.length > maxLength) return null
        val uri = runCatching { URI(text) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.rawUserInfo != null) return null
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
        if (host.isEmpty() || isBlockedHost(host)) return null
        if (uri.port != -1 && uri.port != 443) return null
        return uri
    }

    fun isPublicHttps(raw: String?, maxLength: Int = MAX_URL_LENGTH): Boolean = parse(raw, maxLength) != null

    /** 主机名（已小写、去掉末尾点）是否属于本机 / 内网 / 保留 / 异常数字形式。 */
    fun isBlockedHost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".localhost")) return true
        if (host.endsWith(".local") || host.endsWith(".internal") || host == "home.arpa" || host.endsWith(".home.arpa")) return true
        if (host.startsWith("[") || host.contains(':')) return true // IPv6 字面地址一律不接受
        val labels = host.split('.')
        if (labels.any { it.isEmpty() }) return true
        // 公网顶级域没有纯数字的：最后一段是数字 / 十六进制，只可能是 IP 字面量（或其变体）。
        if (!NUMERIC_LABEL.matches(labels.last())) return false
        if (labels.size != 4 || labels.any { !CANONICAL_OCTET.matches(it) }) return true
        val octets = labels.map { it.toInt() }
        if (octets.any { it > 255 }) return true
        return isBlockedIpv4(octets[0], octets[1], octets[2])
    }

    /** 不可作为公网下载源的 IPv4 段（按前三个八位组判断）。 */
    fun isBlockedIpv4(a: Int, b: Int, c: Int): Boolean = when {
        a == 0 || a == 10 || a == 127 -> true                 // 本网络 / 私网 / 回环
        a == 100 && b in 64..127 -> true                       // CGNAT 100.64.0.0/10
        a == 169 && b == 254 -> true                           // 链路本地（含云元数据 169.254.169.254）
        a == 172 && b in 16..31 -> true                        // 私网 172.16.0.0/12
        a == 192 && b == 168 -> true                           // 私网 192.168.0.0/16
        a == 192 && b == 0 && (c == 0 || c == 2) -> true       // IETF 协议分配 / TEST-NET-1
        a == 198 && (b == 18 || b == 19) -> true               // 基准测试 198.18.0.0/15
        a == 198 && b == 51 && c == 100 -> true                // TEST-NET-2
        a == 203 && b == 0 && c == 113 -> true                 // TEST-NET-3
        a >= 224 -> true                                       // 组播 / 保留 / 广播
        else -> false
    }
}
