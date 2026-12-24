package com.rvc.app.pthimport

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 core/src/main/kotlin/micmask/core/MiniZip.kt，86 行），
 * 改动（M2 报告 §1.2，均有意为之）：
 *  1. 新增 openStream(name) 分块流式读：边解压边消费，不得整包进内存；
 *     每次 read 都按当前 pos 显式 seek(pos)，防止多个流共享同一 RandomAccessFile
 *     时互相串位（大脑 P1 要求）；buf() 的 seek+readFully 同样在 raf 锁内完成。
 *  2. 边界检查前置：central directory 条目数上限 65,536、单条目解压后大小上限 2 GiB，
 *     超限直接抛 IllegalArgumentException，不读内容；另加目录过大与目录越界检查。
 *  3. 上游 entries 是构造时解析的 val、Entry 字段名为 lho；此处按 M2 骨架改为
 *     entries() 函数（结果惰性缓存，只解析一次）与 Entry.offset 字段，语义不变。
 *  4. T-133：条目名不是 UTF-8 时按 GB18030 读（见 [decodeName]），认出加了密码的条目，可直接按条目打开。
 * 其余逻辑（EOCD/EOCD64 定位、ZIP64 额外字段、stored/deflate）照搬上游。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * 只读 zip，专为 PyTorch .pth 写。
 *
 * 不用 java.util.zip.ZipFile 的原因（照搬上游注释，MiniZip.kt:8-11）：
 * 安卓 ZipFile 会拒绝 PyTorch 写出的 zip（对齐用额外字段、ZIP64 等），电脑 JDK 却能打开。
 * 支持 ZIP64、stored（method 0）与 deflate（method 8），其他压缩方式抛错。
 */
class MiniZip(private val file: File) : AutoCloseable {
    private val raf = RandomAccessFile(file, "r")

    companion object {
        const val MAX_ENTRIES = 65_536
        /** 单条目解压后大小上限 2 GiB（与 SafeZipInstaller 展开总量上限对齐）。 */
        const val MAX_ENTRY_BYTES = 2L * 1024 * 1024 * 1024

        /**
         * 条目名的编码。标明是 UTF-8 的、本来就合乎 UTF-8 的照 UTF-8 读；其余按 GB18030 读——
         * 中文 Windows 自带的压缩和不少老工具写中文名用的就是它，硬当 UTF-8 读会变成一串问号。
         */
        internal fun decodeName(raw: ByteArray, markedUtf8: Boolean): String {
            if (markedUtf8) return String(raw, Charsets.UTF_8)
            return try {
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString()
            } catch (_: java.nio.charset.CharacterCodingException) {
                String(raw, runCatching { Charset.forName("GB18030") }.getOrDefault(Charsets.UTF_8))
            }
        }
    }

    data class Entry(
        val name: String,
        val method: Int,
        val csize: Long,
        val size: Long,
        val offset: Long,
        /** 加了密码：能看到名字，内容读不出来。 */
        val encrypted: Boolean = false,
    )

    private fun buf(pos: Long, n: Int): ByteBuffer {
        val a = ByteArray(n)
        synchronized(raf) { raf.seek(pos); raf.readFully(a) }
        return ByteBuffer.wrap(a).order(ByteOrder.LITTLE_ENDIAN)
    }

    private val cachedEntries: List<Entry> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { parseEntries() }

    fun entries(): List<Entry> = cachedEntries

    private fun parseEntries(): List<Entry> {
        val len = raf.length()
        val tail = minOf(len, 65557L).toInt()
        val t = buf(len - tail, tail)
        var eocd = -1
        for (i in tail - 22 downTo 0) if (t.getInt(i) == 0x06054b50) { eocd = i; break }
        require(eocd >= 0) { "找不到 zip 目录（文件不完整或不是 zip）" }
        var count = t.getShort(eocd + 10).toLong() and 0xffff
        var cdSize = t.getInt(eocd + 12).toLong() and 0xffffffffL
        var cdOff = t.getInt(eocd + 16).toLong() and 0xffffffffL
        val locPos = eocd - 20
        if (locPos >= 0 && t.getInt(locPos) == 0x07064b50) {
            val z = buf(t.getLong(locPos + 8), 56)
            require(z.getInt(0) == 0x06064b50) { "ZIP64 目录损坏" }
            count = z.getLong(32); cdSize = z.getLong(40); cdOff = z.getLong(48)
        }
        require(count <= MAX_ENTRIES) { "zip 条目数 $count 超过上限 $MAX_ENTRIES" }
        require(cdSize <= Int.MAX_VALUE) { "zip 目录过大" }
        require(cdOff >= 0 && cdOff + cdSize <= len) { "zip 目录越界" }
        val cd = buf(cdOff, cdSize.toInt())
        val list = ArrayList<Entry>()
        var p = 0
        repeat(count.toInt()) {
            require(cd.getInt(p) == 0x02014b50) { "zip 目录项损坏" }
            val flags = cd.getShort(p + 8).toInt()
            val method = cd.getShort(p + 10).toInt() and 0xffff
            var cs = cd.getInt(p + 20).toLong() and 0xffffffffL
            var us = cd.getInt(p + 24).toLong() and 0xffffffffL
            val nl = cd.getShort(p + 28).toInt() and 0xffff
            val xl = cd.getShort(p + 30).toInt() and 0xffff
            val cl = cd.getShort(p + 32).toInt() and 0xffff
            var lho = cd.getInt(p + 42).toLong() and 0xffffffffL
            val rawName = ByteArray(nl).also { a -> cd.position(p + 46); cd.get(a) }
            var name = decodeName(rawName, flags and 0x800 != 0)
            var x = p + 46 + nl; val xe = x + xl
            while (x + 4 <= xe) {
                val id = cd.getShort(x).toInt() and 0xffff; val sz = cd.getShort(x + 2).toInt() and 0xffff
                if (id == 1) {
                    var q = x + 4
                    if (us == 0xffffffffL) { us = cd.getLong(q); q += 8 }
                    if (cs == 0xffffffffL) { cs = cd.getLong(q); q += 8 }
                    if (lho == 0xffffffffL) { lho = cd.getLong(q) }
                }
                // WinRAR 等把 UTF-8 名字另放一份，前 5 字节是版本和原名的校验值，对得上才用。
                if (id == 0x7075 && sz > 5 && x + 4 + sz <= xe && cd.getInt(x + 5) == CRC32().apply { update(rawName) }.value.toInt()) {
                    name = String(ByteArray(sz - 5).also { a -> cd.position(x + 9); cd.get(a) }, Charsets.UTF_8)
                }
                x += 4 + sz
            }
            list += Entry(name, method, cs, us, lho, encrypted = flags and 1 != 0)
            p += 46 + nl + xl + cl
        }
        return list
    }

