/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.security.MessageDigest

/**
 * 内置音色「下载前试听」的纯 JVM 规则（可单测）。
 *
 * - 地址：与封面同一道公网 HTTPS 关（[CoverImagePolicy.validateUrl]：只收 https、443、拒内网 / 本机、无 userinfo），
 *   重定向逐跳复核由 [PreviewAudioLoader] 负责；
 * - 体积：单文件不超过 [MAX_BYTES]（目录约定 ≤150 KB，这里留足余量）；磁盘缓存总量 [MAX_DISK_BYTES]，按最久未用淘汰；
 * - 格式：只认 MP3（ID3 / 帧同步）与 M4A（ISO BMFF 的 ftyp）魔数，其余一律拒绝，不交给播放器猜；
 * - 交互：同一张卡再点即停；点另一张先停掉上一首再放。
 */
object PreviewAudioPolicy {
    const val MAX_BYTES = 1L * 1024 * 1024
    const val MAX_DISK_BYTES = 8L * 1024 * 1024
    const val DIR = "builtin_preview_audio"

    fun validateUrl(raw: String?): String? = CoverImagePolicy.validateUrl(raw)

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
    fun evictions(files: List<CoverImagePolicy.CachedFile>, budgetBytes: Long = MAX_DISK_BYTES): List<String> {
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
