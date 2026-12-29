/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.Locale

/**
 * 几百上千个音色全堆在一层、没有文件夹的仓库：按作品、语种、版本三行胶囊来挑（纯 JVM，全在手机里算，不联网）。
 *
 * 分类只看已经写在每一条音色上的标签，名字里没写的归「未标注」，不猜。建好以后不再改，换了列表就建新的。
 */
internal class RepoSift private constructor(
    private val voices: List<RepoVoice>,
    /** 每条音色在每一行里算哪几类；一个文件可以写着两种语言。 */
    private val marks: List<List<Set<String>>>,
    /** 每一行有哪几类，先后已经排好。挑不出区别的那一行是空的，不摆。 */
    private val choices: List<List<String>>,
) {
    enum class Row(val label: String) { WORK("作品"), SPEECH("语种"), VERSION("版本") }

    /** 每一行点亮了哪一颗；没有的是「全部」。 */
    data class Pick(val lit: Map<Row, String> = emptyMap()) {
        /** 点一颗；点着的再点一下、点「全部」（null）都是放开。 */
        fun tap(row: Row, value: String?): Pick = Pick(if (value == null || lit[row] == value) lit - row else lit + (row to value))
    }

    /** 一颗胶囊：照另外两行和搜的词，点了它会剩几个。 */
    data class Chip(val value: String, val count: Int)

    /** 摆出来的一行。[all] 是「全部」上的数。 */
    data class Line(val row: Row, val all: Int, val chips: List<Chip>)

    /** 算好的一次结果，写着是照什么算的。 */
    class Shown(val pick: Pick, val typed: String, val voices: List<RepoVoice>, val lines: List<Line>)

    /** 什么都没点、什么都没搜的样子。 */
    val first: Shown = sift(Pick(), "")

    /** 一条能用来分类的都没有。 */
    val blank: Boolean get() = choices.all { it.isEmpty() }

    /** 几千条过一遍；[checkActive] 抛出就不算了，又改了主意时用。 */
    fun sift(pick: Pick, typed: String, checkActive: () -> Unit = {}): Shown {
        val words = RepoVoices.asked(typed)
        val rows = Row.entries
        val counts = rows.map { HashMap<String, Int>() }
        val all = IntArray(rows.size)
        val shown = ArrayList<RepoVoice>()
        for ((i, voice) in voices.withIndex()) {
            if (i % CHECK_EVERY == 0) checkActive()
            if (!voice.says(words)) continue
            val miss = rows.filter { row -> pick.lit[row].let { it != null && it !in marks[i][row.ordinal] } }
            if (miss.isEmpty()) shown += voice
            for (row in rows) if (miss.isEmpty() || miss.singleOrNull() == row) {
                all[row.ordinal]++
                for (value in marks[i][row.ordinal]) counts[row.ordinal].merge(value, 1, Int::plus)
            }
        }
        val lines = rows.filter { choices[it.ordinal].isNotEmpty() }
            .map { row -> Line(row, all[row.ordinal], choices[row.ordinal].map { Chip(it, counts[row.ordinal][it] ?: 0) }) }
        return Shown(pick, typed, shown, lines)
    }

    companion object {
        /** 能装的音色多过这么些，一条条看太累，才摆胶囊。 */
        const val MORE_THAN = 40

        /** 作品太多时先摆这么几颗。 */
        const val FEW_WORKS = 8
        const val UNMARKED = "未标注"
        private const val CHECK_EVERY = 256
        private val versions = listOf("v1", "v2")

        /**
         * [voices] 是整理好的全部音色。列表不全（[whole] 为 false）、里面还分着文件夹的，都不用这个，返回 null。
         * 大家都套在同一个文件夹里的，那一层不算分文件夹。
         */
        fun of(voices: List<RepoVoice>, whole: Boolean, flat: Boolean): RepoSift? {
            if (!whole || !flat || voices.filterNot { it.blocked || it.main.sha256.isNullOrBlank() }.distinctBy { it.key }.size <= MORE_THAN) return null
            val marks = voices.map { voice -> Row.entries.map { row -> marked(voice.title, row).ifEmpty { setOf(UNMARKED) } } }
            val choices = Row.entries.map { row ->
                val total = HashMap<String, Int>()
                for (mark in marks) for (value in mark[row.ordinal]) total.merge(value, 1, Int::plus)
                val known = if (row == Row.VERSION) versions.filter(total::containsKey)
                else (total.keys - UNMARKED).sortedWith(compareByDescending<String> { total.getValue(it) }.thenBy { it.lowercase(Locale.ROOT) })
                // 大家都一样的那一行挑不出区别。
                (known + listOfNotNull(UNMARKED.takeIf(total::containsKey))).takeIf { it.size > 1 }.orEmpty()
            }
            return RepoSift(voices, marks, choices)
        }

        private fun marked(title: VoiceTitle, row: Row): Set<String> = when (row) {
            Row.WORK -> setOfNotNull(VoiceBadgePolicy.workOf(title))
            Row.SPEECH -> title.tags.map { it.text }.filterTo(LinkedHashSet(), VoiceTitles::isSpeech)
            Row.VERSION -> title.tags.map { it.text }.filterTo(LinkedHashSet()) { it in versions }
        }
    }
}
