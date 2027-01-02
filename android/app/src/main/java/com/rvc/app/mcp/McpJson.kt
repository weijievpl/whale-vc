/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.StrictJson

/** 一问一答用的 JSON（纯 JVM）。读只认标准写法；写出来的字段照放进去的次序排，同一份东西每次都一样。 */
internal object McpJson {
    /** 读不懂、后面还跟着别的东西，都抛 [StrictJson.Broken]。 */
    fun read(text: String): Any? {
        val json = StrictJson(text)
        val value = json.read()
        if (text.substring(json.end).any { it != ' ' && it != '\t' && it != '\n' && it != '\r' }) throw StrictJson.Broken(json.end)
        return value
    }

    fun write(value: Any?): String = StringBuilder().also { put(it, value) }.toString()

    private fun put(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is Boolean -> out.append(value)
            is Float -> number(out, value.toString().toDouble())
            is Double -> number(out, value)
            is Number -> out.append(value)
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((name, each) in value) {
                    if (!first) out.append(',')
                    first = false
                    text(out, name.toString())
                    out.append(':')
                    put(out, each)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                value.forEachIndexed { i, each ->
                    if (i > 0) out.append(',')
                    put(out, each)
                }
                out.append(']')
            }
            else -> text(out, value.toString())
        }
    }

    /** JSON 里没有「不是数」和无穷大，写成 null。整数不拖一个 .0。 */
    private fun number(out: StringBuilder, value: Double) {
        when {
            !value.isFinite() -> out.append("null")
            value == Math.rint(value) && kotlin.math.abs(value) < 1e15 -> out.append(value.toLong())
            else -> out.append(value)
        }
    }

    private fun text(out: StringBuilder, value: String) {
        out.append('"')
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c.isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate() -> out.append(c).append(value[++i])
                // 落单的半个字转成 UTF-8 会变成问号，写成转义才不丢。
                c < ' ' || c.isSurrogate() -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else -> out.append(c)
            }
            i++
        }
        out.append('"')
    }
}
