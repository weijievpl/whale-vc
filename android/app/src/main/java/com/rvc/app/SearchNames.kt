/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/** 联想里能指到的一样东西：一个角色、一部作品，或者一个说法。[work] 是角色出自哪里。 */
internal data class SearchTarget(val field: WishField, val value: String, val work: String? = null)

/** 是怎么对上的，好的在前。[points] 是本地排先后用的分。 */
internal enum class Reach(val points: Int, val why: String?) {
    /** 正式的名字，中文英文都算。 */
    NAME(100, null),

    /** 外号，或同一个意思的别的说法。 */
    ALIAS(80, null),
    SOUND(80, "拼音"),
    INITIALS(55, "首字母"),
    TYPO(45, "你可能想找"),
    PREFIX(40, null),
    NEAR(25, "你可能想找"),
    ;

    /** 是猜的，要人点了才算数。 */
    val guessed: Boolean get() = this != NAME && this != ALIAS
}

internal data class SearchHit(val target: SearchTarget, val reach: Reach)

/**
 * 名字、拼音、首字母和常见错字的对照（纯 JVM，全在本地）。只收准许反查的：[CharacterNames.people]、[CharacterNames.titles] 和 [SearchWords] 里的说法。
 *
 * 建一次要过几千个名字，放在后台做；建好以后只读，几个线程一起查也没事。
 * 查的时候只在排好序的表里二分，拼错的靠事先存好的「少一个字母」去撞，不会挨个比过去。
 */
