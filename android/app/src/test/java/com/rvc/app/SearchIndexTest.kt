/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-206：离线精标。带的那份条条对得上清单、一个真人都没有；说清的条件一样不差；坏的整份不要。 */
class SearchIndexTest {
    private val ms = CommunitySource.MODELSCOPE
    private val hf = CommunitySource.HUGGINGFACE
    private val vm = CommunitySource.VOICE_MODELS
    private val packed = IndexKit.bundled
    private val bundled = SearchIndex.read(IndexText.unpack(packed))

    /** 清单里的一行一行，见 tools/search-index/entries.tsv。 */
    private fun table(name: String) = File("../../tools/search-index/$name").readLines().filter { it.isNotEmpty() && !it.startsWith("#") }.map { it.split('\t') }
    private val entries = table("entries.tsv")
    private fun sourceOf(said: String) = when (said) { "ms" -> ms; "hf" -> hf; else -> vm }
    private fun find(text: String, vararg from: CommunitySource) = bundled.find(SearchReader.shared.read(text), from.toList().ifEmpty { CommunitySource.entries })

    @Test fun theBundledListIsWholeAndSmall() {
        assertTrue("压缩后要小于 300 KB：${packed.size}", packed.size < 300_000)
        assertEquals("清单有几条，索引就有几条", entries.size, bundled.size)
        assertEquals("没有一条因为不在角色名单上被丢掉", 0, bundled.dropped)
        assertTrue("至少一千条", bundled.size >= 1_000)
        val bySource = entries.groupingBy { it[0] }.eachCount()
        assertEquals("三家都有", setOf("ms", "hf", "vm"), bySource.keys)
        assertEquals("没有重复凑数的", entries.size, entries.map { it.take(3) }.distinct().size)
    }

    /** 条条都查得到：按角色和作品搜，要在写着的那家、那个仓库里找到它。 */
    @Test fun everyListedVoiceCanBeFound() {
        for ((key, rows) in entries.groupBy { it[3] to it[4] }) {
            val (who, work) = key
            val got = bundled.find(SearchIntent(who, listOf(Wish(WishField.CHARACTER, who, works = setOf(work)))), most = 1_000)
            assertEquals("$who · $work", rows.map { sourceOf(it[0]) to it[1] }.toSet(), got.cards.map { it.source to it.place }.toSet())
            assertEquals("$who · $work 的文件数", rows.size, got.cards.sumOf { it.files })
        }
    }

    /** 打字就能搜到。只有一个字的、平时是别的意思的（「女王」「珍珠」「无限」）不反查，在作品里才列得出来。 */
    @Test fun everyWorkAndCharacterCanBeAskedForInWords() {
        for (work in entries.map { it[4] }.distinct()) assertTrue(work, find(work).cards.isNotEmpty())
        for ((work, who) in entries.map { it[4] to it[3] }.distinct()) {
            if (who.length == 1 || who in setOf("女王", "珍珠", "无限")) continue
            // 「温柔少女」是在形容声音，拆成声线和风格。
            if (work == CharacterNames.ORIGINAL && who != "猫白灵") continue
            // 「海绵宝宝 派大星」里前一个也是角色。
            assertTrue("$work $who", who in SearchReader.shared.read("$work $who").wanted(WishField.CHARACTER))
        }
    }

    /** T-209：不是哪个角色的声线，平常的话就搜得到；名字是在形容声音的，照旧拆成条件。 */
    @Test fun originalVoicesAnswerPlainWords() {
        fun originals(text: String) = find(text).cards.filter { it.work == CharacterNames.ORIGINAL }.map { it.character }
        assertEquals("搜御姐，动漫角色以外也有", listOf("冷艳少女"), originals("御姐"))
        assertEquals("冷艳少女", originals("清冷御姐").first())
        assertEquals("最合的那张在最前", "甜美少女", find("甜美少女").cards.first().character)
        assertEquals("温柔女声", find("温柔女声").cards.first().character)
        assertEquals(listOf("冷艳少女"), find("原创御姐").cards.map { it.character })
        assertEquals(22, find("原创声线").found)
        assertEquals("有名字的，按名字搜", listOf("猫白灵"), find("猫白灵").cards.map { it.character })
        assertEquals("日语的照实写", setOf("猫白灵", "灵动少女", "温柔女声", "清亮女声", "沉稳男声", "青年男声"), find("原创声线 中文").cards.map { it.character }.toSet())
        for (name in entries.filter { it[4] == CharacterNames.ORIGINAL }.map { it[3] } - "猫白灵") {
            assertEquals("$name 不当成角色", emptyList<String>(), SearchReader.shared.read(name).wanted(WishField.CHARACTER))
        }
    }

