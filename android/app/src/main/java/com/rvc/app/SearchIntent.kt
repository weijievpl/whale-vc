/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app


/** 对一个条件是什么态度。 */
internal enum class Stance {
    WANT,

    /** 「歌姬也可以」：有就往前放，没有也行。 */
    MAYBE,

    /** 「别太甜」：往后放，不是完全不要。 */
    LESS,
    NOT,
}

/** 条件是怎么来的。人自己挑的最大。 */
internal enum class Proof { SAID, ALIKE, PICKED }

/** 一个条件。[said] 是原话里的哪几个字，[from] 到 [to] 是它在原文里的位置；人自己挑的没有原话。 */
internal data class Wish(
    val field: WishField,
    val value: String,
    val stance: Stance = Stance.WANT,
    val proof: Proof = Proof.SAID,
    val said: String = value,
    val from: Int = -1,
    val to: Int = -1,
    /** 用「或者」连着的几个是同一组。 */
    val either: Int? = null,
    /** 角色出自哪几部作品；说清楚了是哪一部的只剩一个。 */
    val works: Set<String> = emptySet(),
) {
    /** 胶囊上的字。 */
    val label: String
        get() = when (stance) {
            Stance.WANT -> value
            Stance.MAYBE -> "$value 也行"
            Stance.LESS -> "少一点$value"
            Stance.NOT -> "不要$value"
        }

    val drop: Drop get() = Drop(this.field, value, said)

    /** 删掉的是哪一个：同一样东西、同样的说法。那几个字改了，才会重新冒出来。 */
    data class Drop(val field: WishField, val value: String, val said: String)
}

/** 没认出来的一段原话。[latin] 是英文的，点搜索时会原样带上；中文的只留在手机里，除非人点「按原词搜索」。 */
internal data class Leftover(val text: String, val from: Int, val to: Int, val latin: Boolean)

/** 人动过手的地方。原话怎么改，这些都压着自动认出来的。 */
internal data class WishEdits(
    val dropped: Set<Wish.Drop> = emptySet(),
    /** 人自己挑的：用途、男女、声线各一个，风格可以几个。 */
    val picked: List<Wish> = emptyList(),
    /** 同名的角色，人点了是哪一部作品里的。 */
    val from: Map<String, String> = emptyMap(),
) {
    val none: Boolean get() = dropped.isEmpty() && picked.isEmpty()

    /** 那几个字已经不在话里了，删过的记录跟着作废：再打出来，还会认。 */
    fun kept(heard: List<Wish>): WishEdits {
        val still = heard.mapTo(HashSet()) { it.drop }
        return if (still.containsAll(dropped)) this else copy(dropped = dropped.filterTo(LinkedHashSet()) { it in still })
    }

    /** 点了一部作品来的，那几个字不在框里了就跟着作废，不带到下一次搜索里。 */
    fun fitting(text: String): WishEdits =
        if (picked.none { it.field == WishField.WORK && it.value !in text }) this else copy(picked = picked.filterNot { it.field == WishField.WORK && it.value !in text })

    /** 去掉一个条件。 */
    fun without(wish: Wish): WishEdits =
        copy(picked = picked.filterNot { it.field == wish.field && it.value == wish.value }, dropped = if (wish.proof == Proof.PICKED) dropped else dropped + wish.drop)

    /** 说了两个对不上的，留下 [value]。 */
    fun settling(field: WishField, value: String, heard: List<Wish>): WishEdits =
        copy(dropped = dropped + heard.filter { it.field == field && it.stance == Stance.WANT && it.value != value }.map { it.drop })

    /**
     * 在筛选里点了 [value]：没有就加上，有就拿掉。用途、音域、男女、声线各留一个，风格可以几个。
     * [now] 是眼前的条件。
     */
    fun toggled(field: WishField, value: String, now: SearchIntent): WishEdits {
        now.wishes.firstOrNull { it.field == field && it.value == value && it.stance == Stance.WANT }?.let { return without(it) }
        val many = field == WishField.STYLE
        val rest = if (many) picked else picked.filterNot { it.field == field }
        // 换掉的那个，去掉自己挑的以后也不再冒出来。
        val instead = now.heard.filter { it.field == field && if (many) it.value == value else it.stance != Stance.NOT }.map { it.drop }
        return copy(picked = rest + Wish(field, value, proof = Proof.PICKED), dropped = dropped + instead)
    }
}