    fun names(): List<String> = entries().map { it.name }

    fun read(name: String): ByteArray = readBounded(name, MAX_ENTRY_BYTES)

    fun readBounded(name: String, maxBytes: Long): ByteArray {
        require(maxBytes >= 0) { "条目读取上限不能为负数：$name" }
        val e = entries().firstOrNull { it.name == name }
            ?: throw IllegalArgumentException("zip 内无条目：$name")
        val limit = minOf(MAX_ENTRY_BYTES, maxBytes)
        require(e.size >= 0) { "zip 条目声明大小为负数：${e.name}" }
        require(e.size <= MAX_ENTRY_BYTES) { "条目超过 2 GiB 上限：${e.name}" }
        require(e.size <= limit) { "zip 条目声明大小超过读取上限：${e.name}" }
        require(e.size <= Int.MAX_VALUE.toLong() - 8) { "条目过大：${e.name}" }
        val out = ByteArrayOutputStream(minOf(e.size, 64L * 1024).toInt())
        var total = 0L
        openStream(name, maxBytes).use { input ->
            val chunk = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                if (n == 0) continue
                total += n
                if (total > limit || total > e.size) throw IllegalArgumentException("zip 条目实际解压大小超过声明或读取上限：${e.name}")
                out.write(chunk, 0, n)
            }
        }
        require(total == e.size) { "zip 条目实际解压大小与声明不符：${e.name}" }
        return out.toByteArray()
    }

    private fun dataStart(e: Entry): Long {
        val h = buf(e.offset, 30)
        require(h.getInt(0) == 0x04034b50) { "zip 数据头损坏：${e.name}" }
        return e.offset + 30 + (h.getShort(26).toInt() and 0xffff) + (h.getShort(28).toInt() and 0xffff)
    }

    fun openStream(name: String, maxBytes: Long = MAX_ENTRY_BYTES): InputStream =
        openStream(entries().firstOrNull { it.name == name } ?: throw IllegalArgumentException("zip 内无条目：$name"), maxBytes)

    fun openStream(e: Entry, maxBytes: Long = MAX_ENTRY_BYTES): InputStream {
        require(maxBytes >= 0) { "条目读取上限不能为负数：${e.name}" }
        require(!e.encrypted) { "压缩包有密码，请先解开再导入" }
        val limit = minOf(MAX_ENTRY_BYTES, maxBytes)
        require(e.size >= 0) { "zip 条目声明大小为负数：${e.name}" }
        require(e.size <= MAX_ENTRY_BYTES) { "条目超过 2 GiB 上限：${e.name}" }
        require(e.size <= limit) { "zip 条目声明大小超过读取上限：${e.name}" }
        val start = dataStart(e)
        val raw = object : InputStream() {
            private var pos = start
            private var remaining = e.csize
            private val buf = ByteArray(64 * 1024)
            private val one = ByteArray(1)
            override fun read(): Int {
                val r = read(one, 0, 1)
                return if (r <= 0) -1 else one[0].toInt() and 0xff
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                if (len <= 0) return 0
                val n = minOf(len.toLong(), remaining, buf.size.toLong()).toInt()
                val r = synchronized(raf) { raf.seek(pos); raf.read(buf, 0, n) }
                if (r <= 0) return -1
                pos += r
                remaining -= r
                System.arraycopy(buf, 0, b, off, r)
                return r
            }
        }
        val decoded = when (e.method) {
            0 -> raw
            8 -> InflaterInputStream(raw, Inflater(true), 64 * 1024)
            else -> throw IllegalArgumentException("不支持的压缩方式 method=${e.method}（仅 stored/deflate）")
        }
        return object : InputStream() {
            private var actualBytes = 0L
            private var eof = false
            private val one = ByteArray(1)
            private fun reachedEof() {
                eof = true
                if (actualBytes != e.size) throw IllegalArgumentException("zip 条目实际解压大小与声明不符：${e.name}")
            }
            override fun read(): Int {
                val n = read(one, 0, 1)
                return if (n < 0) -1 else one[0].toInt() and 0xff
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
                if (len == 0) return 0
                if (eof) return -1
                val cap = minOf(e.size, limit)
                val remainingCap = cap - actualBytes
                val ask = minOf(len.toLong(), remainingCap + 1L).toInt()
                val n = decoded.read(b, off, ask)
                if (n < 0) { reachedEof(); return -1 }
                if (n.toLong() > remainingCap) throw IllegalArgumentException("zip 条目实际解压大小超过声明或读取上限：${e.name}")
                actualBytes += n
                return n
            }
            override fun close() = decoded.close()
        }
    }

    override fun close() = runCatching { raf.close() }.let { }
}