    /** 点「查看来源」：带着那一个文件的路径，打开大仓库也先找到它。 */
    @Test fun anOriginalVoiceLeadsToItsOwnFile() {
        val cards = find("原创声线").cards
        val rows = entries.filter { it[4] == CharacterNames.ORIGINAL }
        assertEquals(rows.map { listOf(it[1], it[3], it[2]) }.toSet(), cards.map { listOf(it.place, it.character, it.file) }.toSet())
        val repo = "chuangxuan2012/xique-rvc-voices"
        val files = rows.filter { it[1] == repo }.map {
            ModelHubNetwork.ModelScopeFile(ModelScopeCatalog.ModelFile(it[2], it[2].substringAfterLast('/'), 55_074_309L, "a".repeat(64), checkNotNull(ModelScopeCatalog.FileKind.of(it[2])), "https://modelscope.cn/file"), "a".repeat(64))
        }
        val opened = RepoVoices.of(files, true, ModelScopeCatalog.ModelCard(repo, "xique-rvc-voices", "chuangxuan2012", null, 1, null, null, emptyList(), null, "https://modelscope.cn/models/$repo"))
        for (card in cards.filter { it.place == repo }) assertEquals(card.character, listOf(card.file), opened.shown(null, card.within).map { it.key })
        assertEquals("动漫角色还是照名字找", "胡桃", find("胡桃").cards.first().within)
    }

    /** 加了原创声线，原来那些一条不少，标的也没变。 */
    @Test fun theOldRowsAreStillThere() {
        val old = entries.filter { it[4] != CharacterNames.ORIGINAL }
        assertEquals(1_179, old.size)
        assertEquals(mapOf("ms" to 803, "hf" to 265, "vm" to 111), old.groupingBy { it[0] }.eachCount())
        val works = bundled.overview().works.toMap()
        assertEquals("67 部作品、425 个角色", 67 to 425, (works - CharacterNames.ORIGINAL).let { it.size to it.values.sum() })
        assertEquals(22, works[CharacterNames.ORIGINAL])
        assertTrue(LocalText.overview(bundled.overview()).let { "67 部作品，另有 22 个原创声线" in it })
    }

    /** 真人一个都不收：角色都在虚构名单上，文件名里也没写着认得的真人。 */
    @Test fun nobodyRealIsListed() {
        val realOnes = CharacterNames.fiction.keys.filter { (_, name) -> CharacterNames.realAt(name.lowercase(), 0) == name.length }
        assertEquals("虚构名单里没有真人", emptyList<Any>(), realOnes)
        for (row in entries) {
            assertTrue("${row[3]} 不在虚构角色名单上", (row[4] to row[3]) in CharacterNames.fiction)
            val said = "${row[1]} ${row[2]}".lowercase()
            assertTrue("${row[2]} 里写着真人", said.indices.none { CharacterNames.realAt(said, it) > 0 })
            for (word in said.split(Regex("[^a-z0-9]+")).zipWithNext { a, b -> a + b }) assertTrue("${row[2]} 里写着真人 $word", !CharacterNames.isReal(word, alone = false))
        }
        for (name in listOf("周杰伦", "taylor swift", "蔡徐坤", "jay chou")) assertEquals(name, 0, find(name).cards.size)
    }

