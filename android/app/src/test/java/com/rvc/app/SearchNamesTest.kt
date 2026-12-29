/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-206：拼音、首字母、错字怎么对上名字，和真人的名字为什么一个也对不上。 */
class SearchNamesTest {
    private val names = SearchNames.shared
    private fun rows(text: String, history: List<SearchHistory.Entry> = emptyList(), edits: WishEdits = WishEdits()) = SearchSuggest.rows(SearchReader.shared.read(text, edits), names, history)
    private fun titles(text: String) = rows(text).map { it.title }

    @Test fun everyNameThatCanBeFoundHasAReading() {
        val silent = (CharacterNames.people.map { it.name } + CharacterNames.titles.map { it.label } + SearchWords.ALL.flatMap { it.chinese }).filter { NameReadings.of(it).isEmpty() }
        assertEquals("词表里加了新字，读音表也要补", emptyList<String>(), silent)
        assertEquals("多音字跟着名字走", listOf("ba", "chong", "shen", "zi"), NameReadings.of("八重神子").first())
        assertEquals(listOf(listOf("nv", "sheng")), NameReadings.of("女声"))
    }

    @Test fun threeWaysToTypeTheSameName() {
        assertEquals("一个字母不猜", emptyList<String>(), titles("h"))
        assertEquals("ht 是猜的，说明白是首字母", listOf("胡桃", "首字母", "原神"), rows("ht").first().let { listOf(it.title, it.why, it.note) })
        assertEquals("胡桃", titles("hut").first())
        assertEquals("胡桃", titles("hu tao").first())
        assertEquals("胡桃", titles("hutao").first())
        val slip = rows("胡逃").first()
        assertEquals(listOf("胡桃", "你可能想找"), listOf(slip.title, slip.why))
        assertEquals("猜的那几个下面，留一行给原话", Suggestion.Kind.RAW, rows("胡逃").last().kind)
        assertEquals("点了是换掉错的那几个字", "雷电将军 那样高冷的", rows("像雷电将君那样高冷的").first().words.removePrefix("像 "))
    }

    @Test fun soundsOfLongNamesAndVoices() {
        assertEquals("雷电将军", titles("leidianjiangjun").first())
        assertEquals("雷电将军", titles("ldjj").first())
        assertEquals("ü 打成 v 还是 u 都行", listOf("女声", "女声"), listOf("nvsheng", "nusheng").map { titles(it).first() })
        assertEquals("御姐", titles("yujie").first())
        assertEquals("原神", titles("yuanshen").first())
        assertEquals("声线排在角色前面", "御姐", titles("御").first())
        assertTrue("错一个字母也行：${titles("leidianjianjun")}", "雷电将军" in titles("leidianjianjun"))
        assertTrue("长的中文名错一个字也行：${titles("雷电大军")}", "雷电将军" in titles("雷电大军"))
        assertFalse("短的不乱猜", "胡桃" in titles("胡椒"))
    }

    @Test fun oneMistakeMeansOne() {
        for ((a, b) in listOf("hutao" to "hutoa", "hutao" to "huta", "hutao" to "huttao", "hutao" to "hutai")) assertTrue("$a $b", SearchNames.oneApart(a, b) && SearchNames.oneApart(b, a))
        for ((a, b) in listOf("hutao" to "hut", "hutao" to "tuhao", "hutao" to "hotai", "ab" to "cd")) assertFalse("$a $b", SearchNames.oneApart(a, b))
    }

    @Test fun neverMoreThanSixAndNeverThreeOfAKind() {
        val past = listOf("御姐 温柔", "御姐 唱歌", "御姐 高冷").map { SearchHistory.Entry(it, 0L) }
        for (typed in listOf("御", "a", "ma", "l", "k", "xi", "女", "wu", "s", "guang")) {
            val rows = rows(typed, past)
            assertTrue("$typed：${rows.size}", rows.size <= SearchSuggest.MOST)
            assertTrue(typed, rows.groupBy { it.kind }.all { (kind, list) -> list.size <= if (kind == Suggestion.Kind.HISTORY) 2 else 3 })
            assertEquals("$typed 没有重复的", rows.size, rows.map { it.key }.distinct().size)
        }
        assertEquals("搜过的最多两条", 2, rows("御", past).count { it.kind == Suggestion.Kind.HISTORY })
    }

