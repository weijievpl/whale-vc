package com.rvc.app

import java.io.InputStream
import java.io.OutputStream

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
}