/** 一句话拆出来的结果。 */
internal data class SearchIntent(
    /** 原文，一个字没动。 */
    val text: String = "",
    val wishes: List<Wish> = emptyList(),
    /** 原话里认出来的全部，包括人删掉的。只用来判断那段话还在不在。 */
    val heard: List<Wish> = emptyList(),
    /** 由声线猜的男声还是女声。只排先后，不当成人说过的话，也不替人筛。 */
    val guessedGender: String? = null,
    /** 说了两个对不上的，等人挑一个；挑之前两个都不算。 */
    val clash: Map<WishField, List<String>> = emptyMap(),
    val left: List<Leftover> = emptyList(),
    /** 说到了真人的名字：不找、不换写法、不发出去。 */
    val real: Boolean = false,
    val tooLong: Boolean = false,
    /** 风格说得太多，多出来的几个。 */
    val over: List<String> = emptyList(),
) {
    /** 要的（不算「也行」「少一点」和「不要」）。 */
    fun wanted(field: WishField): List<String> = wishes.filter { it.field == field && it.stance == Stance.WANT }.map { it.value }

    fun refused(field: WishField): List<String> = wishes.filter { it.field == field && it.stance == Stance.NOT }.map { it.value }

    val gender: String? get() = wanted(WishField.GENDER).singleOrNull() ?: guessedGender

    /** 一样都没认出来。 */
    val plain: Boolean get() = wishes.isEmpty() && clash.isEmpty()

    /** 认出来过，都被人删掉了，也没有别的字：没有东西可搜。 */
    val emptied: Boolean get() = plain && heard.isNotEmpty() && left.isEmpty()

    /** 只用认得的词重写一遍，再读一次还是同样的条件。历史里记的就是它。 */
    val words: String
        get() = buildList {
            var group: Int? = null
            for (wish in wishes) {
                val said = when (wish.stance) {
                    Stance.WANT -> wish.value
                    Stance.MAYBE -> "${wish.value}也可以"
                    Stance.LESS -> "别太${wish.value}"
                    Stance.NOT -> "不要${wish.value}"
                }
                add(if (wish.either != null && wish.either == group) "或者 $said" else said)
                if (wish.field == WishField.CHARACTER && wish.works.size == 1 && SearchNames.shared.people(wish.value).size > 1 && wish.works.first() !in wanted(WishField.WORK)) add(wish.works.first())
                group = wish.either
            }
        }.joinToString(" ")
}

/**
 * 把一句口语拆成条件（纯 JVM，不联网，同一句话每次拆出来都一样）。
 *
 * 先把整句切开：认得的词尽量占长的，认不出的单独留着，不会因为一个生词就整句作废。再从左到右看语气：
 * 「不要」「别」管同一句里的下一个条件，碰到逗号或转折就停；「别太」是少一点，不是不要；「改成」以后面的为准。
 */
