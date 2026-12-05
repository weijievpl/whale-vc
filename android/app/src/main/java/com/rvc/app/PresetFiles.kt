package com.rvc.app

import org.json.JSONObject
import java.io.File

/**
 * 预设文件的读取（纯逻辑，可在 JVM 单测）：限制大小，避免异常/超大文件
 * 把内存撑爆或卡住界面。
 */
object PresetFiles {
    const val MAX_PRESET_BYTES = 64 * 1024

    fun read(file: File, onError: (String) -> Unit = {}): ModelPreset? {
        if (!file.isFile) return null
        if (file.length() > MAX_PRESET_BYTES) {
            onError("preset 超过 64 KiB 限制: ${file.name}")
            return null
        }
        return runCatching {
            val text = file.inputStream().use {
                BoundedStreams.readBounded(it, MAX_PRESET_BYTES, "preset 超过 64 KiB 限制").toString(Charsets.UTF_8)
            }
            ModelPreset.fromJson(JSONObject(text))
        }.onFailure { onError("读取预设失败 ${file.name}: ${it.message}") }.getOrNull()
    }
}
