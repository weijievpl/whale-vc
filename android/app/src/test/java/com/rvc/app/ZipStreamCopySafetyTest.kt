package com.rvc.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 【A2】外部 ZIP 单次流导入：`BoundedStreams.copyZipStreamBounded` 的行为锁定。
 *
 * 背景（真机问题）：
 * - 微信 / QQ / 部分云盘的 `content://` 是一次性管道 provider，同一 URI 第二次
 *   `openInputStream()` 直接失败 → 「预检一次 + 拷贝再开一次」必然导入失败；
 * - `InputStream.read(ByteArray)` 不保证一次读满，分片流会把合法 ZIP 误判成非法；
 * - 误选几百 MB 视频必须在读出 4 字节后立刻拒止，不能先整份拷进私有目录。
 */
class ZipStreamCopySafetyTest {

    private val zipHeader = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

    private fun payload(n: Int): ByteArray = ByteArray(n) { (it % 251).toByte() }

    private fun zipBytes(extra: Int): ByteArray = zipHeader + payload(extra)

    private fun expectIae(block: () -> Unit): String {
        try {
            block()
        } catch (e: IllegalArgumentException) {
            return e.message.orEmpty()
        }
        fail("expected IllegalArgumentException")
        return ""
    }

    /** 只允许顺序读、拒绝 mark/reset/skip/available 的「一次性管道」流。 */
    private class StrictSinglePassStream(private val data: ByteArray) : InputStream() {
        private var pos = 0

