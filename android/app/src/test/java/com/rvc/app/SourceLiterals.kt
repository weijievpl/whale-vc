/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File

/**
 * 从 Kotlin 源码里取字符串，给文案守卫用（T-138）：跳过注释；`$name`、`${…}` 换成「某」，
 * 里面的代码放进 [Literal.code]，嵌在里面的字符串另算一条。
 */
internal object SourceLiterals {
    /** [before] 是字符串前面不超过 200 个字的源码，空白压成一个空格，用来看它交给了谁。 */
    class Literal(val line: Int, val before: String, val text: String, val code: List<String>)

    private val CHINESE = Regex("[\\u4e00-\\u9fff]")
    private const val MAIN = "src/main/java/com/rvc/app"

    /** 主源码里的全部文件：相对路径 → 源码。 */
    fun mainFiles(): Map<String, String> = File(MAIN).walkTopDown().filter { it.extension == "kt" }
        .associate { it.relativeTo(File(MAIN)).invariantSeparatorsPath to it.readText().replace("\r\n", "\n") }

    /** 带中文的字符串（只有变量的不算）。 */
    fun chinese(source: String): List<Literal> = of(source).filter { CHINESE.containsMatchIn(it.text.replace("某", "")) }

    fun of(source: String, firstLine: Int = 1): List<Literal> {
        val found = ArrayList<Literal>()
        var line = firstLine
        var counted = 0
        var i = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> i = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                source.startsWith("/*", i) -> i = afterComment(source, i)
                source[i] == '\'' -> i = afterChar(source, i)
                source[i] == '"' -> {
                    line += source.substring(counted, i).count { it == '\n' }
                    counted = i
                    val code = ArrayList<String>()
                    val text = StringBuilder()
                    val end = read(source, i, text, code)
                    found += Literal(line, source.substring(maxOf(0, i - 200), i).replace(Regex("\\s+"), " "), text.toString(), code)
                    code.forEach { found += of(it, line) }
                    i = end
                }
                else -> i++
            }
        }
        return found
    }

    /** 从引号读到字符串结束，返回后面那个位置。 */
    private fun read(s: String, from: Int, text: StringBuilder, code: MutableList<String>): Int {
        val raw = s.startsWith("\"\"\"", from)
        val close = if (raw) "\"\"\"" else "\""
        var i = from + close.length
        while (i < s.length && !s.startsWith(close, i)) {
            when {
                !raw && s[i] == '\\' -> {
                    text.append(if (s.getOrNull(i + 1) == 'n') ' ' else s.getOrNull(i + 1) ?: ' ')
                    i += 2
                }
                s.startsWith("\${", i) -> {
                    val end = endOfTemplate(s, i + 2)
                    code += s.substring(i + 2, end)
                    text.append('某')
                    i = end + 1
                }
                s[i] == '$' && (s.getOrNull(i + 1)?.isLetter() == true || s.getOrNull(i + 1) == '_') -> {
                    var end = i + 1
                    while (end < s.length && (s[end].isLetterOrDigit() || s[end] == '_')) end++
                    code += s.substring(i + 1, end)
                    text.append('某')
                    i = end
                }
                else -> text.append(s[i++])
            }
        }
        return minOf(s.length, i + close.length)
    }

    private fun endOfTemplate(s: String, from: Int): Int {
        var depth = 1
        var i = from
        while (i < s.length) {
            when (s[i]) {
                '"' -> { i = read(s, i, StringBuilder(), ArrayList()); continue }
                '\'' -> { i = afterChar(s, i); continue }
                '{' -> depth++
                '}' -> if (--depth == 0) return i
            }
            i++
        }
        return s.length
    }

    private fun afterChar(s: String, from: Int): Int {
        val end = s.indexOf('\'', if (s.getOrNull(from + 1) == '\\') from + 3 else from + 2)
        return if (end in from..from + 8) end + 1 else from + 1
    }

    /** Kotlin 的块注释可以套着写。 */
    private fun afterComment(s: String, from: Int): Int {
        var depth = 1
        var i = from + 2
        while (i < s.length && depth > 0) {
            when {
                s.startsWith("/*", i) -> { depth++; i += 2 }
                s.startsWith("*/", i) -> { depth--; i += 2 }
                else -> i++
            }
        }
        return i
    }
}
