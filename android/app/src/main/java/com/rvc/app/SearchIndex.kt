/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.LocalDate
import java.util.zip.CRC32
import java.util.zip.Inflater

/** 索引读不得：哪里不对写在 [message] 里。整份不要，不会只收一半。 */
internal class BadIndex(message: String) : Exception(message)

/**
 * 离线精标索引的写法（纯 JVM），`tools/search-index/build_index.py` 照同一套规矩写。
 *
 * 一段压缩过的文字：第一行是抬头，然后 `D` 行是作品（w）、角色（c）和仓库（r），`R` 行一行一个文件，都从小到大排，一个字节都不能多。
 * 只有名字和标签，没有音频、作者信息和下载地址。
 */
internal object IndexText {
    const val MAGIC = "whale-search"
    const val SCHEMA = 1

    /** 压缩后不到 300 KB，展开不超过 4 MiB，一行不超过 2 KB。 */
    const val MOST_PACKED = 299_999
    const val MOST_BYTES = 4 * 1024 * 1024
    const val MOST_LINE = 2_048
    const val MOST_ROWS = 8_192
    const val MOST_WORDS = 65_535

    private const val HEAD = 10
    private const val TAIL = 8

    /** 展开。只认最普通的一段 gzip：后面拖着别的、展开了太大、校验对不上的都不要。 */
    fun unpack(packed: ByteArray, most: Int = MOST_BYTES): ByteArray {
        if (packed.size > MOST_PACKED) throw BadIndex("压缩包有 ${packed.size} B，太大")
        if (packed.size < HEAD + TAIL || packed[0] != 0x1f.toByte() || packed[1] != 0x8b.toByte() || packed[2] != 8.toByte() || packed[3] != 0.toByte()) throw BadIndex("不是认得的压缩包")
        val inflater = Inflater(true)
        try {
            inflater.setInput(packed, HEAD, packed.size - HEAD)
            val out = ByteArrayOutputStream(packed.size * 4)
            val piece = ByteArray(16 * 1024)
            while (!inflater.finished()) {
                val got = runCatching { inflater.inflate(piece) }.getOrElse { throw BadIndex("压缩包坏了") }
                if (got == 0 && !inflater.finished()) throw BadIndex("压缩包不完整")
                if (out.size() + got > most) throw BadIndex("展开后超过 $most B")
                out.write(piece, 0, got)
            }
            if (inflater.remaining != TAIL) throw BadIndex("压缩包后面还有别的")
            val bytes = out.toByteArray()
            fun number(at: Int): Long = (0..3).fold(0L) { all, i -> all or ((packed[at + i].toLong() and 0xff) shl (8 * i)) }
            if (number(packed.size - 8) != CRC32().apply { update(bytes) }.value || number(packed.size - 4) != bytes.size.toLong()) throw BadIndex("压缩包的校验对不上")
            return bytes
        } finally {
            inflater.end()
        }
    }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** 切成一行行。不是规矩的 UTF-8、行太长、末尾没有换行的都不要。 */
    fun lines(bytes: ByteArray): List<String> {
        if (bytes.isEmpty() || bytes.last() != '\n'.code.toByte()) throw BadIndex("末尾不完整")
        var from = 0
        for (at in bytes.indices) if (bytes[at] == '\n'.code.toByte()) {
            if (at - from > MOST_LINE) throw BadIndex("有一行超过 $MOST_LINE B")
            from = at + 1
        }
        val text = runCatching {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrElse { throw BadIndex("里面有认不出的字节") }
        if (text.any { it < ' ' && it != '\n' && it != '\t' } || text.startsWith('\uFEFF')) throw BadIndex("里面有不该有的控制符")
        return text.dropLast(1).split('\n')
    }

    /** 正着写的十进制整数，不带正负号和多余的零。 */
    fun number(text: String, most: Int): Int {
        val value = if (text.length in 1..9 && text.all { it in '0'..'9' } && (text.length == 1 || text[0] != '0')) text.toInt() else -1
        if (value !in 0..most) throw BadIndex("「${text.take(20)}」不是 0 到 $most 的数")
        return value
    }

    /** 一行排在哪：词在前，文件在后。[build_index.py] 里的先后和它一样。 */
    class Place(line: String) : Comparable<Place> {
        private val cells = line.split('\t')
        private val group: Int
        private val first: Int
        private val id: String
        private val member: String

        init {
            when (cells[0]) {
                "D" -> {
                    if (cells.size != 5) throw BadIndex("词的一行有 ${cells.size} 格")
                    group = KINDS.indexOf(cells[1]).also { if (it < 0) throw BadIndex("不认得的词「${cells[1].take(20)}」") }
                    first = number(cells[2], MOST_WORDS)
                    id = ""
                    member = ""
                }
                "R" -> {
                    if (cells.size != ROW) throw BadIndex("文件的一行有 ${cells.size} 格")
                    val source = number(cells[1], CommunitySource.entries.size)
                    if (source == 0) throw BadIndex("没写是哪一家")
                    group = KINDS.size + source
                    val listed = CommunitySource.entries[source - 1] == CommunitySource.VOICE_MODELS
                    first = if (listed) 0 else number(cells[2], MOST_WORDS)
                    id = if (listed) cells[2] else ""
                    member = cells[3]
                }
                else -> throw BadIndex("不认得的一行")
            }
        }

        override fun compareTo(other: Place): Int = compareValuesBy(this, other, { it.group }, { it.first }, { it.id }, { it.member })
    }

    private val KINDS = listOf("w", "c", "r")
    const val ROW = 12
}

/** 一串位，第几条记录要不要。 */
private class Bits(private val size: Int, private val words: LongArray = LongArray((size + 63) / 64)) {
    fun set(at: Int) {
        words[at shr 6] = words[at shr 6] or (1L shl at)
    }