        override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xff else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) return -1
            val n = minOf(len, data.size - pos)
            System.arraycopy(data, pos, b, off, n)
            pos += n
            return n
        }

        override fun available(): Int = throw IllegalStateException("不应调用 available()")
        override fun mark(readlimit: Int) = throw IllegalStateException("不应调用 mark()")
        override fun reset() = throw IllegalStateException("不应调用 reset()")
        override fun skip(n: Long): Long = throw IllegalStateException("不应调用 skip()")
    }

    /** 每次 read 只吐 1 字节的分片流（模拟慢速管道）。 */
    private class OneByteStream(private val data: ByteArray) : InputStream() {
        private var pos = 0

        override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xff else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) return -1
            b[off] = data[pos++]
            return 1
        }
    }

    /** 统计被读走多少字节的流，用来断言「早期拒止没有继续消费数据」。 */
    private class CountingStream(private val data: ByteArray) : InputStream() {
        var consumed = 0
        private var pos = 0

        override fun read(): Int = if (pos < data.size) {
            consumed++
            data[pos++].toInt() and 0xff
        } else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) return -1
            val n = minOf(len, data.size - pos)
            System.arraycopy(data, pos, b, off, n)
            pos += n
            consumed += n
            return n
        }
    }

    // ---------------------------------------------------------------- 正常路径

    @Test
    fun `copies a complete zip stream byte for byte`() {
        val src = zipBytes(5000)
        val out = ByteArrayOutputStream()
        BoundedStreams.copyZipStreamBounded(ByteArrayInputStream(src), out, 1L shl 20, "too big")
        assertArrayEquals(src, out.toByteArray())
    }

    @Test
    fun `one byte per read chunked stream still passes the magic check`() {
        val src = zipBytes(64)
        val out = ByteArrayOutputStream()
        // 旧写法 input.read(ByteArray(4)) 在这种流上只拿到 1 字节 → 会误判成非法 ZIP。
        BoundedStreams.copyZipStreamBounded(OneByteStream(src), out, 1L shl 20, "too big")
        assertArrayEquals(src, out.toByteArray())
    }

    @Test
    fun `single use stream is consumed once in order without mark reset or skip`() {
        val src = zipBytes(300)
        val out = ByteArrayOutputStream()
        BoundedStreams.copyZipStreamBounded(StrictSinglePassStream(src), out, 1L shl 20, "too big")
        assertArrayEquals(src, out.toByteArray())
    }

    // ---------------------------------------------------------------- 早期拒止

    @Test
    fun `non zip headers are rejected after at most four bytes and write nothing`() {
        val samples = listOf(
            "mp4" to byteArrayOf(0x00, 0x00, 0x00, 0x18),
            "png" to byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47),
            "text" to "hello world".toByteArray(),
            "empty archive PK\\x05\\x06" to byteArrayOf(0x50, 0x4B, 0x05, 0x06),
        )
        samples.forEach { (name, head) ->
            val counter = CountingStream(head + payload(200_000))
            val out = ByteArrayOutputStream()
            val msg = expectIae { BoundedStreams.copyZipStreamBounded(counter, out, 1L shl 20, "too big") }
            assertEquals("所选文件不是有效的 ZIP 压缩包", msg)
            assertEquals("$name: 不得写出任何字节", 0, out.size())
            assertTrue("$name: 读取字节数必须 ≤ 4，实际 ${counter.consumed}", counter.consumed <= 4)
        }
    }

    @Test
    fun `empty and short streams are rejected with nothing written`() {
        listOf(0, 1, 2, 3).forEach { n ->
            val out = ByteArrayOutputStream()
            val msg = expectIae {
                BoundedStreams.copyZipStreamBounded(ByteArrayInputStream(zipHeader.copyOf(n)), out, 1L shl 20, "too big")
            }
            assertEquals("$n 字节流必须判为非法 ZIP", "所选文件不是有效的 ZIP 压缩包", msg)
            assertEquals("$n 字节流不得写出任何字节", 0, out.size())
        }
    }

    // ---------------------------------------------------------------- 上限

    @Test
    fun `oversize stream stops exactly at the limit when data arrives byte by byte`() {
        val maxBytes = 64L
        val src = zipBytes(200)
        val out = ByteArrayOutputStream()
        val msg = expectIae { BoundedStreams.copyZipStreamBounded(OneByteStream(src), out, maxBytes, "超过上限") }
        assertEquals("超过上限", msg)
        assertEquals("必须恰好停在 maxBytes", maxBytes.toInt(), out.size())
        assertArrayEquals(src.copyOf(maxBytes.toInt()), out.toByteArray())
    }

    @Test
    fun `oversize stream never writes the out of range chunk`() {
        val maxBytes = 64L
        val src = zipBytes(200)
        val out = ByteArrayOutputStream()
        val msg = expectIae { BoundedStreams.copyZipStreamBounded(ByteArrayInputStream(src), out, maxBytes, "超过上限") }
        assertEquals("超过上限", msg)
        assertTrue("写出字节数不得越界：${out.size()}", out.size() <= maxBytes)
        assertArrayEquals("已写出的前缀必须与源一致", src.copyOf(out.size()), out.toByteArray())
    }

    @Test
    fun `invalid max bytes are rejected`() {
        listOf(0L, -1L, 1L, 2L, 3L).forEach { m ->
            val out = ByteArrayOutputStream()
            expectIae { BoundedStreams.copyZipStreamBounded(ByteArrayInputStream(zipBytes(10)), out, m, "too big") }
            assertEquals("$m 不得写出任何字节", 0, out.size())
        }
    }

    @Test
    fun `rar and 7z files say what they are`() {
        val archives = mapOf(
            "RAR" to byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00),
            "7z" to byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C),
        )
        for ((name, bytes) in archives) {
            val out = ByteArrayOutputStream()
            val msg = runCatching { BoundedStreams.copyZipStreamBounded(bytes.inputStream(), out, 1L shl 20, "超过上限") }.exceptionOrNull()?.message.orEmpty()
            assertTrue("$name → $msg", msg.startsWith("这是 $name 压缩包") && msg.contains("重新压成 ZIP"))
            assertEquals("$name: 不得写出任何字节", 0, out.size())
        }
    }

    @Test
    fun `a cancelled copy stops at the next block`() {
        var asked = 0
        val out = ByteArrayOutputStream()
        val zip = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(1_000_000)
        val stopped = runCatching {
            BoundedStreams.copyZipStreamBounded(CancellableInput(zip.inputStream()) { ++asked > 3 }, out, 1L shl 30, "超过上限")
        }.exceptionOrNull()
        assertTrue("$stopped", stopped is com.rvc.app.pthimport.PthImportCancelled)
        assertTrue("只写了取消之前的几块：${out.size()}", out.size() in 1..200_000)
    }

    // ---------------------------------------------------------------- 源码护栏

    private fun source(rel: String): String {
        val candidates = listOf(File("src/main/java/com/rvc/app/$rel"), File("app/src/main/java/com/rvc/app/$rel"))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到源码 $rel，cwd=${File(".").absolutePath}")
    }

    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("找不到 $signature", start >= 0)
        val nextFun = src.indexOf("\n    fun ", start + signature.length)
        val nextSection = src.indexOf("\n    // ----------------", start + signature.length)
        val end = listOf(nextFun, nextSection).filter { it > start }.minOrNull() ?: src.length
        return src.substring(start, end)
    }

    @Test
    fun `importExternalZip no longer opens the uri stream itself`() {
        val body = functionBody(source("RvcViewModel.kt"), "fun importExternalZip(")
        assertFalse("importExternalZip 不得再自己 openInputStream（一次性 provider 会失败）", body.contains("openInputStream("))
        assertTrue("必须委托 RoleManager.importUri", body.contains("RoleManager.importUri("))
    }

    @Test
    fun `importUri validates magic and metadata query is failure tolerant`() {
        val body = functionBody(source("RoleManager.kt"), "fun importUri(")
        assertTrue("必须调用 copyZipStreamBounded", body.contains("copyZipStreamBounded("))
        assertTrue("SIZE 元查询必须有 runCatching 兜底", body.contains("runCatching"))
        assertTrue("临时包要登记在用，不然会被安装前的清理删掉", body.contains("withIncoming(filesDir) { tmp ->"))
        assertEquals(
            "整个 importUri 只允许打开一次流",
            1,
            Regex("openInputStream\\(").findAll(body).count(),
        )
    }
}
