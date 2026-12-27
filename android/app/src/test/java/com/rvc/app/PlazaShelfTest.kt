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

    @Test fun nowhereToWriteIsReportedNotThrown() {
        root.mkdirs()
        File(root, "data").writeText("占住了")
        assertFalse(shelf.keepStars(listOf(bare)))
        File(root, "lists").writeText("占住了")
        shelf.keep(query, PlazaHeld(results(), clock))
        assertNull(shelf.list(query))
    }
}
