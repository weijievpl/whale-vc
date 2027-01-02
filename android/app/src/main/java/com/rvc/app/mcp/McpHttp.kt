/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException

/** 请求不合规矩，或者太大、太慢。[status] 是要回给对方的状态码。 */
internal class HttpTrouble(val status: Int, why: String) : IOException(why)

/** 请求头。名字不分大小写。 */
internal class HttpHead(val method: String, val target: String, private val fields: List<Pair<String, String>>) {
    val path: String get() = target.substringBefore('?')

    /** 只该出现一次的字段写了两遍，就不猜该信哪个。 */
    fun one(name: String): String? {
        val found = fields.filter { it.first.equals(name, ignoreCase = true) }
        if (found.size > 1) throw HttpTrouble(400, "$name 写了不止一次")
        return found.firstOrNull()?.second
    }

    /** 可以分几次写的字段，合成一行。 */
    fun all(name: String): String? = fields.filter { it.first.equals(name, ignoreCase = true) }.takeIf { it.isNotEmpty() }?.joinToString(", ") { it.second }
}

internal class HttpAnswer(
    val status: Int,
    val body: ByteArray = NOTHING,
    val type: String = JSON,
    val extra: List<Pair<String, String>> = emptyList(),
    /** 正文是这个文件，边读边发，不先读进内存。 */
    val file: File? = null,
) {
    val text: String get() = body.toString(Charsets.UTF_8)

    companion object {
        const val JSON = "application/json"
        private val NOTHING = ByteArray(0)
        fun json(status: Int, value: Any?, extra: List<Pair<String, String>> = emptyList()) =
            HttpAnswer(status, McpJson.write(value).toByteArray(Charsets.UTF_8), extra = extra)
    }
}

/**
 * 只够这一件事用的 HTTP/1.1（纯 JVM）：一条连接一个请求，读多少、等多久都有上限。
 * 头和正文分开读：口令不对的人，正文一个字节都不收。
 */