    @Test fun peopleOffTheListAreDroppedWhateverTheFileSays() {
        val rows = listOf(
            IndexKit.One(ms, "a/one", "hutao.pth", "原神", "胡桃", gender = "女声"), IndexKit.One(ms, "a/one", "x.pth", "原神", "周杰伦", gender = "男声"),
            IndexKit.One(hf, "b/two", "y.zip", "原神", "没听过的人", gender = "男声"),
        )
        val index = IndexKit.index(rows)
        assertEquals("名单上没有的丢掉，剩下的照用", 1 to 2, index.size to index.dropped)
        assertEquals(0, index.find(SearchReader.shared.read("男声")).cards.size)
        assertEquals("也不算进作品里", listOf("原神" to 1), index.overview().works)
    }

    @Test fun whatWasSaidIsNeverBent() {
        val sister = find("温柔的御姐")
        assertTrue(sister.cards.isNotEmpty() && sister.cards.size <= SearchIndex.MOST)
        assertTrue("声线一张都不差", sister.cards.all { it.voice == "御姐" })
        assertTrue("写着温柔的在前", "温柔" in sister.cards.first().styles)
        assertTrue("不要的一张都没有", find("女声，不要萝莉").cards.none { it.voice == "萝莉" })
        assertTrue("没标男女的不算女声", find("女声").cards.all { it.gender == "女声" })
        assertEquals("说了两个，哪个都行", setOf("萝莉", "御姐"), find("萝莉或者御姐").cards.map { it.voice }.toSet())
        val english = find("原神 英语")
        assertTrue(english.cards.isNotEmpty() && english.cards.all { it.work == "原神" && "英语" in it.languages })
        val hutao = find("胡桃")
        assertTrue("几家都有，都是她", hutao.cards.map { it.source }.toSet().size > 1 && hutao.cards.all { it.character == "胡桃" && it.work == "原神" })
        assertTrue(find("胡桃", hf).cards.all { it.source == hf })
        assertTrue("拼音打的也行", find("hutao").cards.map { it.key } == hutao.cards.map { it.key })
    }

    /** 每个角色先摆一张：头几格不会全是同一个角色的好几份。 */
    @Test fun theFirstFewAreDifferentPeople() {
        for (words in listOf("御姐", "原神", "少年", "女声")) {
            val first = find(words).cards.take(LocalText.FIRST)
            assertEquals(words, LocalText.FIRST, first.map { it.character }.distinct().size)
        }
    }

    @Test fun whenNothingFitsItSaysWhichOneToDrop() {
        val none = find("胡桃 男声")
        assertEquals(0, none.cards.size)
        val (wishes, count) = checkNotNull(none.loosen)
        assertEquals("劝人去掉男声，不是去掉胡桃", listOf("男声"), wishes.map { it.value })
        assertEquals("去掉以后真有这么多", find("胡桃").found, count)
        val (either, left) = checkNotNull(find("胡桃，萝莉或者御姐").loosen)
        assertEquals("说了两个的，数的是两个都去掉", listOf("御姐", "萝莉") to find("胡桃").found, either.map { it.value }.sorted() to left)
        assertNull("只有一个条件，没得劝", find("气泡音").loosen)
    }

    @Test fun nothingIsMadeUpForWhatIsNotKnown() {
        assertEquals("没标全音域，就不说有", 0, find("全音域").cards.size)
        assertEquals("打了认不出的英文名，不拿别的凑", 0, find("someone new 温柔").cards.size)
        assertEquals("「动漫」没标", 0, find("动漫").cards.size)
        assertEquals("只说不要什么，不算说了要什么", 0, find("不要萝莉").cards.size)
        assertTrue("虚拟主播认得出是哪几部", find("虚拟主播").cards.let { it.isNotEmpty() && it.all { card -> "虚拟主播" in card.work } })
        assertTrue("歌姬认得出", find("虚拟歌姬").cards.let { it.isNotEmpty() && it.all { card -> card.work == "虚拟歌手" } })
    }

