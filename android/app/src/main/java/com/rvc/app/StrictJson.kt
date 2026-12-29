/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 从别人的网页里摘一段 JSON 出来读（纯 JVM）。只认标准写法：单引号、不带引号的名字、注释、多出来的逗号都算读不懂，
 * 不像 `org.json` 那样替对方圆过去。[end] 是读到了哪里，后面跟着什么由调用方看。
 *
 * 读出来的是 [List]、[Map]、[String]、[Long]（写着小数点或指数的是 [Double]）、[Boolean] 和 null。
 */
internal class StrictJson(private val text: String, start: Int = 0, private val limit: Int = text.length) {
    class Broken(at: Int) : IllegalArgumentException("第 $at 个字读不懂")

    var end = start
        private set

    fun read(depth: Int = 0): Any? {
        if (depth > DEEPEST) bad()
        blank()
        return when (val c = peek()) {
            '[' -> list(depth)
            '{' -> table(depth)
            '"' -> string()
            't' -> word("true", true)
            'f' -> word("false", false)
            'n' -> word("null", null)
            else -> if (c == '-' || c in '0'..'9') number() else bad()
        }
    }

    private fun list(depth: Int): List<Any?> {
        end++
        val out = ArrayList<Any?>()
        blank()
        if (skip(']')) return out
        while (true) {
            out += read(depth + 1)
            blank()
            if (skip(']')) return out
            if (!skip(',')) bad()
        }
    }

    private fun table(depth: Int): Map<String, Any?> {
        end++
        val out = LinkedHashMap<String, Any?>()
        blank()
        if (skip('}')) return out
        while (true) {
            blank()
            if (peek() != '"') bad()
            val name = string()
            blank()
            if (!skip(':')) bad()
            out[name] = read(depth + 1)
            blank()
            if (skip('}')) return out
            if (!skip(',')) bad()
        }
    }

    private fun string(): String {
        end++
        val out = StringBuilder()
        while (true) {
            val c = next()
            when {
                c == '"' -> return out.toString()
                c < ' ' -> bad()
                c != '\\' -> out.append(c)
                else -> when (val kind = next()) {
                    '"', '\\', '/' -> out.append(kind)
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000c')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'u' -> {
                        val hex = String(CharArray(4) { next() })
                        out.append((if (hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) hex.toInt(16) else bad()).toChar())
                    }
                    else -> bad()
                }
            }
        }
    }

    private fun number(): Any {
        val from = end
        if (peek() == '-') end++
        if (!skip('0')) digits()
        var whole = true
        if (peek() == '.') {
            whole = false
            end++
            digits()
        }
        if (peek() == 'e' || peek() == 'E') {
            whole = false
            end++
            if (peek() == '+' || peek() == '-') end++
            digits()
        }
        val said = text.substring(from, end)
        return if (whole) said.toLongOrNull() ?: said.toDouble() else said.toDouble()
    }

    private fun digits() {
        val from = end
        while (peek() in '0'..'9') end++
        if (end == from) bad()
    }

    private fun <T> word(word: String, means: T): T {
        if (end + word.length > limit || !text.startsWith(word, end)) bad()
        end += word.length
        return means
    }

    private fun blank() {
        while (end < limit && (text[end] == ' ' || text[end] == '\n' || text[end] == '\r' || text[end] == '\t')) end++
    }

    /** 读到头了给一个哪里都不会出现的字，谁都对不上。 */
    private fun peek(): Char = if (end < limit) text[end] else '\uffff'

    private fun next(): Char = if (end < limit) text[end++] else bad()

    private fun skip(c: Char): Boolean = (peek() == c).also { if (it) end++ }

    private fun bad(): Nothing = throw Broken(end)

    private companion object {
        const val DEEPEST = 32
    }
}
