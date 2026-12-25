/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * 内置音色试听音频的安全下载 + 磁盘缓存（阻塞 IO，调用方放在 IO 线程）。
 *
 * - 只接受 [PreviewAudioPolicy.validateUrl] 通过的公网 HTTPS；重定向手动跟随且逐跳复核，最多 [PreviewAudioPolicy.MAX_REDIRECTS] 跳；
 * - 声明长度与实际读取都不超过 [PreviewAudioPolicy.MAX_BYTES]，先写 .part，魔数嗅探通过才改名入缓存；
 * - 缓存在 cacheDir/[PreviewAudioPolicy.DIR]，按最久未用淘汰；命中时只刷新使用时间，不再联网。
 */
object PreviewAudioLoader {
    private val locks = ConcurrentHashMap<String, Any>()

    fun fetch(context: Context, url: String?): File? {
        val safe = PreviewAudioPolicy.validateUrl(url) ?: return null
        val dir = File(context.cacheDir, PreviewAudioPolicy.DIR)
        val name = PreviewAudioPolicy.cacheFileName(safe)
        val file = File(dir, name)
        val lock = locks.getOrPut(name) { Any() }
        synchronized(lock) {
            if (file.isFile && file.length() > 0) {
                file.setLastModified(System.currentTimeMillis())
                return file
            }
            if (!dir.isDirectory && !dir.mkdirs()) return null
            val tmp = File(dir, "$name.part")
            // 两个试机声的试听就在安装包里：没有网也听得到。
            val asset = StarterVoices.previewAsset(safe)
            val ok = runCatching {
                if (asset == null) download(safe, tmp)
                else context.assets.open(asset).use { input -> tmp.outputStream().use { out -> input.copyTo(out) } } > 0L
            }.getOrDefault(false)
            if (!ok || sniff(tmp) == null || !tmp.renameTo(file)) {
                tmp.delete()
                return null
            }
            evict(dir)
            return file
        }
    }

    private fun download(startUrl: String, dest: File): Boolean {
        var current = startUrl
        repeat(PreviewAudioPolicy.MAX_REDIRECTS + 1) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = PreviewAudioPolicy.CONNECT_TIMEOUT_MS
                readTimeout = PreviewAudioPolicy.READ_TIMEOUT_MS
                instanceFollowRedirects = false
                requestMethod = "GET"
                setRequestProperty("User-Agent", "WhaleVC-Preview/1.0")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location") ?: return false
                    current = PreviewAudioPolicy.validateUrl(URL(URL(current), location).toString()) ?: return false
                    return@repeat
                }
                if (code !in 200..299) return false
                if (conn.contentLengthLong > PreviewAudioPolicy.MAX_BYTES) return false
                var total = 0L
                conn.inputStream.use { input ->
                    dest.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > PreviewAudioPolicy.MAX_BYTES) return false
                            out.write(buf, 0, n)
                        }
                    }
                }
                return total > 0
            } finally {
                conn.disconnect()
            }
        }
        return false
    }

    private fun sniff(file: File): String? = runCatching {
        val header = ByteArray(12)
        val n = file.inputStream().use { it.read(header) }
        PreviewAudioPolicy.sniffFormat(header, n.coerceAtLeast(0))
    }.getOrNull()

    private fun evict(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        val victims = PreviewAudioPolicy.evictions(files.map { PreviewAudioPolicy.CachedFile(it.name, it.length(), it.lastModified()) })
        for (name in victims) File(dir, name).delete()
    }
}