    @Test fun pointsDecideWhoComesFirst() {
        val rows = listOf(
            IndexKit.One(ms, "a/one", "1.pth", "原神", "琴", "女声", "御姐"), IndexKit.One(ms, "a/one", "2.pth", "原神", "丽莎", "女声", "御姐", listOf("慵懒")),
            IndexKit.One(hf, "b/two", "3.zip", "原神", "夜兰", "女声", "御姐", listOf("甜美")), IndexKit.One(hf, "b/two", "4.zip", "原神", "凝光", "女声", "御姐", heat = 5),
            IndexKit.One(vm, "zz1", "", "原神", "北斗", "女声", "御姐", scenes = listOf("通用对话")),
        )
        val index = IndexKit.index(rows)
        fun order(text: String) = index.find(SearchReader.shared.read(text)).cards.map { it.character }
        assertEquals("用途最重，风格其次，再看多少人用，说了少一点的垫底", listOf("北斗", "丽莎", "凝光", "琴", "夜兰"), order("慵懒的御姐，打游戏用，别太甜"))
        assertEquals("说了不要的才拿掉", setOf("凝光", "琴", "丽莎", "北斗"), order("御姐，不要甜美").toSet())
    }

    /** 都是要少一点的，也分得出谁更少。 */
    @Test fun whatIsLeastUnwantedComesFirst() {
        val index = IndexKit.index(
            listOf(
                IndexKit.One(ms, "a/one", "1.pth", "原神", "可莉", styles = listOf("元气", "可爱", "甜美"), languages = listOf("中文")),
                IndexKit.One(ms, "a/one", "2.pth", "原神", "芭芭拉", styles = listOf("元气", "可爱"), languages = listOf("中文")),
            ),
        )
        val got = index.find(SearchReader.shared.read("中文，别太元气，别太可爱，别太甜美")).cards
        assertEquals(listOf("芭芭拉", "可莉"), got.map { it.character })
    }

    /** 一个仓库里同一个角色的几份合成一张，写着有几个文件；只合条件对得上的那几个。 */
    @Test fun copiesInOneRepoAreOneCard() {
        val rows = listOf("中文", "日语", "英语").map { IndexKit.One(ms, "a/one", "$it/胡桃.pth", "原神", "胡桃", "女声", languages = listOf(it)) } + IndexKit.One(ms, "b/two", "胡桃.zip", "原神", "胡桃", "女声")
        val index = IndexKit.index(rows)
        val all = index.find(SearchReader.shared.read("胡桃")).cards
        assertEquals(listOf("a/one" to 3, "b/two" to 1), all.map { it.place to it.files })
        assertEquals(listOf("中文", "日语", "英语"), all.first().languages)
        assertNull("有好几个文件，说不出是哪一个", all.first().file)
        assertEquals("胡桃.zip", all.last().file)
        val japanese = index.find(SearchReader.shared.read("胡桃 日语")).cards.single()
        assertEquals(listOf("日语") to "日语/胡桃.pth", japanese.languages to japanese.file)
    }

    @Test fun aFileThatIsWrongAnywhereIsRefusedWhole() {
        val good = String(IndexKit.text(listOf(IndexKit.One(ms, "a/one", "1.pth", "原神", "琴"), IndexKit.One(ms, "a/one", "2.pth", "原神", "丽莎"), IndexKit.One(vm, "abc", "", "原神", "琴"))))
        assertNotNull(SearchIndex.read(good.toByteArray()))
        fun refused(why: String, bytes: ByteArray) = assertThrows(why, BadIndex::class.java) { SearchIndex.read(bytes) }
        fun changed(why: String, from: String, to: String) {
            assertTrue("$why：原文里没有「$from」", from in good)
            refused(why, good.replaceFirst(from, to).toByteArray())
        }
        changed("抬头不对", "whale-search\t1", "something\t1")
        changed("没见过的格式", "whale-search\t1", "whale-search\t2")
        changed("条数不对", "\t3\n", "\t4\n")
        changed("日期不对", "2026-12-29", "2026-13-40")
        changed("词的编号断了", "D\tc\t2", "D\tc\t3")
        changed("指着没有的角色", "1.pth\t2", "1.pth\t9")
        changed("没写是谁", "1.pth\t2", "1.pth\t0")
        changed("同一条写了两遍", "2.pth", "1.pth")
        changed("路径想跑到外面去", "1.pth", "../1.pth")
        changed("仓库名里夹着网址", "a/one", "https://a/one")
        changed("没见过的声线", "1.pth\t2\t0\t0", "1.pth\t2\t0\t99")
        changed("数字写得不规矩", "1.pth\t2", "1.pth\t02")
        changed("行太长", "1.pth", "1".repeat(2_048) + ".pth")
        changed("编号不对", "abc", "a b")
        changed("里面有回车", "琴", "琴\r")
        refused("没有结尾", good.dropLast(1).toByteArray())
        refused("空的", ByteArray(0))
        refused("不是规矩的 UTF-8", good.toByteArray().also { it[it.size - 3] = 0xff.toByte() })
        refused("带着 BOM", "\uFEFF$good".toByteArray())
        val lines = good.lines()
        refused("没按顺序排", (lines.dropLast(3) + lines[lines.size - 2] + lines[lines.size - 3] + "").joinToString("\n").toByteArray())
    }

