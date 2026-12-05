package com.rvc.app

import org.json.JSONObject
import java.io.File

/** benchmark_inapp_active.json 的有界读取（纯逻辑，可单测）。 */
object BenchmarkActiveFile {
    const val MAX_BYTES = 64 * 1024

    fun read(file: File): JSONObject? {
        if (!file.isFile || file.length() > MAX_BYTES) return null
        return runCatching {
            val text = file.inputStream().use {
                BoundedStreams.readBounded(it, MAX_BYTES, "benchmark active 超过 64 KiB 限制").toString(Charsets.UTF_8)
            }
            JSONObject(text)
        }.getOrNull()
    }
}
