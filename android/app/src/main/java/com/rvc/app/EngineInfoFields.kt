package com.rvc.app

/**
 * engineInfo 字符串的纯解析工具（便于 JVM 单测，不依赖 Android）。
 *
 * 背景：info() 的字段顺序是
 *   `onnx_role: mode=%s f0_backend=%s（%s） feat=%s ctx_src=%s init=...`
 * `f0_backend=…` 夹在 `mode=` 与 `feat=` 之间，因此截断 `mode` 时必须同时
 * 在 ` f0_backend=` 处停止，否则 `mode` 字段会被污染成
 * `"<mode> f0_backend=CPU（原因）"`。
 */
object EngineInfoFields {
    fun modeField(info: String): String {
        val i = info.indexOf("mode=")
        if (i < 0) return "?"
        val rest = info.substring(i + 5)
        val end = listOf(
            rest.indexOf(" feat="),
            rest.indexOf(" init="),
            rest.indexOf(" f0_backend="),
        ).filter { it > 0 }.minOrNull() ?: rest.length
        return rest.substring(0, end).trim()
    }
}
