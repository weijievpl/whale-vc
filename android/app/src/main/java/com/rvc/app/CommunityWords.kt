/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.Locale

/**
 * 搜索词的中英对照（纯 JVM，全在本地，不联网翻译）。
 *
 * 魔搭上起名有中有英，HuggingFace 上几乎都是英文：打「原神」去问 HuggingFace 一个也没有，得换成 genshin。
 * 同一份对照反过来用，就能从英文仓库名里认出「女声」「日语」，写成卡片上的小标签。
 * 收的只有声音类别、语言和作品名；不收真人、角色、作者和仓库。
 */
internal object CommunityWords {
    /** 一个说法。[label] 是卡片上的字；[zh]、[en] 是拿去搜的写法，最常用的在前；[also] 是另外认得的英文写法。 */
    class Term(
        val label: String,
        val zh: List<String>,
        val en: List<String>,
        val also: List<String> = emptyList(),
        /** 作品名：和别的词一起打的时候，也单独搜一次它。 */
        val title: Boolean = false,
        /** 写成小标签有没有用。「角色」「音乐」这种说了等于没说。 */
        val tag: Boolean = true,
    )

    private fun voice(zh: String, en: String, also: String = "", tag: Boolean = true) =
        zh.split(' ').let { Term(it.first(), it, en.split(','), also.split(',').filter(String::isNotEmpty), tag = tag) }

    private fun work(zh: String, en: String) = zh.split(' ').let { Term(it.first(), it, en.split(','), title = true) }

    /** 排在前面的先当标签。 */
    val TERMS: List<Term> = listOf(
        voice("女声 女生 女音 少女 御姐", "female,girl", also = "girl,woman,lady,princess,waifu"),
        voice("男声 男生 男音 大叔 少年", "male,boy", also = "boy,man,guy"),
        voice("童声 小孩 正太 萝莉", "child,kid"),
        work("原神", "genshin"),
        work("星穹铁道 崩铁 星铁", "star rail,honkai"),
        work("崩坏 崩坏3 崩坏三", "honkai"),
        work("绝区零", "zenless"),
        work("鸣潮", "wuthering"),
        work("明日方舟", "arknights"),
        work("蔚蓝档案 碧蓝档案", "blue archive"),
        work("碧蓝航线", "azur lane"),
        work("赛马娘", "uma musume"),
        work("我的世界", "minecraft"),
        work("宝可梦 精灵宝可梦 口袋妖怪", "pokemon"),
        work("索尼克", "sonic"),
        work("马里奥", "mario"),
        work("塞尔达", "zelda"),
        work("英雄联盟", "league of legends"),
        work("无畏契约 瓦罗兰特", "valorant"),
        work("守望先锋", "overwatch"),
        work("玩具熊", "fnaf"),
        work("东方project", "touhou"),
        voice("动漫 二次元 动画 番剧", "anime,vtuber", also = "manga"),
        voice("虚拟主播", "vtuber,hololive", also = "hololive"),
        voice("卡通", "cartoon"),
        voice("唱歌 歌声 翻唱 演唱", "sing,song,vocal", also = "singing,singer,song,songs,vocal"),
        voice("歌手", "singer", tag = false),
        voice("旁白 解说 播音", "narrator,announcer", also = "announcer"),
        voice("机器人 机械音", "robot"),
        voice("怪物", "monster"),
        voice("日语 日文 日配", "japanese", also = "ja,jp,jpn"),
        voice("中文 国语 普通话 中配", "chinese", also = "zh,cn,mandarin"),
        voice("英语 英文 英配", "english", also = "en,eng"),
        voice("韩语 韩文", "korean", also = "ko,kr"),
        voice("粤语 广东话", "cantonese"),
        voice("游戏", "game,character", tag = false),
        voice("角色 人物", "character", tag = false),
        voice("音乐", "music", tag = false),
    )

    /** 打的字里认出来的一段。[said] 是原来的写法。 */
    private class Part(val term: Term?, val said: String, val chinese: Boolean)

    private val WORD = Regex("[a-z0-9]+(?:[._'-][a-z0-9]+)*")

    /**
     * 打的这几个字，向 [source] 该问哪几句。全是认得的词（中间夹着英文名字也行）时换成两种写法各问一遍；
     * 里面有不认得的中文，就返回 null，原样去搜。
     */
    fun phrases(words: String, source: CommunitySource): List<String>? {
        val parts = read(words) ?: return null
        val terms = parts.mapNotNull { it.term }
        if (terms.isEmpty()) return null
        fun chinese() = "RVC " + parts.joinToString(" ") { part -> if (part.term == null || part.chinese) part.said else part.term.zh.first() }
        val english = if (parts.size == 1) listOfNotNull(parts.single().said.takeIf { !parts.single().chinese }) + terms.single().en
        else listOf(parts.joinToString(" ") { it.term?.en?.first() ?: it.said }) + terms.filter { it.title }.map { it.en.first() }
        return when (source) {
            CommunitySource.MODELSCOPE -> listOf(chinese()) + english.map { "rvc $it" }
            CommunitySource.HUGGINGFACE -> english.map { "rvc $it" }
        }.distinct().take(MAX_PHRASES)
    }

    private const val MAX_PHRASES = 4

    /** 逐段认；认不出的英文单词原样留着，认不出的中文返回 null。 */
    private fun read(words: String): List<Part>? {
        val text = words.trim().lowercase(Locale.ROOT)
        val parts = ArrayList<Part>()
        var at = 0
        while (at < text.length) {
            val here = text[at]
            if (!here.isLetterOrDigit()) {
                at++
                continue
            }
            val hit = longest(text, at) ?: return null
            if (hit.said != "rvc") parts += hit
            at += hit.said.length
        }
        return parts
    }

    private val KNOWN = TERMS.flatMap { term ->
        term.zh.map { Part(term, it, chinese = true) } + (term.en + term.also).distinct().map { Part(term, it, chinese = false) }
    }

    /** 从 [at] 开始认得的最长一段；英文要整个单词对上。 */
    private fun longest(text: String, at: Int): Part? = KNOWN
        .filter { text.startsWith(it.said, at) && (it.chinese || at + it.said.length == text.length || !isWord(text[at + it.said.length])) }
        .maxByOrNull { it.said.length }
        ?: WORD.matchAt(text, at)?.let { Part(null, it.value, chinese = false) }

    private fun isWord(char: Char) = char in 'a'..'z' || char in '0'..'9'

    private val HUMP = Regex("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|(?<=[A-Za-z]{3})(?=[0-9])")
    private val OUTSIDE = Regex("[^A-Za-z0-9]+")

    /**
     * 从仓库名、中文名和作者打的标签里认出来的类别，按 [TERMS] 的先后。
     * 英文要整个单词对上：female 里的 male、Mangle 里的 man 都不算。
     */
    fun labels(card: ModelScopeCatalog.ModelCard): List<String> {
        val title = "${card.name} ${card.displayName.orEmpty()}"
        val chinese = title.lowercase(Locale.ROOT)
        val english = " " + "$title ${card.tags.joinToString(" ")}".replace(HUMP, " ").replace(OUTSIDE, " ").lowercase(Locale.ROOT) + " "
        return TERMS.filter { term -> term.tag && (term.zh.any { it in chinese } || (term.also + term.en.first()).any { " $it " in english }) }.map { it.label }
    }
}
