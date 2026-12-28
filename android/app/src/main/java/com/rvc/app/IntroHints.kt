/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 外文简介里常见的几句声明，用中文提一句（纯 JVM，全在本地：不联网，也不跳去别的应用）。
 *
 * 不是翻译：只认得准的几种固定说法，认不出的一个字不说，原文就在上面。
 */
internal object IntroHints {
    private class Hint(val says: String, pattern: String, unless: String? = null) {
        private val hit = Regex(pattern, RegexOption.IGNORE_CASE)
        private val not = unless?.let { Regex(it, RegexOption.IGNORE_CASE) }
        fun fits(text: String): Boolean = hit.containsMatchIn(text) && not?.containsMatchIn(text) != true
    }

    /** 「不要……」，中间只准夹这些词：`no limit for commercial use` 说的是反话。 */
    private const val NEVER = "\\b(?:do(?:n['’]?t| not)|never|cannot|can['’]?t|not|no)\\s+(?:(?:allowed|be|used?|using|it|this|the|my|these|models?|voices?|for|any|in|to|with|on|or|and|harass|scam|deceive)\\s+){0,8}?"

    /** 最要紧的在前：能不能用、怎么用，然后才是它是什么。 */
    private val HINTS = listOf(
        Hint("不可商用", "non[- ]?commercial|${NEVER}commercial|cc[- ]by[- ]nc|商用(?:利用|使用)?(?:は|を)?(?:禁止|不可|できません)"),
        Hint("只供个人或研究使用", "(?:personal|private|research|educational)(?:\\s+(?:and|or)\\s+\\w+)?\\s+(?:use|purposes?)\\s+only|only\\s+for\\s+(?:personal|private|research|educational)|for\\s+research\\s+purposes?"),
        Hint("不要冒充本人", "$NEVER(?:impersonat|deceiv|mislead|scam|defraud|pretend)|なりすまし"),
        Hint("不要转载", "$NEVER(?:re-?upload|re-?post|re-?distribut)|無断転載"),
        Hint("不要用在成人内容上", "${NEVER}(?:nsfw|porn|sexual|adult content)"),
        Hint("用的时候注明作者", "(?:give|please|must|need|with|add|proper)\\s+(?:\\w+\\s+){0,2}?credits?\\b|credit\\s+(?:me|us|the author|is required|required)|attribution required|クレジット(?:表記|を)", unless = "(?:no|without|not need(?:ed)?(?: to)?)\\s+(?:give\\s+)?credits?|credits?\\s+(?:is\\s+)?(?:not|optional)"),
        Hint("需要解压密码", "(?:zip|archive|unzip|extract\\w*|rar)\\s+password|password\\s*(?::|is\\b)"),
        Hint("从别处搬来的，不是作者本人传的", "\\bmirror(?:ed)?\\s+(?:of|from|repo)|not my (?:model|own|work)|re-?upload(?:ed)?\\s+(?:of|from)|originally\\s+(?:made|created|trained|uploaded|posted)\\s+by|all credits? (?:go|goes|to)"),
        Hint("还没做完", "work in progress|\\bwip\\b|not finished|unfinished|still training"),
    )

    private const val MOST = 3

    /** 里面认出来的几句，最多三句。 */
    fun of(text: String): List<String> = HINTS.filter { it.fits(text) }.map { it.says }.take(MOST)

    /** 简介下面那一行；简介本来就是中文，或者一句都没认出来时为 null。 */
    fun line(card: ModelScopeCatalog.ModelCard): String? {
        if (!CommunityCardText.foreign(card)) return null
        val said = of(card.description.orEmpty().replace(Regex("\\s+"), " "))
        return if (said.isEmpty()) null else "简介里提到：${said.joinToString("、")}。以原文为准。"
    }
}
