package com.rvc.app

import com.rvc.app.pthimport.PthImportCancelled
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream

/** 读之前先看有没有取消；取消了就抛 [PthImportCancelled]。 */
internal class CancellableInput(input: InputStream, private val isCancelled: () -> Boolean) : FilterInputStream(input) {
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (isCancelled()) throw PthImportCancelled()
        return super.read(b, off, len)
    }
}

/** 有上限的流复制：超过上限立即抛 IllegalArgumentException，避免写满存储。 */
object BoundedStreams {
    fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long, message: String) {
        require(maxBytes > 0) { "maxBytes 必须为正" }
        val buffer = ByteArray(64 * 1024)
        var copied = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            copied += count
            require(copied <= maxBytes) { message }
            output.write(buffer, 0, count)
        }
    }

    /**
     * 【A2】单次流 ZIP 导入：先**循环读满前 4 字节**校验本地文件头魔数 `PK\x03\x04`，
     * 通过后再继续有界拷贝，全程只消费传入的这一条流。
     *
     * 为什么要这样：
     * - 微信 / QQ / 部分云盘的 `content://` 是**一次性管道** provider，同一个 URI 第二次
     *   `openInputStream()` 会直接失败——所以「预检一次 + 拷贝再开一次」的写法必炸；
     * - `InputStream.read(ByteArray)` **不保证**一次填满缓冲区，慢速/分片管道首读只返回
     *   1–3 字节时，旧写法会把合法 ZIP 误判成「不是有效的 ZIP 压缩包」；
     * - 非 ZIP 大文件（误选几百 MB 视频）必须在读出 4 字节后立刻拒止，不能先整份拷进私有目录。
     *
     * 失败语义：魔数不符或不足 4 字节 → 抛 [invalidHeaderMessage]，且**不向 output 写任何字节**、
     * 不继续读取后续数据；超过 [maxBytes] → 抛 [sizeLimitMessage]，且**不写出越界块**。
     */
    fun copyZipStreamBounded(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long,
        sizeLimitMessage: String,
        invalidHeaderMessage: String = "所选文件不是有效的 ZIP 压缩包",
    ) {
        require(maxBytes >= 4L) { "maxBytes 至少为 4" }
        val header = ByteArray(4)
        var filled = 0
        while (filled < 4) {
            val n = input.read(header, filled, 4 - filled)
            if (n < 0) break
            filled += n
        }
        if (filled < 4) throw IllegalArgumentException(invalidHeaderMessage)
        if (header[0] != 0x50.toByte() || header[1] != 0x4B.toByte() ||
            header[2] != 0x03.toByte() || header[3] != 0x04.toByte()
        ) {
            throw IllegalArgumentException(otherArchive(header) ?: invalidHeaderMessage)
        }
        output.write(header, 0, 4)
        var copied = 4L
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n == 0) continue
            // 用减法判定，避免 copied + n 溢出；越界时先抛再写，保证不写出越界字节。
            require(n.toLong() <= maxBytes - copied) { sizeLimitMessage }
            output.write(buffer, 0, n)
            copied += n
        }
    }

    /** 网上的模型包常见 RAR 和 7z（文件名还常常写着 .zip）：说清楚是什么、怎么办。 */
    private fun otherArchive(header: ByteArray): String? = when {
        header.contentEquals("Rar!".toByteArray(Charsets.US_ASCII)) -> "这是 RAR 压缩包，请先解开，再选里面的 .pth，或重新压成 ZIP"
        header.contentEquals(byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte())) -> "这是 7z 压缩包，请先解开，再选里面的 .pth，或重新压成 ZIP"
        else -> null
    }

    /** 有上限地读入字节：超过上限立即抛 IllegalArgumentException。 */
    fun readBounded(input: InputStream, maxBytes: Int, message: String): ByteArray {
        require(maxBytes > 0) { "maxBytes 必须为正" }
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 8 * 1024))
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            require(total <= maxBytes) { message }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** 读取至多 maxBytes 字节后停止（不抛异常，用于诊断取头部）。 */
    fun readUpTo(input: InputStream, maxBytes: Int): ByteArray {
        require(maxBytes > 0) { "maxBytes 必须为正" }
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 8 * 1024))
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }
}
