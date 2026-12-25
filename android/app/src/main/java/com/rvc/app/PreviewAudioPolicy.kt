/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.security.MessageDigest

/**
 * 内置音色「下载前试听」的纯 JVM 规则（可单测）。
 *
 * - 地址：过公网 HTTPS 那道关（[PublicHttpsUrlPolicy]：只收 https、443、拒内网 / 本机、无 userinfo），
 *   重定向逐跳复核由 [PreviewAudioLoader] 负责；
 * - 体积：单文件不超过 [MAX_BYTES]（目录约定 ≤150 KB，这里留足余量）；磁盘缓存总量 [MAX_DISK_BYTES]，按最久未用淘汰；
 * - 格式：只认 MP3（ID3 / 帧同步）与 M4A（ISO BMFF 的 ftyp）魔数，其余一律拒绝，不交给播放器猜；
 * - 交互：同一张卡再点即停；点另一张先停掉上一首再放。
 */
object PreviewAudioPolicy {
    /**
     * 这段试听放的到底是什么。放真人录音却不说，等于拿原声冒充变声效果，所以每段试听都必须写明来源。
     * [chip] 是标签里的短字，[note] 是卡片上的整句，读屏念的也是整句。
     */
    enum class Source(val wire: String, val chip: String, val note: String) {
        SPEAKER("speaker", "听原声", "说话人原声参考（非变声结果）"),
        CONVERSION("conversion", "听转换", "转换试听（非男转女示例）"),
        UNKNOWN("", "试听", "试听来源没写明，可能不是变声结果"),
    }

    internal const val OFFICIAL_PREVIEWS = "https://raw.githubusercontent.com/weijievpl/whale-vc-models/main/previews/"
    private val OFFICIAL_SPEAKER = setOf(
        "vctk_p226_male", "vctk_p274_male", "vctk_p280_mature_female", "vctk_p323_young_female", "vctk_p340_young_female",
    )
    private val OFFICIAL_CONVERSION = setOf(
        "yinlai_female_gentle", "yinlai_female_bright", "yinlai_male_deep", "yinlai_male_young", "maobailing", "rio",
    )

    /**
     * 目录写了 previewSource 就听目录的；没写时，官方目录那 11 段按文件认（手机里缓存的旧目录也能标对），
     * 其余一律算「没写明」：宁可说不知道，也不替别人的音频打包票。
     */
    fun sourceOf(declared: String?, url: String?): Source {
        val wire = declared?.trim()?.lowercase().orEmpty()
        if (wire.isNotEmpty()) return Source.entries.firstOrNull { it.wire == wire } ?: Source.UNKNOWN
        val file = url?.takeIf { it.startsWith(OFFICIAL_PREVIEWS) }?.removePrefix(OFFICIAL_PREVIEWS)?.substringBefore('?')
        return when (file?.removeSuffix(".m4a")) {
            in OFFICIAL_SPEAKER -> Source.SPEAKER
            in OFFICIAL_CONVERSION -> Source.CONVERSION
            else -> Source.UNKNOWN
        }
    }

    const val MAX_BYTES = 1L * 1024 * 1024
    const val MAX_DISK_BYTES = 8L * 1024 * 1024
    const val DIR = "builtin_preview_audio"

    const val MAX_REDIRECTS = 3
    const val CONNECT_TIMEOUT_MS = 8_000
    const val READ_TIMEOUT_MS = 10_000

    /** 合格的公网 HTTPS 地址，去掉 # 片段；路径和查询原样保留（不解码再编码，免得破坏签名地址）。不合格返回 null。 */
    fun validateUrl(raw: String?): String? =
        PublicHttpsUrlPolicy.parse(raw, PublicHttpsUrlPolicy.MAX_URL_LENGTH)?.toASCIIString()?.substringBefore('#')

    data class CachedFile(val name: String, val bytes: Long, val lastUsedMs: Long)

    /** 缓存文件名：URL 的 SHA-256 十六进制 + .aud，只含 [0-9a-f]，杜绝路径穿越。 */
    fun cacheFileName(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) } + ".aud"
    }

    fun isCacheFileName(name: String): Boolean = Regex("[0-9a-f]{64}\\.aud").matches(name)

    /** 由文件头魔数识别：MP3（ID3 标签或 MPEG 帧同步）/ M4A（第 4–7 字节为 ftyp）；其余返回 null。 */
    fun sniffFormat(header: ByteArray, length: Int = header.size): String? {
        val n = length.coerceAtMost(header.size)
        fun b(i: Int) = header[i].toInt() and 0xFF
        if (n >= 3 && b(0) == 0x49 && b(1) == 0x44 && b(2) == 0x33) return "mp3"
        if (n >= 2 && b(0) == 0xFF && (b(1) and 0xE0) == 0xE0) return "mp3"
        if (n >= 8 && b(4) == 0x66 && b(5) == 0x74 && b(6) == 0x79 && b(7) == 0x70) return "m4a"
        return null
    }

    /** LRU 淘汰：总量超预算时按最久未用先删；非本缓存命名的文件不碰。 */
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

    enum class Action { START, STOP }

    /** 点了某张卡的试听：正在放（或正在加载）的就是这张 → 停；否则先停掉上一首再放这张。 */
    fun decide(currentVoiceId: String?, tappedVoiceId: String): Action =
        if (currentVoiceId == tappedVoiceId) Action.STOP else Action.START

    /** 环形进度（0..1）；时长未知时为 0。 */
    fun progress(positionMs: Int, durationMs: Int): Float =
        if (durationMs <= 0) 0f else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
}