    operator fun get(at: Int): Boolean = words[at shr 6] and (1L shl at) != 0L

    fun copy() = Bits(size, words.copyOf())

    fun and(other: Bits) = apply { for (i in words.indices) words[i] = words[i] and other.words[i] }
    fun or(other: Bits) = apply { for (i in words.indices) words[i] = words[i] or other.words[i] }
    fun without(other: Bits) = apply { for (i in words.indices) words[i] = words[i] and other.words[i].inv() }

    fun each(found: (Int) -> Unit) {
        for (i in words.indices) {
            var word = words[i]
            while (word != 0L) {
                found((i shl 6) + java.lang.Long.numberOfTrailingZeros(word))
                word = word and (word - 1)
            }
        }
    }
}

/**
 * 离线精标里的一张：某个仓库里某个角色的那几个文件；VoiceModels 上一条登记就是一张。
 * 只说得出「这里有」，下不下得了、什么许可，要点「查看来源」现查。
 */
internal data class LocalCard(
    val source: CommunitySource,
    /** 仓库是「作者/仓库名」；VoiceModels 的是那一条的编号。 */
    val place: String,
    val character: String,
    val work: String,
    val gender: String? = null,
    val voice: String? = null,
    val styles: List<String> = emptyList(),
    val languages: List<String> = emptyList(),
    /** 这个角色在这个仓库里有几个文件，合条件的才算。 */
    val files: Int = 1,
    /** 只有一个文件时它的路径。 */
    val file: String? = null,
) {
    val key: String get() = "local:$source:$place:$work:$character"

    /** 打开仓库以后先找什么。原创声线的名字不写在文件路径里，照文件名找。 */
    val within: String get() = file?.takeIf { work == CharacterNames.ORIGINAL }?.substringAfterLast('/')?.substringBeforeLast('.') ?: character

    /** 和 [ModelScopeCatalog.ModelCard.repoId] 是同一种写法。 */
    val repoId: String get() = if (source == CommunitySource.VOICE_MODELS) VoiceModelsCatalog.repoId(place) else place
}

/** 在离线精标里找到的。 */
internal data class LocalHits(
    /** 像的在前，最多 [SearchIndex.MOST] 张。 */
    val cards: List<LocalCard> = emptyList(),
    /** 一共对得上几张。 */
    val found: Int = 0,
    /** 数据是哪天的；null 是没去找。 */
    val date: String? = null,
    /** 一张都没有时，去掉哪个条件就有、有几张。用「或者」连着的几个要一起去掉。 */
    val loosen: Pair<List<Wish>, Int>? = null,
    /** 什么都没搜时摆的：每部作品有几个角色，多的在前。 */
    val works: List<Pair<String, Int>> = emptyList(),
    /** 一共收了多少个文件。 */
    val all: Int = 0,
) {
    companion object {
        val NONE = LocalHits()
    }
}

/**
 * 离线精标（纯 JVM，读好以后只读，几个线程一起查也没事）。
 *
 * 每个标签存一串位，查的时候先把几串位合起来，剩下的才算分。角色只认 [CharacterNames.fiction] 里逐个看过的虚构角色：
 * 名单上没有的、是真人的，读的时候就丢掉，查不到、数不着，换了新数据也一样。
 */
internal class SearchIndex private constructor(
    val sequence: Int,
    val date: String,
    private val rows: Rows,
    /** 名单上没有、没收进来的有几条。 */
    val dropped: Int,
) {
    /** 一列一列地存，一条记录是各列的同一个位置。 */
    private class Rows(
        val source: ByteArray, val place: Array<String>, val member: Array<String>, val who: IntArray, val gender: ByteArray, val voice: ByteArray,
        val styles: IntArray, val languages: IntArray, val scenes: IntArray, val wide: BooleanArray, val heat: ByteArray, val people: Array<Pair<String, String>>,
    ) {
        val size: Int get() = who.size
        fun character(row: Int): String = people[who[row]].second
        fun work(row: Int): String = people[who[row]].first
    }

    val size: Int get() = rows.size

    private val sources = tagged(CommunitySource.entries.size) { row, tag -> rows.source[row].toInt() == tag }
    private val genders = tagged(GENDERS.size) { row, tag -> rows.gender[row].toInt() == tag }
    private val voices = tagged(VOICES.size) { row, tag -> rows.voice[row].toInt() == tag }
    private val styles = tagged(STYLES.size) { row, tag -> rows.styles[row] shr tag and 1 == 1 }
    private val languages = tagged(LANGUAGES.size) { row, tag -> rows.languages[row] shr tag and 1 == 1 }
    private val scenes = tagged(SCENES.size) { row, tag -> rows.scenes[row] shr tag and 1 == 1 }
    private val wide = tagged(1) { row, _ -> rows.wide[row] }.single()

    private fun tagged(tags: Int, has: (row: Int, tag: Int) -> Boolean): List<Bits> =
        List(tags) { tag -> Bits(rows.size).also { bits -> for (row in 0 until rows.size) if (has(row, tag)) bits.set(row) } }

    /** 合 [wish] 这一个条件的那些。没标的不算合：不知道不等于是。 */
    private fun matching(wish: Wish): Bits {
        fun of(list: List<String>, bits: List<Bits>): Bits = list.indexOf(wish.value).takeIf { it >= 0 }?.let { bits[it].copy() } ?: Bits(rows.size)
        return when (wish.field) {
            WishField.GENDER -> of(GENDERS, genders)
            WishField.VOICE -> of(VOICES, voices)
            WishField.STYLE -> of(STYLES, styles)
            WishField.LANGUAGE -> of(LANGUAGES, languages)
            WishField.SCENE -> of(SCENES, scenes)
            WishField.RANGE -> wide.copy()
            WishField.CHARACTER -> filled { rows.character(it) == wish.value && (wish.works.isEmpty() || rows.work(it) in wish.works) }
            WishField.WORK -> filled { rows.work(it) == wish.value }
            // 「虚拟主播」是一类，对得上的只有这几部；别的类别没标，认不出来。
            WishField.TOPIC -> filled { wish.value == VTUBER && VTUBER in rows.work(it) }
        }
    }

    private fun filled(has: (Int) -> Boolean): Bits = Bits(rows.size).also { bits -> for (row in 0 until rows.size) if (has(row)) bits.set(row) }

    /**
     * 按条件找。说明了的角色、作品、男女、声线、语言一样都不能差；用途和风格只排先后，光说这两样时，至少要对上一样。
     * [from] 是只看哪几家。
     */
    fun find(intent: SearchIntent, from: Collection<CommunitySource> = CommunitySource.entries, most: Int = MOST): LocalHits {
        val none = LocalHits(date = date, all = size)
        val wanted = intent.wishes.filter { it.stance == Stance.WANT }
        // 打了个认不出的英文名：拿别的条件凑一堆出来，不是他要的。
        if (wanted.isEmpty() || (SearchPlan.typed(intent) != null && wanted.none { it.field == WishField.CHARACTER })) return none
        val here = Bits(rows.size)
        for (source in from) here.or(sources[source.ordinal])
        for (wish in intent.wishes) if (wish.stance == Stance.NOT) here.without(matching(wish))
        // 同一样说了两个的（「御姐或者少女」），合哪个都行。
        val must = wanted.filter { it.field in FIRM }.groupBy { it.field }
        fun meeting(skip: WishField? = null): Bits {
            val left = here.copy()
            for ((field, wishes) in must) if (field != skip) left.and(wishes.map(::matching).reduce(Bits::or))
            return left
        }
        val left = meeting()
        if (must.isEmpty()) left.and(wanted.map(::matching).reduce(Bits::or))
        val points = ArrayList<Pair<Bits, Int>>()
        for (wish in intent.wishes) worth(wish)?.let { points += matching(wish) to it }
        if (must[WishField.GENDER] == null) intent.guessedGender?.let { points += genders[GENDERS.indexOf(it)] to GUESSED }
        val got = gather(left, points)
        if (got.isEmpty()) {
            // 先劝人去掉不要紧的那个：说了是谁，谁就最要紧。
            val loosen = if (must.size < 2) null else LOOSE.filter { it in must }.firstNotNullOfOrNull { field ->
                gather(meeting(field), emptyList()).size.takeIf { it > 0 }?.let { must.getValue(field) to it }
            }
            return none.copy(loosen = loosen)
        }
        return none.copy(cards = got.sortedWith(ORDER).take(most).map(::card), found = got.size)
    }

    /** 还没搜时摆的那些：每部作品有几个角色。 */
    fun overview(from: Collection<CommunitySource> = CommunitySource.entries): LocalHits {
        val seen = HashMap<String, HashSet<String>>()
        for (row in 0 until rows.size) if (from.any { it.ordinal == rows.source[row].toInt() }) seen.getOrPut(rows.work(row)) { HashSet() } += rows.character(row)
        return LocalHits(date = date, all = size, works = seen.map { (work, who) -> work to who.size }.sortedWith(compareBy({ -it.second }, { it.first })))
    }

    /** 同一个仓库里同一个角色的几个文件，是一张。 */
    private class Group(val first: Int, val order: Int) {
        val rows = ArrayList<Int>(2)

        /** 全是「少一点」的能减到零以下，所以不能从零比起。 */
        var points = Int.MIN_VALUE

        /** 这个角色的第几张。每个角色先摆一张，不让同一个角色的好几份占满头几格。 */
        var turn = 0
        var heat = 0
    }

    private fun gather(left: Bits, points: List<Pair<Bits, Int>>): List<Group> {
        val groups = LinkedHashMap<Triple<Int, String, Int>, Group>()
        val turns = HashMap<Int, Int>()
        left.each { row ->
            val group = groups.getOrPut(Triple(rows.source[row].toInt(), rows.place[row], rows.who[row])) { Group(row, groups.size) }
            group.rows += row
            group.points = maxOf(group.points, points.sumOf { (bits, worth) -> if (bits[row]) worth else 0 })
            group.heat = maxOf(group.heat, rows.heat[row].toInt())
        }
        for (group in groups.values.sortedWith(compareBy({ -it.points }, { -it.heat }, { it.order }))) {
            group.turn = turns[rows.who[group.first]] ?: 0
            turns[rows.who[group.first]] = group.turn + 1
        }
        return groups.values.toList()
    }

    private fun card(group: Group): LocalCard {
        val row = group.first
        fun said(list: List<String>, bits: (Int) -> Int): List<String> = group.rows.fold(0) { all, at -> all or bits(at) }.let { all -> list.filterIndexed { i, _ -> all shr i and 1 == 1 } }
        return LocalCard(
            CommunitySource.entries[rows.source[row].toInt()], rows.place[row], rows.character(row), rows.work(row),
            GENDERS[rows.gender[row].toInt()].ifEmpty { null }, VOICES[rows.voice[row].toInt()].ifEmpty { null },
            said(STYLES) { rows.styles[it] }, said(LANGUAGES) { rows.languages[it] },
            files = group.rows.size, file = rows.member[row].takeIf { group.rows.size == 1 && it.isNotEmpty() },
        )
    }

    companion object {
        /** 一次最多摆这么多张。 */
        const val MOST = 40

        // 先后就是索引里的编号，只能往后加，不能改。build_index.py 里有一样的一份。
        val GENDERS = listOf("", SearchWords.FEMALE, SearchWords.MALE, "中性")
        val VOICES = listOf("", "萝莉", "少女", "御姐", "少御", "少年", "青年", "大叔", "播音")
        val STYLES = "温柔 元气 高冷 甜美 搞怪 低沉 磁性 清亮 可爱 烟嗓 空灵 慵懒 古风 戏腔 高音 说唱 清唱 傲娇 病娇 夹子音 气泡音 耳语 反派 辣妹".split(' ')
        val LANGUAGES = "中文 日语 英语 韩语 粤语".split(' ')
        val SCENES = listOf(SearchWords.TALK, SearchWords.SING, SearchWords.DIVA)
        private const val VTUBER = "虚拟主播"
        private const val WARMEST = 9
        private const val GUESSED = 4

        /** 说了就一样都不能差的。最不要紧的在前。 */
        private val LOOSE = listOf(WishField.LANGUAGE, WishField.GENDER, WishField.VOICE, WishField.WORK, WishField.CHARACTER)
        private val FIRM = LOOSE.toSet()
        private val ORDER = compareBy<Group>({ -it.points }, { it.turn }, { -it.heat }, { it.order })

        /** 对上一样加几分；说了「少一点」的减。 */
        private fun worth(wish: Wish): Int? = when (wish.stance) {
            Stance.NOT -> null
            Stance.LESS -> -6
            Stance.MAYBE -> 3
            Stance.WANT -> when (wish.field) {
                WishField.CHARACTER -> if (wish.proof == Proof.ALIKE) 80 else 100
                WishField.WORK -> 32
                WishField.VOICE -> 24
                WishField.SCENE -> 18
                WishField.GENDER -> 12
                WishField.RANGE, WishField.LANGUAGE -> 8
                WishField.STYLE, WishField.TOPIC -> 6
            }
        }

        /**
         * 读一份索引，有一处不对就整份不要（抛 [BadIndex]）。
         * [fiction] 是看过的虚构角色，写作作品和名字。不在上面的，不管是谁，丢掉那一条。
         */
        fun read(bytes: ByteArray, fiction: Set<Pair<String, String>> = CharacterNames.fiction.keys): SearchIndex {
            val lines = IndexText.lines(bytes)
            val head = lines.first().split('\t')
            if (head.size != 6 || head[0] != IndexText.MAGIC) throw BadIndex("抬头不对")
            if (head[1] != IndexText.SCHEMA.toString()) throw BadIndex("格式是第 ${head[1].take(20)} 版，这个版本读不了")
            val sequence = IndexText.number(head[2], Int.MAX_VALUE)
            val date = head[3].also { said -> if (runCatching { LocalDate.parse(said) }.isFailure) throw BadIndex("日期不对") }
            val words = IndexText.number(head[4], IndexText.MOST_WORDS)
            val rows = IndexText.number(head[5], IndexText.MOST_ROWS)
            if (lines.size != 1 + words + rows) throw BadIndex("写着 $words 个词、$rows 条，实际有 ${lines.size - 1} 行")
            var before: IndexText.Place? = null
            for (line in lines.drop(1)) {
                val now = IndexText.Place(line)
                if (before != null && before >= now) throw BadIndex("有重复的，或者没按顺序排")
                before = now
            }
            val book = Book()
            for (line in lines.subList(1, 1 + words)) book.add(line.split('\t'))
            val allowed = BooleanArray(book.people.size) { book.people[it] in fiction }
            val made = lines.subList(1 + words, lines.size).map { line -> Row(line.split('\t'), book) }
            val kept = made.filter { allowed[it.who] }
            return SearchIndex(sequence, date, columns(kept, book), dropped = made.size - kept.size)
        }

        /** 索引里的词，编号从 1 起，一个接一个。 */
        private class Book {
            val works = ArrayList<String>()

            /** 作品和角色。 */
            val people = ArrayList<Pair<String, String>>()
            val repos = ArrayList<String>()
            private val seen = HashSet<List<String>>()

            fun add(cells: List<String>) {
                if (cells[0] != "D") throw BadIndex("词的个数不对")
                val (_, kind, id, name, extra) = cells
                if (name.isBlank() || name.codePointCount(0, name.length) > MOST_NAME || !seen.add(listOf(kind, name, extra))) throw BadIndex("词「${name.take(20)}」写得不对，或者写了两遍")
                val size = when (kind) {
                    "w" -> works.apply { add(name) }.size
                    "c" -> people.apply { add(works[IndexText.number(extra, works.size).also { if (it == 0) throw BadIndex("角色没写出自哪里") } - 1] to name) }.size
                    else -> {
                        if (name.count { it == '/' } != 1 || !name.split('/').all(ModelScopeCatalog::isSafeSegment)) throw BadIndex("仓库名不对")
                        repos.apply { add(name) }.size
                    }
                }
                if (id != size.toString() || (kind != "c" && extra.isNotEmpty())) throw BadIndex("词的编号断了")
            }
        }

        private const val MOST_NAME = 200

        private class Row(cells: List<String>, book: Book) {
            val source = CommunitySource.entries[IndexText.number(cells[1], CommunitySource.entries.size) - 1]
            val place: String
            val member = cells[3]
            val who = IndexText.number(cells[4], book.people.size) - 1
            val gender = IndexText.number(cells[5], GENDERS.size - 1)
            val voice = IndexText.number(cells[6], VOICES.size - 1)
            val styles = IndexText.number(cells[7], (1 shl STYLES.size) - 1)
            val languages = IndexText.number(cells[8], (1 shl LANGUAGES.size) - 1)
            val scenes = IndexText.number(cells[9], (1 shl SCENES.size) - 1)
            val wide = IndexText.number(cells[10], 1) == 1
            val heat = IndexText.number(cells[11], WARMEST)

            init {
                if (who < 0) throw BadIndex("有一条没写是哪个角色")
                if (source == CommunitySource.VOICE_MODELS) {
                    place = cells[2]
                    if (VoiceModelsCatalog.page(place) == null || member.isNotEmpty()) throw BadIndex("VoiceModels 的编号不对")
                } else {
                    place = book.repos.getOrNull(IndexText.number(cells[2], book.repos.size) - 1) ?: throw BadIndex("有一条没写在哪个仓库")
                    if (ModelScopeCatalog.normalizeSafePath(member) != member) throw BadIndex("文件路径不对")
                }
            }
        }

        private fun columns(rows: List<Row>, book: Book) = Rows(
            ByteArray(rows.size) { rows[it].source.ordinal.toByte() }, Array(rows.size) { rows[it].place }, Array(rows.size) { rows[it].member }, IntArray(rows.size) { rows[it].who },
            ByteArray(rows.size) { rows[it].gender.toByte() }, ByteArray(rows.size) { rows[it].voice.toByte() },
            IntArray(rows.size) { rows[it].styles }, IntArray(rows.size) { rows[it].languages }, IntArray(rows.size) { rows[it].scenes },
            BooleanArray(rows.size) { rows[it].wide }, ByteArray(rows.size) { rows[it].heat.toByte() }, book.people.toTypedArray(),
        )
    }
}
