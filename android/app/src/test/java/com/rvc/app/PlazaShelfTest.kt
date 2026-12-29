/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 收藏和搜过的列表存进手机、再读出来：一样不差；被改坏的、过期的、写到一半的都不会带出来。 */
class PlazaShelfTest {
    private val root = Files.createTempDirectory("plaza").toFile()
    private val stars = File(root, "data/stars.json")
    private val lists = File(root, "lists")
    private var clock = 1_800_000_000_000L
    private val shelf = PlazaShelf({ stars }, { lists }) { clock }

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    private val rich = ModelScopeCatalog.ModelCard(
        repoId = "alice/voices", name = "voices", namespace = "alice", author = "爱丽丝", downloads = 12, likes = 3, description = "说明",
        tags = listOf("rvc", "anime"), license = "mit", modelUrl = "https://huggingface.co/alice/voices", displayName = "合集", updatedAtSec = 1_797_143_859L,
        avatarUrl = "https://huggingface.co/api/users/alice/avatar", source = CommunitySource.HUGGINGFACE, needsAccount = true,
        inside = setOf(ModelScopeCatalog.FileKind.PTH, ModelScopeCatalog.FileKind.ZIP), bytes = 60_000_000L,
    )
    private val bare = ModelScopeCatalog.ModelCard("bob/b", "b", "bob", null, null, null, null, emptyList(), null, "https://modelscope.cn/models/bob/b")
    private val query = PlazaQuery.FIRST

    private fun results(): CommunityResults {
        val here = CommunityLane(CommunitySource.MODELSCOPE, "RVC")
        val there = CommunityLane(CommunitySource.HUGGINGFACE, "rvc")
        return CommunityResults(
            cards = listOf(rich, bare),
            lanes = linkedMapOf(
                here to CommunityPage(listOf(bare), page = 2, total = 45, more = true),
                there to CommunityPage(listOf(rich), page = 1, more = true, cursor = "M%3D", asked = setOf("L")),
            ),
            issues = mapOf(here to "timeout"),
        )
    }

    @Test fun aListComesBackExactlyAsItWas() {
        val held = PlazaHeld(results(), clock)
        shelf.keep(query, held)
        assertEquals(held, shelf.list(query))
        assertEquals("往后翻还是接着问", held.results.due, shelf.list(query)!!.results.due)
        assertNull("换了排序是另一份", shelf.list(query.copy(sort = ModelScopeCatalog.SortBy.UPDATED)))
        assertNull(shelf.list(query.copy(source = CommunitySource.MODELSCOPE)))
        assertNull(shelf.list(query.copy(words = "女声")))
    }

    /** 从手机里读回来的那份接着往后翻，也还照搜的那一类排。 */
    @Test fun aListRemembersWhatWasBeingLookedFor() {
        val full = query.copy(words = "全音域")
        shelf.keep(full, PlazaHeld(results(), clock))
        assertEquals(CommunityWords.aim("全音域"), shelf.list(full)!!.results.aim)
        assertEquals("上面那行也还在", "已优先展示", CommunityCardText.scene(shelf.list(full)!!.results)?.take(5))
    }

    @Test fun starsKeepTheirOrder() {
        assertEquals(emptyList<Any>(), shelf.stars())
        assertTrue(shelf.keepStars(listOf(bare, rich)))
        assertEquals(listOf(bare, rich), shelf.stars())
        assertTrue(shelf.keepStars(listOf(rich)))
        assertEquals(listOf(rich), shelf.stars())
        assertEquals("写的时候用的那份不留下", listOf("stars.json"), stars.parentFile!!.list()!!.toList())
    }

    @Test fun oneBadEntryDoesNotTakeTheOthersWithIt() {
        shelf.keepStars(listOf(rich, bare))
        val saved = JSONObject(stars.readText())
        val good = saved.getJSONArray("cards").getJSONObject(1)
        fun broken(edit: JSONObject.() -> Unit) = JSONObject(good.toString()).apply(edit)
        saved.put("cards", JSONArray(listOf(
            broken { put("id", "../b") }, broken { put("id", "onlyname") }, broken { put("url", "https://evil.example/a") }, broken { put("url", "http://modelscope.cn/models/a/b") },
            broken { put("src", "NOWHERE") }, "不是对象", good,
        )))
        stars.writeText(saved.toString())
        assertEquals(listOf(bare), shelf.stars())
        saved.put("cards", JSONArray(listOf(broken { put("face", "https://evil.example/me.png") })))
        stars.writeText(saved.toString())
        assertNull("头像地址也得是名单里的", shelf.stars().single().avatarUrl)
        for (text in listOf("", "{", "[]", "<html>")) {
            stars.writeText(text)
            assertEquals(text, emptyList<Any>(), shelf.stars())
        }
    }

