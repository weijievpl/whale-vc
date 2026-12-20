package com.rvc.app

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * 流式写 48k 单声道 16 位 PCM WAV（纯 JVM）：先写占位头，逐块追加样本，[close] 时回填 RIFF / data 长度。
 * 内存只占一个复用的字节缓冲，时长再长也不整段驻留。超出 ±1 的样本限幅，非有限值写 0。
 */
class WavPcm16Writer(private val file: File, private val sampleRate: Int = OfflineRenderPlan.OUTPUT_RATE) : Closeable {
    private val out = BufferedOutputStream(FileOutputStream(file), 64 * 1024)
    private var bytes = ByteArray(0)
    private var closed = false
    var samplesWritten = 0L
        private set

    init {
        require(sampleRate > 0)
        out.write(header(sampleRate, 0L))
    }

    fun write(src: FloatArray, offset: Int, length: Int) {
        check(!closed) { "WAV 已关闭" }
        require(offset >= 0 && length >= 0 && offset + length <= src.size)
        if (length == 0) return
        if (bytes.size < length * 2) bytes = ByteArray(length * 2)
        var j = 0
        for (i in offset until offset + length) {
            val s = toPcm16(src[i])
            bytes[j++] = (s and 0xff).toByte()
            bytes[j++] = ((s shr 8) and 0xff).toByte()
        }
        out.write(bytes, 0, j)
        samplesWritten += length
    }

    override fun close() {
        if (closed) return
        closed = true
        out.flush()
        out.close()
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0)
            raf.write(header(sampleRate, samplesWritten))
        }
    }

    companion object {
        const val HEADER_BYTES = 44

        fun toPcm16(v: Float): Int {
            if (!v.isFinite()) return 0
            val c = v.coerceIn(-1f, 1f)
            return Math.round(c * 32767f)
        }

        fun header(sampleRate: Int, samples: Long): ByteArray {
            val dataBytes = samples * 2
            require(dataBytes + 36 <= 0xFFFF_FFFFL) { "WAV 超过 4 GB" }
            val h = ByteArray(HEADER_BYTES)
            fun ascii(at: Int, s: String) { for (i in s.indices) h[at + i] = s[i].code.toByte() }
            fun le32(at: Int, v: Long) { for (i in 0 until 4) h[at + i] = ((v shr (8 * i)) and 0xff).toByte() }
            fun le16(at: Int, v: Int) { h[at] = (v and 0xff).toByte(); h[at + 1] = ((v shr 8) and 0xff).toByte() }
            ascii(0, "RIFF"); le32(4, 36 + dataBytes); ascii(8, "WAVE")
            ascii(12, "fmt "); le32(16, 16); le16(20, 1); le16(22, 1)
            le32(24, sampleRate.toLong()); le32(28, sampleRate * 2L); le16(32, 2); le16(34, 16)
            ascii(36, "data"); le32(40, dataBytes)
            return h
        }
    }
}