internal class HttpReader(
    input: InputStream, private var deadlineMs: Long,
    /** 每次去读之前告诉外面：最多还能等多少毫秒。 */
    private val limit: (Long) -> Unit = {},
    private val clock: () -> Long,
) {
    private val input = input.buffered(4_096)

    /** 头和分块的长度行还能再收多少个字节。 */
    private var room = MOST_HEAD

    fun head(): HttpHead {
        val first = line().split(' ')
        if (first.size != 3 || !first[0].all { it in 'A'..'Z' } || first[0].isEmpty()) throw HttpTrouble(400, "请求行不对")
        if (first[2] != "HTTP/1.1" && first[2] != "HTTP/1.0") throw HttpTrouble(505, "只认 HTTP/1.1")
        if (!first[1].startsWith("/")) throw HttpTrouble(400, "请求地址不对")
        val fields = ArrayList<Pair<String, String>>()
        while (true) {
            val line = line()
            if (line.isEmpty()) break
            if (fields.size >= MOST_FIELDS) throw HttpTrouble(431, "请求头太多")
            val colon = line.indexOf(':')
            val name = line.take(colon.coerceAtLeast(0))
            if (name.isEmpty() || !name.all { token(it) }) throw HttpTrouble(400, "请求头不对")
            fields += name to line.substring(colon + 1).trim(' ', '\t')
        }
        return HttpHead(first[0], first[1], fields)
    }

    /** 正文大的，从现在起多等一会儿。 */
    fun patient(ms: Long) {
        deadlineMs = clock() + ms
    }

    fun body(head: HttpHead, most: Int, goOn: () -> Unit = {}): ByteArray = ByteArrayOutputStream().also { pour(head, most, it, goOn) }.toByteArray()

    /** 读正文，读一段写一段。[goOn] 在对方等着「可以发了」时叫一次。 */
    fun pour(head: HttpHead, most: Int, out: OutputStream, goOn: () -> Unit = {}) {
        val length = head.one("Content-Length")
        val coding = head.one("Transfer-Encoding")
        if (coding != null) {
            if (length != null) throw HttpTrouble(400, "长度写了两种")
            if (!coding.equals("chunked", ignoreCase = true)) throw HttpTrouble(501, "不支持这种传法")
            greet(head, goOn)
            return chunks(most, out)
        }
        if (length == null) return
        if (length.isEmpty() || length.length > 12 || !length.all { it in '0'..'9' }) throw HttpTrouble(400, "长度不对")
        if (length.toLong() > most) throw HttpTrouble(413, "请求太大")
        greet(head, goOn)
        pass(length.toInt(), out)
    }

    private fun greet(head: HttpHead, goOn: () -> Unit) {
        val wish = head.one("Expect") ?: return
        if (!wish.equals("100-continue", ignoreCase = true)) throw HttpTrouble(417, "不支持这种约定")
        goOn()
    }

    private fun chunks(most: Int, out: OutputStream) {
        var got = 0L
        while (true) {
            // 一行一行地限，不和头合起来算：正文大、每块又小的，光长度行加起来就不少。
            room = MOST_CHUNK_LINE
            val size = line().substringBefore(';').trim()
            if (size.isEmpty() || size.length > 8 || !size.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) throw HttpTrouble(400, "分块长度不对")
            val n = size.toLong(16)
            if (n == 0L) break
            if (got + n > most) throw HttpTrouble(413, "请求太大")
            pass(n.toInt(), out)
            got += n
            if (line().isNotEmpty()) throw HttpTrouble(400, "分块没收尾")
        }
        room = MOST_HEAD
        while (line().isNotEmpty()) Unit
    }

    private fun pass(count: Int, out: OutputStream) {
        val part = ByteArray(minOf(count, PART))
        var left = count
        while (left > 0) {
            val n = waiting { input.read(part, 0, minOf(left, part.size)) }
            if (n < 0) throw HttpTrouble(400, "没发完就断了")
            out.write(part, 0, n)
            left -= n
        }
    }

    /** 一行，必须以回车换行收尾。整个头不超过 [MOST_HEAD]，分块的长度行各不超过 [MOST_CHUNK_LINE]。 */
    private fun line(): String {
        val out = StringBuilder()
        while (true) {
            val c = next()
            if (c == '\r'.code) {
                if (next() != '\n'.code) throw HttpTrouble(400, "换行不对")
                return out.toString()
            }
            if (c < ' '.code && c != '\t'.code || c == 0x7F) throw HttpTrouble(400, "请求头里有不该有的字")
            out.append(c.toChar())
        }
    }

    private fun next(): Int {
        if (--room < 0) throw HttpTrouble(431, "请求头太长")
        val c = waiting { input.read() }
        if (c < 0) throw HttpTrouble(400, "没发完就断了")
        return c
    }

    private inline fun waiting(read: () -> Int): Int {
        val left = deadlineMs - clock()
        if (left <= 0) throw HttpTrouble(408, "等太久了")
        limit(left)
        val got = try {
            read()
        } catch (_: SocketTimeoutException) {
            throw HttpTrouble(408, "等太久了")
        }
        if (clock() > deadlineMs) throw HttpTrouble(408, "等太久了")
        return got
    }

    companion object {
        const val MOST_HEAD = 16 * 1024
        const val MOST_FIELDS = 64
        private const val MOST_CHUNK_LINE = 1024
        private const val PART = 32 * 1024
        private fun token(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "!#$%&'*+-.^_`|~"
    }
}

internal object HttpWriter {
    private val GO_ON = "HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII)

    fun goOn(out: OutputStream) {
        out.write(GO_ON)
        out.flush()
    }

    fun write(out: OutputStream, answer: HttpAnswer) {
        val file = answer.file ?: return send(out, answer, answer.body.size.toLong()) { out.write(answer.body) }
        // 先打开再报长度：发到一半文件被清理掉，也还读得完。
        FileInputStream(file).use { from -> send(out, answer, from.channel.size()) { from.copyTo(out) } }
    }

    private inline fun send(out: OutputStream, answer: HttpAnswer, size: Long, body: () -> Unit) {
        val head = buildString {
            append("HTTP/1.1 ").append(answer.status).append(' ').append(WORDS[answer.status] ?: "Status").append("\r\n")
            if (size > 0) append("Content-Type: ").append(answer.type).append("\r\n")
            append("Content-Length: ").append(size).append("\r\n")
            // 里面有这台手机的设置，不许中间的代理留一份。
            append("Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n")
            for ((name, value) in answer.extra) append(name).append(": ").append(value).append("\r\n")
            append("\r\n")
        }
        out.write(head.toByteArray(Charsets.US_ASCII))
        body()
        out.flush()
    }

    private val WORDS = mapOf(
        200 to "OK", 202 to "Accepted", 400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found",
        405 to "Method Not Allowed", 406 to "Not Acceptable", 408 to "Request Timeout", 409 to "Conflict", 413 to "Content Too Large",
        415 to "Unsupported Media Type", 417 to "Expectation Failed", 429 to "Too Many Requests", 431 to "Request Header Fields Too Large",
        500 to "Internal Server Error", 501 to "Not Implemented", 503 to "Service Unavailable", 505 to "HTTP Version Not Supported",
    )
}