    @Test fun aWeekOldListIsThrownAway() {
        shelf.keep(query, PlazaHeld(results(), clock))
        clock += PlazaShelf.EXPIRE_MS - 1
        assertTrue(shelf.list(query) != null)
        clock += 1
        assertNull(shelf.list(query))
        assertEquals("文件也不留", 0, lists.list()!!.size)
        shelf.keep(query, PlazaHeld(results(), clock + 60_000))
        assertNull("手机时间往回拨过的，也不当新的用", shelf.list(query))
    }

    @Test fun onlySoManyListsAreKept() {
        for (i in 0 until PlazaShelf.MAX_LISTS + 6) {
            shelf.keep(query.copy(words = "词$i"), PlazaHeld(results(), clock))
            lists.listFiles()!!.filter { it.lastModified() > 1_000_000_000_000L }.forEach { it.setLastModified(1_000_000L + i * 1_000L) }
        }
        assertEquals(PlazaShelf.MAX_LISTS, lists.list()!!.size)
        assertNull("最早存的先丢", shelf.list(query.copy(words = "词0")))
        assertTrue(shelf.list(query.copy(words = "词${PlazaShelf.MAX_LISTS + 5}")) != null)
    }

    /** 一份写不下的旧收藏：每一条都带着又长又多的标签，像早先的版本那样照直写出来。 */
    private fun heavy(count: Int): String = JSONObject().put("cards", JSONArray((0 until count).map { i ->
        JSONObject().put("src", "MODELSCOPE").put("id", "u/r$i").put("name", "r$i").put("url", "https://modelscope.cn/models/u/r$i").put("intro", "说".repeat(600))
            .put("tags", JSONArray((0 until 20).map { "$it" + "标".repeat(154) }))
    })).toString()

    private fun aside() = stars.parentFile!!.listFiles { file -> file.name.endsWith(".bak") }!!.sortedBy { it.name }

    @Test fun aFileTooBigToReadIsReadPieceByPieceAndKept() {
        stars.parentFile!!.mkdirs()
        stars.writeText(heavy(190))
        assertTrue("真的超过了", stars.length() > PlazaShelf.MAX_BYTES)
        val original = stars.readBytes()
        val found = shelf.stars()
        assertEquals((0 until 190).map { "u/r$it" }, found.map { it.repoId })
        assertEquals("捡回来的连简介都在", "说".repeat(600), found.last().description)
        assertFalse(shelf.starsWhole)
        assertTrue("只读不写，原件一个字节都不动", original.contentEquals(stars.readBytes()) && aside().isEmpty())
        assertTrue(shelf.keepStars(listOf(rich) + found))
        assertTrue(shelf.starsWhole && stars.length() <= PlazaShelf.MAX_BYTES)
        assertTrue("写新的之前，原件先抄了一份", original.contentEquals(aside().single().readBytes()))
        assertEquals(listOf(rich.key) + found.map { it.key }, PlazaShelf({ stars }, { lists }).stars().map { it.key })
    }

