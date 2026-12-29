/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 下拉里的一行。点一下就按 [words] 搜；点右边的箭头只把它填进框里。
 * [mark] 是标题里要加粗的那几个字；[why] 说是怎么猜到的；[target] 是它指的那一样，搜的时候就认定是它。
 */
internal data class Suggestion(
    val kind: Kind,
    val title: String,
    val words: String,
    val note: String? = null,
    val why: String? = null,
    val mark: IntRange? = null,
    val target: SearchTarget? = null,
) {
    enum class Kind { PERSON, TITLE, VOICE, HISTORY, RAW }

    val key: String get() = "$kind:${target?.work.orEmpty()}:$title"
}

/** 打字时的下拉（纯 JVM，只查手机里的词表，一次网也不上）。最多六行，同一类最多三行，搜过的最多两行。 */
internal object SearchSuggest {
    const val MOST = 6
    private const val PER_KIND = 3
    private const val FROM_HISTORY = 2

    fun rows(intent: SearchIntent, names: SearchNames, history: List<SearchHistory.Entry>): List<Suggestion> {
        if (intent.text.isBlank() || intent.real || intent.tooLong) return emptyList()
        val works = intent.wishes.filter { it.field == WishField.WORK }.map { it.value }.toSet()
        val found = LinkedHashMap<String, Suggestion>()
        var guessed = false
        // 错字表里的最有把握；只看没认出来的那几个字沾着的。
        for (slip in names.slips(intent.text)) if (intent.left.any { it.from < slip.to && slip.from < it.to }) {
            val row = row(intent, Part(intent.text.substring(slip.from, slip.to), slip.from, slip.to, null), SearchHit(slip.target, Reach.TYPO)) ?: continue
            guessed = true
            found.putIfAbsent(row.key, row)
        }
        // 后打的那一段最可能是还没打完的，先补它。
        for (part in parts(intent)) for (hit in names.find(part.said, works)) {
            val row = row(intent, part, hit) ?: continue
            if (hit.reach.guessed && hit.reach != Reach.PREFIX) guessed = true
            found.putIfAbsent(row.key, row)
        }
        val past = history.asSequence().filter { it.words != intent.text.trim() && matches(it.words, intent.text) }.take(FROM_HISTORY)
            .map { Suggestion(Suggestion.Kind.HISTORY, it.words, it.words, note = "搜过", mark = markOf(it.words, intent.text.trim())) }.toList()
        // 猜的和人打的不是一个字：留一行给原话。
        val raw = if (guessed && intent.left.isNotEmpty()) listOf(Suggestion(Suggestion.Kind.RAW, intent.text.trim(), intent.text, note = "按原词搜索")) else emptyList()
        val room = MOST - raw.size
        val limited = found.values.groupBy { it.kind }.flatMap { (_, list) -> list.take(PER_KIND) }.toSet()
        val near = found.values.filter { it in limited }
        return (near.take(maxOf(room - past.size, 0)) + past + near.drop(maxOf(room - past.size, 0))).take(room) + raw
    }

    private class Part(val said: String, val from: Int, val to: Int, val exact: Wish?)

    private fun parts(intent: SearchIntent): List<Part> {
        val text = intent.text
        val left = intent.left.sortedByDescending { it.from }.flatMap { part ->
            // 「要乐」可能是「要乐奈」打到一半：前面那个字也带上再查一遍。
            val wider = if (!part.latin && part.from > 0 && text[part.from - 1].isLetter() && !SearchNames.isLatin(text[part.from - 1].lowercaseChar())) {
                listOf(Part(text.substring(part.from - 1, part.to), part.from - 1, part.to, null))
            } else emptyList()
            listOf(Part(part.text, part.from, part.to, null)) + wider
        }
        // 已经认出来的角色和作品也列出来：同名的能挑是哪一部的。
        val known = intent.wishes.filter { it.from >= 0 && it.stance == Stance.WANT && (it.field == WishField.CHARACTER || it.field == WishField.WORK) }
            .sortedByDescending { it.from }.map { Part(it.said, it.from, it.to, it) }
        return left + known
    }

    private fun row(intent: SearchIntent, part: Part, hit: SearchHit): Suggestion? {
        val target = hit.target
        // 认出来的那个，只补同名的、开头一样的，不拿它去猜错字。
        if (part.exact != null && (hit.reach == Reach.NEAR || hit.reach == Reach.INITIALS || hit.reach == Reach.SOUND)) return null
        val kind = when (target.field) {
            WishField.CHARACTER -> Suggestion.Kind.PERSON
            WishField.WORK -> Suggestion.Kind.TITLE
            else -> Suggestion.Kind.VOICE
        }
        return Suggestion(
            kind, target.value, words = put(intent.text, part.from, part.to, target.value),
            note = target.work ?: target.field.label, why = hit.reach.why, mark = markOf(target.value, part.said), target = target,
        )
    }

    /** 把原话里那一段换掉，和前后的字隔开。 */
    fun put(text: String, from: Int, to: Int, value: String): String {
        val before = text.substring(0, from)
        val after = text.substring(to)
        return buildString {
            append(before)
            if (before.isNotEmpty() && before.last().isLetterOrDigit()) append(' ')
            append(value)
            if (after.isNotEmpty() && after.first().isLetterOrDigit()) append(' ')
            append(after)
        }
    }

    private fun matches(words: String, typed: String): Boolean {
        val key = SearchWords.key(typed)
        return key.isNotEmpty() && key in SearchWords.key(words)
    }

    private fun markOf(title: String, said: String): IntRange? {
        val word = said.trim()
        val at = if (word.isEmpty()) -1 else title.indexOf(word, ignoreCase = true)
        return if (at < 0) null else at until at + word.length
    }
}