    @Test fun theSizeLimitsAreExact() {
        fun refused(why: String, packed: ByteArray, most: Int = IndexText.MOST_BYTES) = assertThrows(why, BadIndex::class.java) { IndexText.unpack(packed, most) }
        val brim = IndexKit.stored(ByteArray(299_956))
        assertEquals(299_999, brim.size)
        assertEquals("299,999 B 收", 299_956, IndexText.unpack(brim).size)
        val over = IndexKit.stored(ByteArray(299_957))
        assertEquals(300_000, over.size)
        refused("300,000 B 不收", over)
        val some = IndexKit.pack(ByteArray(1_000) { (it % 7).toByte() })
        assertEquals(1_000, IndexText.unpack(some, most = 1_000).size)
        refused("展开多一个字节", some, most = 999)
        refused("截断的", some.copyOf(some.size - 9))
        refused("尾巴少一截", some.copyOf(some.size - 1))
        refused("后面还拖着一段", some + some)
        refused("后面多一个字节", some + 0.toByte())
        refused("校验对不上", some.copyOf().also { it[some.size - 8] = (it[some.size - 8] + 1).toByte() })
        refused("不是 gzip", ByteArray(100))
    }

    @Test fun eightThousandRowsAreTheMostItTakes() {
        val cast = CharacterNames.people.filter { it.work == "原神" }.map { it.name }
        fun rows(count: Int) = List(count) { i ->
            IndexKit.One(if (i % 2 == 0) ms else hf, "u${i % 97}/r", "$i.pth", "原神", cast[i % cast.size], SearchIndex.GENDERS[i % 3], SearchIndex.VOICES[i % 9], languages = listOf(SearchIndex.LANGUAGES[i % 5]))
        }
        val index = IndexKit.index(rows(IndexText.MOST_ROWS))
        assertEquals(IndexText.MOST_ROWS, index.size)
        val got = index.find(SearchReader.shared.read("女声 日语"))
        assertTrue(got.found > SearchIndex.MOST)
        assertEquals("最多给四十张", SearchIndex.MOST, got.cards.size)
        assertEquals("满的和不满的，算得一样对", (0 until IndexText.MOST_ROWS).filter { it % 3 == 1 && it % 5 == 1 }.map { Triple(it % 2, it % 97, it % cast.size) }.distinct().size, got.found)
        assertThrows(BadIndex::class.java) { IndexKit.index(rows(IndexText.MOST_ROWS + 1)) }
    }

    @Test fun theOverviewCountsPeopleAndRecommendsNobody() {
        val all = bundled.overview()
        assertEquals(entries.map { it[4] }.distinct().size, all.works.size)
        assertEquals("多的在前", all.works.map { it.second }.sortedDescending(), all.works.map { it.second })
        assertEquals(entries.filter { it[4] == "原神" }.map { it[3] }.distinct().size, all.works.toMap()["原神"])
        assertTrue("只看一家时，只数那一家", bundled.overview(listOf(vm)).works.sumOf { it.second } < all.works.sumOf { it.second })
    }
}