internal class SearchReader(
    people: List<CharacterNames.Person> = CharacterNames.people,
    nicknames: Map<String, String> = CommunityWords.nicknames,
    private val real: RealNames = CharacterNames,
) {
    private enum class Kind { WISH, PERSON, TITLE, FILL, NOT, LESS, OR, AND, INSTEAD, ALSO, BREAK, REAL, RAW }

    private class Lex(val said: String, val kind: Kind, val word: WishWord? = null, val name: String = "", val works: Set<String> = emptySet())

    private class Token(val lex: Lex?, val kind: Kind, val from: Int, val to: Int)

    /** 中文的按头一个字分好，长的在前；英文的只留字母和数字，几个词拼起来查。 */
    private val chinese: Map<Char, List<Lex>>
    private val latin: Map<String, List<Lex>>

    init {
        val all = ArrayList<Lex>()
        for (word in SearchWords.ALL) for (said in word.chinese + word.english) all += Lex(said, Kind.WISH, word)
        for ((kind, list) in listOf(
            Kind.NOT to SearchWords.NOT, Kind.LESS to SearchWords.LESS, Kind.OR to SearchWords.OR, Kind.AND to SearchWords.AND,
            Kind.INSTEAD to SearchWords.INSTEAD, Kind.ALSO to SearchWords.ALSO_FINE, Kind.BREAK to SearchWords.BUT, Kind.FILL to SearchWords.FILLERS + SearchWords.NOISE,
        )) for (said in list) all += Lex(said, kind)
        val works = HashMap<String, MutableSet<String>>()
        for (person in people) for (said in listOf(person.name, person.name.replace("·", "")) + person.spellings) works.getOrPut(SearchWords.key(said) + '=' + person.name) { LinkedHashSet() } += person.work
        fun person(said: String, name: String) = Lex(said, Kind.PERSON, name = name, works = works.getValue(SearchWords.key(name) + '=' + name))
        for (person in people) for (said in (listOf(person.name, person.name.replace("·", "")) + person.spellings).distinct()) {
            all += Lex(said, Kind.PERSON, name = person.name, works = works.getValue(SearchWords.key(said) + '=' + person.name))
        }
        for ((nick, name) in nicknames) all += person(nick, name)
        for (title in CharacterNames.titles) for (said in (listOf(title.label) + CommunityWords.alsoCalled(title.label) + title.names).distinct()) all += Lex(said, Kind.TITLE, name = title.label)
        val (english, others) = all.map { Lex(SearchWords.flat(it.said), it.kind, it.word, it.name, it.works) }.partition { lex -> SearchWords.key(lex.said).all(SearchNames::isLatin) }
        chinese = others.groupBy { it.said.first() }.mapValues { (_, list) -> list.distinctBy { it.said }.sortedByDescending { it.said.length } }
        latin = english.groupBy { SearchWords.key(it.said) }.mapValues { (_, list) -> if (list.first().kind == Kind.PERSON) list.filter { it.kind == Kind.PERSON }.distinctBy { it.name } else list.take(1) }
    }

    fun read(raw: String, edits: WishEdits = WishEdits()): SearchIntent {
        if (raw.codePointCount(0, raw.length) > LONGEST) return SearchIntent(text = raw, tooLong = true)
        // 换成平常的写法，记着每个字原来在哪。
        val plain = StringBuilder(raw.length)
        val origin = ArrayList<Int>(raw.length + 1)
        var at = 0
        while (at < raw.length) {
            val code = raw.codePointAt(at)
            val size = Character.charCount(code)
            for (char in SearchWords.flat(raw.substring(at, at + size))) {
                plain.append(char)
                origin += at
            }
            at += size
        }
        origin += raw.length
        val text = plain.toString()
        val alone = SearchWords.key(text)
        // 「太阳」「企业」这种平常的词，也正好是角色名：提到了作品，或者整句只有它，才当成角色。
        val chosen = edits.from.values.toSet()
        var tokens = cut(text, alone, chosen)
        val works = tokens.mapNotNull { token -> token.lex?.takeIf { token.kind == Kind.TITLE }?.name }.toSet()
        if (works.isNotEmpty()) tokens = cut(text, alone, works + chosen)
        return understand(raw, text, origin, tokens, works, edits)
    }

    private fun usable(lex: Lex, alone: String, works: Set<String>): Boolean {
        if (lex.kind != Kind.PERSON) return true
        val key = SearchWords.key(lex.said)
        val common = lex.said in COMMON || (key.all(SearchNames::isLatin) && key in CharacterNames.doubtful)
        return !common || key == alone || lex.works.any { it in works }
    }

    /** 这个英文写法说的是什么。好几个角色都这么写、又没说是哪部作品的，不替人选。 */
    private fun spelled(key: String, alone: String, works: Set<String>): Lex? {
        val said = latin[key].orEmpty().filter { usable(it, alone, works) }
        return said.singleOrNull() ?: said.singleOrNull { lex -> lex.works.any { it in works } }
    }

    /** 整句切开：认得的词便宜，不认得的字贵，挑总价最低的切法。这样「想要乐奈」不会被「想要」抢走一个字。 */
    private fun cut(text: String, alone: String, works: Set<String>): List<Token> {
        val price = IntArray(text.length + 1) { Int.MAX_VALUE }
        val last = arrayOfNulls<Token>(text.length + 1)
        price[0] = 0
        fun reach(from: Int, to: Int, cost: Int, lex: Lex?, kind: Kind) {
            if (price[from] + cost < price[to]) {
                price[to] = price[from] + cost
                last[to] = Token(lex, kind, from, to)
            }
        }
        for (at in text.indices) {
            if (price[at] == Int.MAX_VALUE) continue
            val char = text[at]
            for (lex in chinese[char].orEmpty()) {
                val end = at + lex.said.length
                if (!text.startsWith(lex.said, at) || !usable(lex, alone, works)) continue
                if (end < text.length && SearchNames.isLatin(text[end - 1]) && SearchNames.isLatin(text[end])) continue
                reach(at, end, if (lex.kind == Kind.FILL) FILL_COST else KNOWN_COST, lex, lex.kind)
            }
            val real = this.real.realAt(text, at)
            if (real > 0) reach(at, at + real, REAL_COST, null, Kind.REAL)
            if (SearchNames.isLatin(char)) latinAt(text, at, alone, works, ::reach) else if (!char.isLetterOrDigit()) {
                reach(at, at + 1, 0, null, if (char in STOPS) Kind.BREAK else if (char == '、') Kind.AND else Kind.FILL)
            } else reach(at, at + 1, RAW_COST, null, Kind.RAW)
        }
        val tokens = ArrayList<Token>()
        var at = text.length
        while (at > 0) {
            val token = checkNotNull(last[at])
            tokens += token
            at = token.from
        }
        tokens.reverse()
        return shy(text, tokens)
    }

    /** 英文按整个单词认，最多五个连着看：`hu tao`、`hutao`、`hu-tao` 是同一个。 */
    private fun latinAt(text: String, at: Int, alone: String, works: Set<String>, reach: (Int, Int, Int, Lex?, Kind) -> Unit) {
        var end = at
        val key = StringBuilder()
        var first = -1
        for (words in 1..WIDEST) {
            while (end < text.length && SearchNames.isLatin(text[end])) key.append(text[end++])
            if (first < 0) first = end
            val lex = spelled(key.toString(), alone, works)
            if (lex != null) reach(at, end, if (lex.kind == Kind.FILL) FILL_COST else KNOWN_COST, lex, lex.kind)
            if (real.isReal(key.toString(), alone = key.toString() == alone) && lex?.kind != Kind.PERSON) reach(at, end, REAL_COST, null, Kind.REAL)
            // 隔着空格、点或横线的才算连着。
            val gap = end
            while (end < text.length && end - gap < 2 && text[end] in JOINTS) end++
            if (end == gap || end >= text.length || !SearchNames.isLatin(text[end])) break
        }
        reach(at, first, RAW_LATIN_COST, null, Kind.RAW)
    }

    /** 只有一个字的说法，挨着不认得的字就不算：「女娲」不是女声，「别墅」不是不要。两个字的真人名字也一样。语气词要两边都不认得才算在名字里。 */
    private fun shy(text: String, tokens: List<Token>): List<Token> {
        val now = tokens.toMutableList()
        fun raw(index: Int) = now.getOrNull(index)?.let { it.kind == Kind.RAW && !SearchNames.isLatin(text[it.from]) } == true
        do {
            var changed = false
            for (i in now.indices) {
                val token = now[i]
                val size = token.to - token.from
                if (token.kind == Kind.RAW || !text[token.from].isLetterOrDigit() || SearchNames.isLatin(text[token.from])) continue
                val firm = token.kind == Kind.WISH || token.kind == Kind.NOT || token.kind == Kind.REAL
                val timid = (size == 1 && text[token.from] !in PLAIN) || (size == 2 && token.kind == Kind.REAL)
                if (timid && (if (firm) raw(i - 1) || raw(i + 1) else raw(i - 1) && raw(i + 1))) {
                    now[i] = Token(null, Kind.RAW, token.from, token.to)
                    changed = true
                }
            }
        } while (changed)
        return now
    }

    private fun understand(raw: String, text: String, origin: List<Int>, tokens: List<Token>, works: Set<String>, edits: WishEdits): SearchIntent {
        val heard = ArrayList<Wish>()
        val left = ArrayList<Leftover>()
        var mood = Stance.WANT
        var previous: Token? = null
        var linked: Kind? = null
        var groups = 0
        for (token in tokens) {
            val lex = token.lex
            when (token.kind) {
                Kind.NOT -> mood = Stance.NOT
                Kind.LESS -> mood = Stance.LESS
                Kind.BREAK -> {
                    mood = Stance.WANT
                    linked = null
                    previous = null
                }
                // 「不要甜美和可爱」：连着的那个也不要。
                Kind.AND, Kind.OR -> {
                    if (mood == Stance.WANT && previous != null) heard.lastOrNull()?.stance?.takeIf { it == Stance.NOT || it == Stance.LESS }?.let { mood = it }
                    linked = token.kind
                }
                Kind.INSTEAD -> {
                    mood = Stance.WANT
                    linked = Kind.INSTEAD
                }
                Kind.ALSO -> heard.lastOrNull()?.takeIf { it.stance == Stance.WANT }?.let { heard[heard.lastIndex] = it.copy(stance = Stance.MAYBE) }
                Kind.WISH, Kind.PERSON, Kind.TITLE -> if (lex != null) {
                    val field = lex.word?.field ?: if (token.kind == Kind.PERSON) WishField.CHARACTER else WishField.WORK
                    val value = lex.word?.value ?: lex.name
                    val before = heard.lastOrNull()
                    var wish = Wish(
                        field, value, mood, if (SearchWords.key(lex.said) == SearchWords.key(value)) Proof.SAID else Proof.ALIKE,
                        said = text.substring(token.from, token.to), from = origin[token.from], to = origin[token.to],
                        works = lex.works.let { from -> edits.from[value]?.let { setOf(it) } ?: from.filter { it in works }.toSet().ifEmpty { from } },
                    )
                    if (linked == Kind.OR && before != null && before.field == field && before.stance == mood) {
                        val group = before.either ?: ++groups
                        heard[heard.lastIndex] = before.copy(either = group)
                        wish = wish.copy(either = group)
                    }
                    // 改口的：声线、男女这种只能有一个的，前面说的都不算；风格可以有几个，只换掉刚说的那个。
                    if (linked == Kind.INSTEAD) {
                        if (field in MANY) heard.lastOrNull()?.takeIf { it.field == field && it.stance != Stance.NOT }?.let { heard.removeAt(heard.lastIndex) }
                        else heard.removeAll { it.field == field && it.stance != Stance.NOT }
                    }
                    // 说了又说的只算一次；「不要」说过的，后面再提也还是不要，除非改口。
                    val same = heard.indexOfFirst { it.field == field && it.value == value }
                    if (same < 0) heard += wish else if (mood == Stance.NOT || linked == Kind.INSTEAD) heard[same] = wish
                    mood = Stance.WANT
                    linked = null
                    previous = token
                }
                Kind.RAW -> {
                    val latin = SearchNames.isLatin(text[token.from])
                    // 「没有口音的御姐」「不要太油的大叔」：不要的是没认出来的那个，管不到后面。
                    mood = Stance.WANT
                    val before = left.lastOrNull()?.takeIf { it.latin == latin && (previousRaw(tokens, token)) }
                    if (before == null) left += Leftover(raw.substring(origin[token.from], origin[token.to]), origin[token.from], origin[token.to], latin)
                    else left[left.lastIndex] = before.copy(text = raw.substring(before.from, origin[token.to]), to = origin[token.to])
                }
                Kind.REAL, Kind.FILL -> Unit
            }
        }
        // 「成熟男声」说的不是御姐。
        val manly = heard.any { it.stance == Stance.WANT && (it.value == SearchWords.MALE || SearchWords.of(it.field, it.value)?.implies == SearchWords.MALE) }
        if (manly) heard.filter { it.said == MATURE }.forEach {
            heard -= it
            left += Leftover(it.said, it.from, it.to, latin = false)
        }
        return settle(raw, heard, left.sortedBy { it.from }, tokens.any { it.kind == Kind.REAL }, edits)
    }

    /** 这一段和前一段没认出来的之间，除了空格什么都没有。 */
    private fun previousRaw(tokens: List<Token>, token: Token): Boolean {
        var at = tokens.indexOf(token) - 1
        while (at >= 0 && tokens[at].kind == Kind.FILL && tokens[at].lex == null) at--
        return at >= 0 && tokens[at].kind == Kind.RAW
    }

    /** 人动过的手压上去，再看有没有互相矛盾的。 */
    private fun settle(raw: String, heard: List<Wish>, left: List<Leftover>, real: Boolean, edits: WishEdits): SearchIntent {
        val chosen = edits.picked.map { it.field }.filter { it != WishField.STYLE }.toSet()
        val kept = heard.filter { it.drop !in edits.dropped && !(it.field in chosen && it.stance != Stance.NOT) && edits.picked.none { mine -> mine.field == it.field && mine.value == it.value } }
        val all = (kept + edits.picked).sortedWith(compareBy({ it.field }, { if (it.from < 0) Int.MAX_VALUE else it.from }))
        val clash = LinkedHashMap<WishField, List<String>>()
        for (field in listOf(WishField.VOICE, WishField.GENDER)) {
            // 「播音腔的大叔」不矛盾。
            val said = all.filter { it.field == field && it.stance == Stance.WANT && it.value != "播音" }
            if (said.size > 1 && said.any { it.either == null || it.either != said.first().either }) clash[field] = said.map { it.value }
        }
        val styles = all.filter { it.field == WishField.STYLE && it.stance == Stance.WANT }
        val over = styles.drop(MOST_STYLES)
        val wishes = all.filterNot { it in over || (it.stance == Stance.WANT && it.value in clash[it.field].orEmpty()) }
        val guess = if (WishField.GENDER in clash || wishes.any { it.field == WishField.GENDER && it.stance == Stance.WANT }) null
        else wishes.filter { it.field == WishField.VOICE && it.stance == Stance.WANT }.mapNotNull { SearchWords.of(it.field, it.value)?.implies }.distinct().singleOrNull()
        return SearchIntent(raw, wishes, heard, guess, clash, left, real, over = over.map { it.value })
    }

    companion object {
        /** 一句话最多这么多个字。 */
        const val LONGEST = 96
        const val MOST_STYLES = 4
        private const val WIDEST = 5
        private const val REAL_COST = 9
        private const val KNOWN_COST = 10
        private const val FILL_COST = 11
        private const val RAW_LATIN_COST = 25
        private const val RAW_COST = 40
        private const val MATURE = "成熟"
        private const val STOPS = ",.;!?。；！？\n~…"
        private const val JOINTS = " -_.'·"

        private val MANY = setOf(WishField.STYLE, WishField.CHARACTER, WishField.WORK, WishField.TOPIC)

        /** 单独一个字、挨着生字也照样略过的。 */
        private const val PLAIN = "的了吗吧呢啊像很太我他她它你想找要听是用"

        /** 平常就在用的词，正好也是哪个角色的名字。 */
        private val COMMON = (
            "女士 天使 太阳 月亮 女王 超人 小丑 真人 熊猫 企业 胜利 光辉 无限 原型 傀儡 村民 僵尸 骷髅 黑影 贤者 海王 日食 皇冠 珍珠 雷霆 金刚 战国 天天 标枪 水月 猫猫 红帽 岸边 " +
                "砂糖 翡翠 黑键 流明 号角 高飞 霓虹 幽影 北斗 秋水 神罚 红莲 毒液 珍奇 公子 铁臂 铁锁"
            ).split(' ').toSet()

        val shared: SearchReader by lazy { SearchReader() }
    }
}
