/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-234：只够这一件事用的 HTTP。写法不对、太大、太慢的都当场说不，不猜。 */
class McpHttpTest {
    private fun reader(text: String) = HttpReader(ByteArrayInputStream(text.toByteArray(Charsets.ISO_8859_1)), Long.MAX_VALUE) { 0L }
    private fun status(text: String, most: Int = 100): Int = assertThrows(text.take(60), HttpTrouble::class.java) { reader(text).run { body(head(), most) } }.status

    @Test fun anOrdinaryPostIsReadWhole() {
        val from = reader("POST /mcp?x=1 HTTP/1.1\r\nhost: 127.0.0.1:45210\r\nAccept: a\r\nACCEPT: b\r\nContent-Length: 5\r\n\r\nhello后面的不读")
        val head = from.head()
        assertEquals("POST", head.method)
        assertEquals("/mcp", head.path)
        assertEquals("127.0.0.1:45210", head.one("Host"))
        assertEquals("a, b", head.all("accept"))
        assertNull(head.one("Authorization"))
        assertEquals("hello", from.body(head, 5).toString(Charsets.UTF_8))
    }

    @Test fun chunkedBodiesAreJoined() {
        val from = reader("POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nwhal\r\n2;x=y\r\ne!\r\n0\r\nTrailer: z\r\n\r\n")
        assertEquals("whale!", from.body(from.head(), 100).toString(Charsets.UTF_8))
    }

    /** 正文大、每块又小：长度行加起来比头的上限还多，也收得下；单独一行写得没完没了的不收。 */
    @Test fun manySmallChunksAddUp() {
        val whole = "0123456789abcdef".repeat(4_000)
        val from = reader("POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n" + whole.chunked(16).joinToString("") { "10\r\n$it\r\n" } + "0\r\n\r\n")
        assertEquals(whole, from.body(from.head(), 70_000).toString(Charsets.UTF_8))
        assertEquals(431, status("POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n1;${"x".repeat(2_000)}\r\na\r\n0\r\n\r\n"))
    }

    /** 两种长度都写、写两遍、写成负数：不同的程序会各信各的，这正是夹带请求的老办法。 */
    @Test fun anAmbiguousLengthIsRefused() {
        assertEquals(400, status("POST / HTTP/1.1\r\nContent-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\nabc"))
        assertEquals(400, status("POST / HTTP/1.1\r\nContent-Length: 3\r\nContent-Length: 4\r\n\r\nabcd"))
        assertEquals(400, status("POST / HTTP/1.1\r\nContent-Length: -3\r\n\r\nabc"))
        assertEquals(400, status("POST / HTTP/1.1\r\nContent-Length: +3\r\n\r\nabc"))
        assertEquals(501, status("POST / HTTP/1.1\r\nTransfer-Encoding: gzip, chunked\r\n\r\n"))
        assertEquals(400, status("POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n-1\r\n"))
        assertEquals(400, status("POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nabc\r\n0\r\n\r\n"))
    }

    @Test fun brokenHeadsAreRefused() {
        assertEquals(400, status("GET /\r\n\r\n"))
        assertEquals(400, status("get / HTTP/1.1\r\n\r\n"))
        assertEquals(400, status("GET http://x/ HTTP/1.1\r\n\r\n"))
        assertEquals(505, status("GET / HTTP/2.0\r\n\r\n"))
        assertEquals("只有换行没有回车", 400, status("GET / HTTP/1.1\n\n"))
        assertEquals("名字后面有空格", 400, status("GET / HTTP/1.1\r\nHost : x\r\n\r\n"))
        assertEquals("折行写法", 400, status("GET / HTTP/1.1\r\nA: b\r\n c\r\n\r\n"))
        assertEquals(400, status("GET / HTTP/1.1\r\nA: b\u0000c\r\n\r\n"))
        assertEquals("没发完就断了", 400, status("GET / HTTP/1.1\r\nA"))
        assertEquals(400, status("POST / HTTP/1.1\r\nContent-Length: 9\r\n\r\nabc"))
    }

    @Test fun nothingGrowsWithoutALimit() {
        assertEquals(431, status("GET /${"a".repeat(HttpReader.MOST_HEAD)} HTTP/1.1\r\n\r\n"))
        assertEquals(431, status("GET / HTTP/1.1\r\n" + "A: b\r\n".repeat(HttpReader.MOST_FIELDS + 1) + "\r\n"))
        assertEquals(413, status("POST / HTTP/1.1\r\nContent-Length: 101\r\n\r\n"))
        assertEquals(413, status("POST / HTTP/1.1\r\nContent-Length: 999999999999\r\n\r\n"))
        assertEquals("一小块一小块地加，加起来也算", 413, status("POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n" + "32\r\n${"x".repeat(50)}\r\n".repeat(3)))
        assertEquals("只报一个大数、一个字节都不发", 413, status("POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n7fffffff\r\n"))
    }

