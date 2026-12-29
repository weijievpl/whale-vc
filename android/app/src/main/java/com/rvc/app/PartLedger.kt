/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import org.json.JSONArray
import org.json.JSONObject

/** 文件里的一段：[start] 到 [end]，两头都算。[next] 是第一个还没写进去的，只有正在下这一段的那条连接会改它。 */
internal class PartSpan(val start: Long, val end: Long, next: Long = start) {
    @Volatile var next: Long = next
    val got: Long get() = next - start
    val full: Boolean get() = next > end
}

/**
 * 没下完的文件的账本（纯 JVM）：分成哪几段、每段收到了哪里，还有对方那份文件的记号。
 *
 * 几段同时写，文件的长度说明不了下了多少，只有账本上的才算数。[etag] 为 null 是对方没给靠得住的记号：
 * 这样的半截下次认不出是不是同一个文件，不记账，也不接着下。
 */
internal class PartLedger(
    private val sha256: String,
    val size: Long,
    val etag: String?,
    /** 最后是从哪里给的，见 [placeOf]。 */
    val place: String,
    val spans: List<PartSpan>,
) {
    val done: Long get() = spans.sumOf { it.got }
    val full: Boolean get() = spans.all { it.full }

    /** 写进账本的样子。[nexts] 是已经确实存进手机的位置，不是眼下最新的。 */
    fun write(nexts: List<Long>): String = JSONObject()
        .put("v", VERSION).put("sha256", sha256).put("size", size).put("etag", etag).put("place", place)
        .put("spans", JSONArray(spans.zip(nexts) { span, next -> JSONArray(listOf(span.start, span.end, next)) }))
        .toString()

    companion object {
        private const val VERSION = 2

        /** 最多分几段，也是最多同时开几条连接。 */
        const val LANES = 4

        /** 账本再长也就这么点。 */
        const val MAX_BYTES = 4_096

        /** 小文件整个下，大文件平分成 [LANES] 段。 */
        fun plan(size: Long): List<PartSpan> =
            if (size < SharedDownloader.RANGE_MIN_SIZE) listOf(PartSpan(0L, size - 1L))
            else SharedDownloader.planRanges(size, LANES).map { PartSpan(it.start, it.endInclusive) }

        /** 读回来。不是这个文件的、几段拼不满的、账上记的比手机里存的还多的，都当没有。[onDisk] 是那半截文件多长。 */
        fun read(text: String, sha256: String, size: Long, onDisk: Long): PartLedger? = runCatching {
            val said = JSONObject(text)
            if (said.getInt("v") != VERSION || said.getString("sha256") != sha256 || said.getLong("size") != size) return null
            val etag = strong(said.getString("etag")) ?: return null
            val rows = said.getJSONArray("spans")
            if (rows.length() !in 1..LANES) return null
            val spans = List(rows.length()) { i -> rows.getJSONArray(i).let { PartSpan(it.getLong(0), it.getLong(1), it.getLong(2)) } }
            var from = 0L
            for (span in spans) {
                if (span.start != from || span.end < span.start || span.next !in span.start..span.end + 1) return null
                if (span.got > 0L && span.next > onDisk) return null
                from = span.end + 1
            }
            if (from == size) PartLedger(sha256, size, etag, said.getString("place"), spans) else null
        }.getOrNull()

        private val STRONG = Regex("\"[\\x21\\x23-\\x7E\\x80-\\xFF]{1,256}\"")

        /** 只认一个字节都不差才相同的那种记号；`W/` 开头的只说「差不多」，拼文件不能靠它。 */
        fun strong(etag: String?): String? = etag?.trim()?.takeIf(STRONG::matches)

        /** 最后给文件的那个地址，只留路径、只记摘要：带签名的部分每次都不同，也不该存下来；换一台机器给的还是同一份。 */
        fun placeOf(path: String): String =
            MessageDigest.getInstance("SHA-256").digest(path.toByteArray(Charsets.UTF_8)).take(16).joinToString("") { "%02x".format(it) }

        /** 对方让等多久：写的是秒数，或者一个钟点。没写、写得不对的返回 null。 */
        fun waitMs(header: String?, wallNow: Long): Long? {
            val said = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (said.all(Char::isDigit)) return said.toLongOrNull()?.takeIf { it <= MAX_WAIT_S }?.let { it * 1_000L } ?: (MAX_WAIT_S * 1_000L)
            return runCatching { ZonedDateTime.parse(said, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - wallNow }.getOrNull()?.coerceIn(0L, MAX_WAIT_S * 1_000L)
        }

        private const val MAX_WAIT_S = 86_400L
    }
}