    @Test fun aBrokenFileGivesBackEveryEntryStillWhole() {
        val names = { shelf.stars().map { it.repoId } }
        stars.parentFile!!.mkdirs()
        val whole = heavy(3)
        fun at(i: Int) = whole.indexOf("\"id\":\"u/r$i\"").also { check(it > 0) }
        // 断在最后一条中间：前面的都在；最后一条的名字还认不认得出，要看断在哪。
        stars.writeText(whole.substring(0, whole.length - 60))
        assertEquals(listOf("u/r0", "u/r1"), names().take(2))
        // 开头没了，第一条跟着没了，后面的不受连累。
        stars.writeText(whole.substring(at(0) + 6))
        assertEquals(listOf("u/r1", "u/r2"), names().takeLast(2))
        // 中间坏了一块，正好从一段字的半截接上：坏的那条不要了，后面的照样认得。
        val hurt = whole.indexOf("说", whole.lastIndexOf('{', at(1)))
        stars.writeText(whole.replaceRange(hurt + 5, hurt + 300, "\u0000".repeat(700)))
        assertEquals("u/r0" to "u/r2", names().first() to names().last())
        // 断电后尾巴常常是一片零。
        stars.writeText(whole.substring(0, at(2)) + "\u0000".repeat(5_000))
        assertEquals(listOf("u/r0", "u/r1"), names().take(2))
        assertFalse(shelf.starsWhole)
        // 只剩来源和名字，也够找回这个仓库。
        stars.writeText("""{"cards":[{"src":"HUGGINGFACE","id":"alice/voices","intro":"断在""" + "这里")
        shelf.stars().single().let {
            assertEquals("HUGGINGFACE:alice/voices", it.key)
            assertEquals("https://huggingface.co/alice/voices", it.modelUrl)
        }
    }

    @Test fun anUnreadableFileIsNeverWrittenOverUntilACopyExists() {
        stars.parentFile!!.mkdirs()
        for ((round, text) in listOf("<html>", "{}", "{\"cards\":[{\"src\":\"NEXT_YEAR\",\"id\":\"a/b\"}]}", "x".repeat(3_000_000)).withIndex()) {
            stars.writeText(text)
            stars.setLastModified(1_700_000_000_000L + round * 10_000L)
            val again = PlazaShelf({ stars }, { lists })
            // 没先读过就直接存，也得先看一眼原来的。
            assertTrue(again.keepStars(listOf(bare)))
            assertEquals(text, aside().last().readText())
            assertEquals(listOf(bare), again.stars())
            assertTrue(again.starsWhole)
        }
        assertEquals("只留最近两份", 2, aside().size)
        stars.writeText("坏的")
        stars.setLastModified(1_800_000_000_000L)
        File(stars.path + ".1800000000000.bak.part/x").mkdirs()
        val stuck = PlazaShelf({ stars }, { lists })
        assertFalse("抄不出来就不写", stuck.keepStars(listOf(bare)))
        assertEquals("坏的", stars.readText())
    }

    @Test fun noFileAndAnEmptyListAreNotDamage() {
        assertTrue(shelf.starsWhole)
        assertTrue(shelf.keepStars(emptyList()))
        assertEquals(emptyList<Any>(), shelf.stars())
        assertTrue(shelf.starsWhole)
        assertTrue(shelf.keepStars(listOf(bare)))
        assertTrue("好好的文件，不用备份", aside().isEmpty())
    }

    @Test fun aListTooBigToReadBackIsNotWritten() {
        val small = PlazaHeld(results(), clock)
        shelf.keep(query, small)
        val many = (0 until 200).map { bare.copy(repoId = "bob/b$it", modelUrl = "https://modelscope.cn/models/bob/b$it", tags = List(20) { "标".repeat(200) }) }
        val lane = CommunityLane(CommunitySource.MODELSCOPE, "RVC")
        shelf.keep(query, PlazaHeld(CommunityResults(many, linkedMapOf(lane to CommunityPage(many, page = 10, more = true))), clock))
        assertEquals("少翻几页时存的那份还在，还能接着翻", small, shelf.list(query))
        assertTrue(lists.listFiles()!!.all { it.length() <= PlazaShelf.MAX_BYTES })
    }

    @Test fun aRepeatedEntryInASavedListComesBackOnce() {
        shelf.keep(query, PlazaHeld(results(), clock))
        val file = lists.listFiles()!!.single()
        val saved = JSONObject(file.readText())
        val cards = saved.getJSONArray("cards")
        repeat(2) { cards.put(cards.getJSONObject(0)) }
        val keys = saved.getJSONArray("lanes").getJSONObject(0).getJSONArray("keys")
        keys.put(keys.getString(0))
        file.writeText(saved.toString())
        assertEquals(PlazaHeld(results(), clock), shelf.list(query))
    }

    @Test fun nowhereToWriteIsReportedNotThrown() {
        root.mkdirs()
        File(root, "data").writeText("占住了")
        assertFalse(shelf.keepStars(listOf(bare)))
        File(root, "lists").writeText("占住了")
        shelf.keep(query, PlazaHeld(results(), clock))
        assertNull(shelf.list(query))
    }
}