    /** 每次只挤一个字节、每次都不超时的，靠总时限收住。 */
    @Test fun aSlowTalkerRunsOutOfTime() {
        var now = 0L
        val drip = object : InputStream() {
            override fun read(): Int = 'A'.code.also { now += 10 }
            override fun read(b: ByteArray, off: Int, len: Int): Int = 1.also { b[off] = read().toByte() }
        }
        val asked = ArrayList<Long>()
        assertEquals(408, assertThrows(HttpTrouble::class.java) { HttpReader(drip, 1_000, { asked += it }) { now }.head() }.status)
        assertEquals("每次只许等剩下的那么久", listOf(1_000L, 10L), listOf(asked.first(), asked.last()))
        now = 0
        val late = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int = "GET / HTTP/1.1\r\n\r\n".toByteArray().also { it.copyInto(b, off); now = 1_001 }.size
        }
        assertEquals("跨过时限才读到的不算", 408, assertThrows(HttpTrouble::class.java) { HttpReader(late, 1_000) { now }.head() }.status)
        val silent = object : InputStream() {
            override fun read(): Int = throw SocketTimeoutException()
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw SocketTimeoutException()
        }
        assertEquals(408, assertThrows(HttpTrouble::class.java) { HttpReader(silent, 1_000) { 0L }.head() }.status)
    }

    /** 太大的不说「可以发了」：话说出口，对方就真的把它全发过来。 */
    @Test fun continueIsOnlySaidWhenTheBodyIsWelcome() {
        var said = 0
        val fine = reader("POST / HTTP/1.1\r\nExpect: 100-continue\r\nContent-Length: 2\r\n\r\nok")
        assertEquals("ok", fine.body(fine.head(), 10) { said++ }.toString(Charsets.UTF_8))
        assertEquals(1, said)
        val huge = reader("POST / HTTP/1.1\r\nExpect: 100-continue\r\nContent-Length: 11\r\n\r\n")
        assertEquals(413, assertThrows(HttpTrouble::class.java) { huge.body(huge.head(), 10) { said++ } }.status)
        assertEquals(1, said)
        assertEquals(417, status("POST / HTTP/1.1\r\nExpect: coffee\r\nContent-Length: 2\r\n\r\nok"))
    }

    /** 大的正文边收边写，时限从开始收正文那一刻重新算。 */
    @Test fun aLongBodyIsPouredAndGetsMoreTime() {
        var now = 0L
        val sent = ByteArray(200_000) { it.toByte() }
        val line = "POST / HTTP/1.1\r\nContent-Length: ${sent.size}\r\n\r\n".toByteArray()
        fun from() = HttpReader(ByteArrayInputStream(line + sent), 1_000) { now }
        val out = ByteArrayOutputStream()
        from().run {
            val head = head()
            now = 900
            patient(5_000)
            now = 4_000
            pour(head, sent.size, out)
        }
        assertTrue(sent.contentEquals(out.toByteArray()))
        now = 0
        val late = assertThrows(HttpTrouble::class.java) { from().run { head().also { now = 2_000 }.let { pour(it, sent.size, ByteArrayOutputStream()) } } }
        assertEquals(408, late.status)
    }

    @Test fun aFileIsSentWithItsOwnLength() {
        val file = java.io.File.createTempFile("whale", ".wav").apply { writeBytes(ByteArray(100_000) { 7 }) }
        val out = ByteArrayOutputStream()
        HttpWriter.write(out, HttpAnswer(200, type = "audio/wav", file = file))
        file.delete()
        val text = out.toString("ISO-8859-1")
        assertTrue(text.contains("Content-Type: audio/wav\r\n") && text.contains("Content-Length: 100000\r\n"))
        assertEquals(100_000, text.substringAfter("\r\n\r\n").length)
    }

    @Test fun answersCarryTheirLengthAndAreNeverCached() {
        val out = ByteArrayOutputStream()
        HttpWriter.write(out, HttpAnswer.json(401, mapOf("a" to "鲸"), listOf("WWW-Authenticate" to "Bearer")))
        val (head, body) = out.toByteArray().toString(Charsets.UTF_8).split("\r\n\r\n")
        assertEquals("""{"a":"鲸"}""", body)
        val lines = head.split("\r\n")
        assertEquals("HTTP/1.1 401 Unauthorized", lines[0])
        assertTrue(lines.containsAll(listOf("Content-Length: 11", "Content-Type: application/json", "Cache-Control: no-store", "Connection: close", "WWW-Authenticate: Bearer")))
        val empty = ByteArrayOutputStream().also { HttpWriter.write(it, HttpAnswer(202)) }.toString("US-ASCII")
        assertTrue(empty.startsWith("HTTP/1.1 202 Accepted\r\n") && empty.contains("Content-Length: 0\r\n"))
        assertFalse("没有正文就不说是什么类型", empty.contains("\r\nContent-Type:"))
    }
}