internal class SearchNames(
    people: List<CharacterNames.Person> = CharacterNames.people,
    titles: List<CharacterNames.Title> = CharacterNames.titles,
    words: List<WishWord> = SearchWords.ALL,
    nicknames: Map<String, String> = CommunityWords.nicknames,
    typos: String = TYPOS,
) {
    /** 排好序的一张表：同一个写法可以指着好几样。 */
    private class Table(rows: List<Triple<String, Int, Reach>>) {
        private val sorted = rows.filter { it.first.isNotEmpty() }.distinct().sortedWith(compareBy({ it.first }, { it.second }))
        val keys = Array(sorted.size) { sorted[it].first }
        private val to = IntArray(sorted.size) { sorted[it].second }
        private val reach = Array(sorted.size) { sorted[it].third }

        private fun from(word: String): Int {
            var low = 0
            var high = keys.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (keys[mid] < word) low = mid + 1 else high = mid
            }
            return low
        }

        fun exact(word: String, found: (Int, Reach) -> Unit) {
            var at = from(word)
            while (at < keys.size && keys[at] == word) found(to[at], reach[at++])
        }

        /** 以 [word] 开头、又不止这几个字的，最多看 [WIDEST] 个。 */
        fun starting(word: String, found: (Int) -> Unit) {
            var at = from(word)
            val end = minOf(keys.size, at + WIDEST)
            while (at < end && keys[at].startsWith(word)) {
                if (keys[at].length > word.length) found(to[at])
                at++
            }
        }

        fun at(index: Int, found: (Int) -> Unit) = found(to[index])
    }

    /** 差一个字母的：每个写法事先去掉任意一个字母存一遍，查的时候也这么去，撞上了再细看。 */
    private class Near(private val table: Table, private val shortest: Int) {
        private val buckets: LongArray = LongArray(table.keys.sumOf { if (it.length < shortest) 0 else it.length + 1 }).also { all ->
            var next = 0
            table.keys.forEachIndexed { i, key -> if (key.length >= shortest) shorter(key) { all[next++] = pack(it, i) } }
            all.sort()
        }

        private fun pack(hash: Int, index: Int): Long = (hash.toLong() shl 32) or index.toLong()

        private inline fun shorter(word: String, each: (Int) -> Unit) {
            each(word.hashCode())
            for (skip in word.indices) {
                var hash = 0
                for (i in word.indices) if (i != skip) hash = 31 * hash + word[i].code
                each(hash)
            }
        }

        fun find(word: String, found: (Int) -> Unit) {
            if (word.length < shortest) return
            val seen = LinkedHashSet<Int>()
            shorter(word) { hash ->
                val first = pack(hash, 0)
                var at = buckets.binarySearch(first).let { if (it < 0) -it - 1 else it }
                while (at < buckets.size && (buckets[at] shr 32).toInt() == hash && seen.size < CHECKED) seen += buckets[at++].toInt()
            }
            for (index in seen) if (table.keys[index] != word && oneApart(table.keys[index], word)) table.at(index, found)
        }
    }

    private val targets = ArrayList<SearchTarget>()
    private val names: Table
    private val sounds: Table
    private val initials: Table
    private val slips: Table
    private val nearLatin: Near
    private val nearSound: Near
    private val nearChinese: Near

    private val byName: Map<String, List<CharacterNames.Person>> = people.groupBy { it.name }

    init {
        val named = ArrayList<Triple<String, Int, Reach>>()
        val said = ArrayList<Triple<String, Int, Reach>>()
        val short = ArrayList<Triple<String, Int, Reach>>()
        val latin = ArrayList<Triple<String, Int, Reach>>()
        val long = ArrayList<Triple<String, Int, Reach>>()
        val at = HashMap<Pair<WishField, String>, MutableList<Int>>()

        fun sound(name: String, index: Int, brief: Boolean) {
            for (way in NameReadings.of(name)) {
                if (way.all { part -> part.all(Char::isDigit) }) continue
                said += Triple(NameReadings.fold(way.joinToString("")), index, Reach.SOUND)
                if (brief && way.size in 2..LONGEST_INITIALS) short += Triple(way.joinToString("") { it.take(1) }, index, Reach.INITIALS)
            }
        }

        fun add(target: SearchTarget, official: List<String>, also: List<String>): Int {
            val index = targets.size
            targets += target
            at.getOrPut(target.field to target.value) { ArrayList(1) } += index
            for ((list, reach) in listOf(official to Reach.NAME, also to Reach.ALIAS)) for (written in list) {
                val key = SearchWords.key(written)
                named += Triple(key, index, reach)
                if (key.all(::isLatin)) latin += Triple(key, index, reach) else if (key.length >= LONG_CHINESE) long += Triple(key, index, reach)
            }
            return index
        }

        val called = nicknames.entries.groupBy({ it.value }, { it.key })
        for (person in people) {
            val also = called[person.name].orEmpty()
            val index = add(SearchTarget(WishField.CHARACTER, person.name, person.work), listOf(person.name) + person.spellings, also)
            sound(person.name, index, brief = true)
            for (nick in also) sound(nick, index, brief = nick.length > 2)
        }
        for (title in titles) {
            val chinese = title.names.filter { !SearchWords.key(it).all(::isLatin) }
            val index = add(SearchTarget(WishField.WORK, title.label), listOf(title.label) + title.names, CommunityWords.alsoCalled(title.label))
            for (name in (listOf(title.label) + chinese + CommunityWords.alsoCalled(title.label)).distinct()) sound(name, index, brief = true)
        }
        for (word in words) {
            val index = add(SearchTarget(word.field, word.value), listOf(word.value), word.chinese.drop(1).filter { it.length > 1 } + word.english)
            sound(word.value, index, brief = true)
            for (other in word.chinese.drop(1)) if (other.length > 1) sound(other, index, brief = false)
        }
        names = Table(named)
        sounds = Table(said)
        initials = Table(short)
        slips = Table(
            typos.split('|').filter { '=' in it }.flatMap { line ->
                val right = line.substringAfter('=')
                val index = WishField.entries.firstNotNullOfOrNull { at[it to right] }?.first() ?: error("错字表里的「$right」不在词表里")
                line.substringBefore('=').split(' ').map { Triple(it, index, Reach.TYPO) }
            },
        )
        nearLatin = Near(Table(latin), SHORTEST_FUZZY)
        nearSound = Near(sounds, SHORTEST_FUZZY)
        nearChinese = Near(Table(long), LONG_CHINESE)
    }

    /** 叫这个名字的角色，可能出自好几部作品。 */
    fun people(name: String): List<CharacterNames.Person> = byName[name].orEmpty()

    /**
     * [said] 可能是在说谁、说什么，像的在前。[works] 是话里提到的作品，里面的角色先摆。
     * 单个字母不猜；拼音三个字母起，首字母两到八个，差一个字母的四个起。
     */
    fun find(said: String, works: Set<String> = emptySet()): List<SearchHit> {
        val key = SearchWords.key(said)
        if (key.isEmpty()) return emptyList()
        val best = HashMap<Int, Reach>()
        fun keep(index: Int, reach: Reach) {
            val before = best[index]
            if (before == null || reach < before) best[index] = reach
        }
        names.exact(key, ::keep)
        if (key.all(::isLatin)) {
            val sound = NameReadings.fold(key)
            if (key.length >= 2) {
                if (key.length >= SHORTEST_SOUND) {
                    sounds.exact(sound, ::keep)
                    sounds.starting(sound) { keep(it, Reach.PREFIX) }
                    names.starting(key) { keep(it, Reach.PREFIX) }
                }
                if (key.length <= LONGEST_INITIALS) {
                    initials.exact(key, ::keep)
                    initials.starting(key) { keep(it, Reach.PREFIX) }
                }
                nearLatin.find(key) { keep(it, Reach.NEAR) }
                nearSound.find(sound) { keep(it, Reach.NEAR) }
            }
        } else {
            names.starting(key) { keep(it, Reach.PREFIX) }
            nearChinese.find(key) { keep(it, Reach.NEAR) }
        }
        return best.entries.sortedWith(compareBy({ it.value }, { targets[it.key].work !in works }, { tier(targets[it.key].field) }, { it.key })).map { SearchHit(targets[it.key], it.value) }
    }

    /** 一样像的时候，声线和作品在前，再是角色，风格这些在后。 */
    private fun tier(field: WishField): Int = when (field) {
        WishField.SCENE, WishField.RANGE, WishField.VOICE, WishField.GENDER, WishField.WORK -> 0
        WishField.CHARACTER -> 1
        else -> 2
    }

    /** 一处常见错字：原话的 [from] 到 [to] 多半想写 [target]。 */
    class Slip(val from: Int, val to: Int, val target: SearchTarget)

    /** 话里有没有错字表里的写法，长的先认，不重叠。 */
    fun slips(text: String): List<Slip> = buildList {
        var at = 0
        while (at < text.length) {
            val hit = (minOf(LONGEST_SLIP, text.length - at) downTo 2).firstNotNullOfOrNull { size ->
                var found: Int? = null
                slips.exact(text.substring(at, at + size)) { index, _ -> found = index }
                found?.let { Slip(at, at + size, targets[it]) }
            }
            if (hit != null) add(hit)
            at = hit?.to ?: (at + 1)
        }
    }

    companion object {
        private const val LONGEST_SLIP = 6

        /** 开头一样的最多看这么多个。 */
        private const val WIDEST = 96

        /** 差一个字母的最多细看这么多个。 */
        private const val CHECKED = 32
        private const val SHORTEST_SOUND = 3
        private const val SHORTEST_FUZZY = 4
        private const val LONGEST_INITIALS = 8

        /** 中文名四个字起才猜差一个字的；短的只认下面的错字表。 */
        private const val LONG_CHINESE = 4

        fun isLatin(char: Char): Boolean = char in 'a'..'z' || char in '0'..'9'

        /** 是不是只差一处：多一个、少一个、错一个，或者相邻两个颠倒了。 */
        fun oneApart(a: String, b: String): Boolean {
            val (short, long) = if (a.length <= b.length) a to b else b to a
            if (long.length - short.length > 1) return false
            var at = 0
            while (at < short.length && short[at] == long[at]) at++
            if (short.length < long.length) return short.regionMatches(at, long, at + 1, short.length - at)
            if (at == short.length) return true
            if (short.regionMatches(at + 1, long, at + 1, short.length - at - 1)) return true
            return at + 1 < short.length && short[at] == long[at + 1] && short[at + 1] == long[at] && short.regionMatches(at + 2, long, at + 2, short.length - at - 2)
        }

        /** 常打错的，左边错、右边对。只收读音一样或字形很像的，逐个看过；提示了要人点，不替人改。 */
        private const val TYPOS =
            "胡逃 胡陶 胡淘 湖桃 糊桃 胡萄 壶桃=胡桃|种离 钟里 钟理 中离 忠离 钟漓 终离 钟璃=钟离|雷电将君 雷电江军 雷殿将军 雷电降军=雷电将军|芙宁那 芙宁哪 夫宁娜 扶宁娜 福宁娜 芙柠娜=芙宁娜|" +
                "纳西达 纳西坦 那西妲 娜西妲 纳希妲 纳西旦=纳西妲|甘宇 甘羽 干雨 柑雨=甘雨|可丽 可利 可梨 克莉=可莉|神里凌华 神里菱华 神里零华 神里陵华=神里绫华|八重神仔 八众神子 八虫神子=八重神子|" +
                "文迪 温笛=温迪|霄宫 肖宫 消宫=宵宫|刻情 刻睛 克晴 客晴=刻晴|神鹤 深鹤 申赫=申鹤|夜阑 夜蓝 叶兰=夜兰|达达利雅 达达里亚=达达利亚|伞兵=散兵|优拉 优啦=优菈|枫原万页 风原万叶=枫原万叶|" +
                "荒龙一斗 荒泷一抖=荒泷一斗|尼露 妮路=妮露|那维来特 纳维莱特=那维莱特|流莹 流盈 留萤=流萤|皇泉=黄泉|卡夫卡=卡芙卡|银郎 银浪=银狼|知耕鸟=知更鸟|三月柒=三月七|今夕 今西=今汐|常离=长离|" +
                "初音末来 初音未莱 出音未来=初音未来|洛天一 洛天衣 落天依 罗天依=洛天依|后腾一里 后藤一理=后藤一里|丰川详子 风川祥子=丰川祥子|千早爱因=千早爱音|凑阿库雅=凑阿库娅|星街慧星=星街彗星|宝钟马琳=宝钟玛琳|" +
                "沙狼白子 砂狼百子=砂狼白子|单恒 丹横 丹衡=丹恒|星见亚=星见雅|五条误 五条物 五条雾=五条悟|蕾姆=雷姆|路非=路飞|派大行 派大心=派大星|皮卡秋 皮卡球=皮卡丘|派梦 派盟 派懵=派蒙|" +
                "元神 原申 圆神=原神|星穷铁道 星穹铁到 星弓铁道=崩坏：星穹铁道|绝区灵=绝区零|明潮 鸣朝=鸣潮|明日方周=明日方舟|蔚兰档案=蔚蓝档案|" +
                "罗莉 箩莉 洛丽=萝莉|遇姐 玉姐 欲姐 预姐=御姐|瓷性=磁性|低沈=低沉|庸懒=慵懒|拨音=播音|圆气=元气|添美=甜美|温揉 温肉=温柔"

        val shared: SearchNames by lazy { SearchNames() }
    }
}