    @Test fun sameNameInTwoWorksIsTwoRows() {
        val lucy = rows("露西").filter { it.title == "露西" }
        assertEquals(setOf("绝区零", "重返未来：1999"), lucy.mapNotNull { it.note }.toSet())
        assertEquals("说了作品，那一部的在前", "重返未来：1999", rows("重返未来 露").first { it.title == "露西" }.note)
    }

    // ===== 真人隔离。R 是真人，U 是说不清是谁的，F 是虚构角色，名字都是编的。 =====

    private val fake = object : RealNames {
        override fun realAt(text: String, at: Int): Int = listOf("甲真人乙", "双名").firstOrNull { text.startsWith(it, at) }?.length ?: 0
        override fun isReal(latin: String, alone: Boolean): Boolean = latin == "realperson" || (alone && latin == "rory")
    }
    private val f = listOf(CharacterNames.Person("芙宁娜", "原神", listOf("fake one"), listOf("fake one")), CharacterNames.Person("双名", "原神", listOf("two names"), listOf("two names")))
    private val apart = SearchReader(people = f, nicknames = emptyMap(), real = fake)
    private val index = SearchNames(people = f, nicknames = emptyMap(), typos = "")

    @Test fun aRealNameStopsTheSearchAndSuggestsNothing() {
        for (typed in listOf("甲真人乙", "像甲真人乙那样温柔的", "Real Person", "real-person 唱歌", "rory")) {
            val read = apart.read(typed)
            assertTrue(typed, read.real)
            assertEquals("$typed：一条建议都没有", emptyList<Suggestion>(), SearchSuggest.rows(read, index, listOf(SearchHistory.Entry(typed, 0L))))
            assertEquals("$typed：不留在没认出来的里面，免得被带出去", emptyList<Leftover>(), read.left)
            assertEquals(SearchText.REAL, SearchText.stop(read, raw = false))
            assertEquals("照原话搜也不行", SearchText.REAL, SearchText.stop(read, raw = true))
        }
        assertEquals("别的条件还认得", "温柔", apart.read("像甲真人乙那样温柔的").wishes.single().value)
        assertFalse("谁都能叫的英文名，夹在话里不算", apart.read("rory 唱歌").real)
    }

    @Test fun whoIsUnclearIsNeverGuessedAt() {
        for (typed in listOf("说不清的谁", "unclear one", "jzry", "jiazhenrenyi", "realpersom", "甲真人丙")) {
            val rows = SearchSuggest.rows(apart.read(typed), index, emptyList())
            assertTrue("$typed：$rows", rows.none { it.kind == Suggestion.Kind.PERSON })
        }
        assertEquals("虚构的照常", "芙宁娜", SearchSuggest.rows(apart.read("funingna"), index, emptyList()).first().title)
        assertEquals("真人和角色重名：拦下来", true, apart.read("双名").real)
    }

    /** 词表里每一个真人的每一种写法都试一遍：拆出来就拦下，没有联想，名字和拼音也查不到人。读源码只是为了拿到这份名单，应用里没有哪里给得出它。 */
    @Test fun noRealPersonInTheTableCanBeFound() {
        val source = java.io.File("src/main/java/com/rvc/app/CharacterNames.kt").readText().replace("\r\n", "\n")
        val entries = listOf("\"K-pop\"", "\"真人声音\"").flatMap { label ->
            val block = source.substringAfter("$label, ").substringBefore("asks = false")
            Regex("\"([^\"]*)\"").findAll(block).drop(1).joinToString("") { it.groupValues[1] }.split('|').filter { '=' in it }
        }
        assertTrue("读到 ${entries.size} 个", entries.size > 60)
        val known = CharacterNames.people.map { it.name }.toSet()
        for (entry in entries) {
            val chinese = entry.substringBefore('=').removePrefix("?")
            assertFalse(chinese, chinese in known)
            for (written in (listOf(chinese) + entry.substringAfter('=').split(',').map { it.removePrefix("?") }).filter { it.length > 1 }) {
                val read = SearchReader.shared.read(written)
                assertTrue(written, read.real)
                assertTrue(written, SearchSuggest.rows(read, names, emptyList()).isEmpty())
                assertTrue("$written 查不到人", names.find(written).none { it.reach == Reach.NAME || it.reach == Reach.ALIAS || it.reach == Reach.SOUND && it.target.value == chinese })
            }
        }
    }
}
