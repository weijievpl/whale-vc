/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ModelScopeCatalog.Input
import com.rvc.app.ModelScopeCatalog.SortBy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/** 魔搭搜索：排序、直达、翻页和卡片上的字。样本字段照 2026-12-25 实测的接口返回写。 */
class CommunitySearchTest {

    private fun item(owner: String, name: String) = JSONObject().put("Path", owner).put("Name", name)

    private fun page(total: Long?, vararg items: JSONObject): ModelScopeCatalog.SearchResult {
        val model = JSONObject().put("Models", JSONArray(items.toList()))
        if (total != null) model.put("TotalCount", total)
        return ModelScopeCatalog.parseSearchResponse(JSONObject().put("Code", 200).put("Data", JSONObject().put("Model", model)).toString())
    }

    private fun card(owner: String = "a", name: String = "b", edit: JSONObject.() -> Unit = {}) = page(1, item(owner, name).apply(edit)).models.single()

    // ---- 排序 ----

    @Test fun eachSortIsSentTheWayTheSiteSpellsIt() {
        val sent = SortBy.entries.associate { it.label to JSONObject(ModelScopeCatalog.searchRequest("派蒙", page = 3, sort = it).jsonBody) }
        assertEquals(
            mapOf("最多下载" to "DownloadsCount", "最多收藏" to "StarsCount", "最新更新" to "GmtModified", "综合" to "Default"),
            sent.mapValues { it.value.getString("SortBy") },
        )
        assertEquals("默认的排在第一个", SortBy.DOWNLOADS, SortBy.entries.first())
        sent.values.forEach {
            assertEquals("换排序不影响词和页码", "派蒙", it.getString("Name"))
            assertEquals(3, it.getInt("PageNumber"))
        }
    }

    // ---- 粘贴链接、直接写仓库名 ----

    @Test fun aPastedLinkOpensThatRepoWhateverIsAroundIt() {
        val wanted = Input.Repo("aihobbyist", "RVC_Model.Collection-2", fromLink = true)
        for (text in listOf(
            "https://www.modelscope.cn/models/aihobbyist/RVC_Model.Collection-2",
            "https://modelscope.cn/models/aihobbyist/RVC_Model.Collection-2/",
            "http://www.modelscope.cn/models/aihobbyist/RVC_Model.Collection-2/files",
            "https://www.modelscope.cn/models/aihobbyist/RVC_Model.Collection-2/tree/master/40k",
            "https://www.modelscope.cn/models/aihobbyist/RVC_Model.Collection-2?from=share#files",
            "modelscope.cn/models/aihobbyist/RVC_Model.Collection-2",
            "HTTPS://WWW.MODELSCOPE.CN/models/aihobbyist/RVC_Model.Collection-2",
            "  看看这个音色：https://www.modelscope.cn/models/aihobbyist/RVC_Model.Collection-2，很好听 ",
            "推荐 https://www.modelscope.cn/models/aihobbyist/RVC_Model.Collection-2.",
        )) assertEquals(text, wanted, ModelScopeCatalog.readInput(text))
    }

    @Test fun ownerSlashRepoGoesStraightThereAndPlainWordsDoNot() {
        assertEquals(Input.Repo("seed200", "MYSIR_DFY_YU1", fromLink = false), ModelScopeCatalog.readInput(" seed200/MYSIR_DFY_YU1 "))
        for (words in listOf("RVC", "派蒙", "原神/派蒙", "a/b/c", "a /b", "/a", "a/", "../b", "a/..", "a/.", "hatsune miku", "v2.0")) {
            assertEquals(words, Input.Words(words), ModelScopeCatalog.readInput(words))
        }
    }

    @Test fun linksThatAreNotModelPagesAreCalledOut() {
        for (link in listOf(
            "https://huggingface.co/lj1995/VoiceConversionWebUI",
            "https://www.modelscope.cn/datasets/a/b",
            "https://www.modelscope.cn/models/onlyowner",
            "https://www.modelscope.cn/models/a/..",
            "https://modelscope.cn.evil.example/models/a/b",
            "https://notmodelscope.cn/models/a/b",
            "https://evil.example/modelscope.cn/models/a/b",
            "https://user@modelscope.cn/models/a/b",
            "www.modelscope.cn",
        )) assertEquals(link, Input.BadLink, ModelScopeCatalog.readInput(link))
    }

    @Test fun theRepoFoundByNameLooksLikeOneFromSearch() {
        val data = item("aihobbyist", "RVC_Model_Collection").put("ChineseName", "RVC模型合集").put("CreatedBy", "baicai1145")
            .put("Downloads", 784).put("Stars", 69).put("LastUpdatedTime", 1782616973L).put("License", "").put("Id", 1)
        val found = ModelScopeCatalog.parseRepoInfo(JSONObject().put("Code", 200).put("Data", data).put("Success", true).toString())!!
        assertEquals(page(1, data).models.single(), found)
        assertEquals("aihobbyist/RVC_Model_Collection", found.repoId)
        assertEquals("https://modelscope.cn/api/v1/models/aihobbyist/RVC_Model_Collection", ModelScopeCatalog.repoInfoUrl(found.namespace, found.name))
        assertNull(ModelScopeCatalog.parseRepoInfo("""{"Code":10010205001,"Message":"record not found","Success":false}"""))
        assertNull(ModelScopeCatalog.parseRepoInfo("<html>"))
        assertTrue(runCatching { ModelScopeCatalog.repoInfoUrl("a", "../b") }.isFailure)
    }

    // ---- 翻页 ----

    private fun full(from: Int, total: Long?) = page(total, *Array(20) { item("u", "m${from + it}") })

    @Test fun pagesAddUpAndStopExactlyAtTheTotal() {
        val one = CommunityPage().plus(full(0, 40))
        assertEquals(20, one.cards.size)
        assertEquals(40L, one.total)
        assertTrue(one.more)
        val two = one.plus(full(20, 40))
        assertEquals((0 until 40).map { "u/m$it" }, two.cards.map { it.repoId })
        assertFalse("正好 40 个，两页就完了", two.more)
        assertTrue("多一个就还有第三页", one.plus(full(20, 41)).more)
        val last = two.copy(more = true, total = 41).plus(page(41, item("u", "m40")))
        assertEquals(3, last.page)
        assertFalse(last.more)
    }

    @Test fun aRepoThatMovedBetweenPagesShowsOnce() {
        val two = CommunityPage().plus(full(0, 60)).plus(full(19, 60))
        assertEquals(39, two.cards.size)
        assertEquals(two.cards.size, two.cards.map { it.repoId }.toSet().size)
        assertTrue("重复的不算到底", two.more)
    }

    @Test fun withoutATotalAShortOrEmptyPageIsTheEnd() {
        val one = CommunityPage().plus(full(0, null))
        assertNull(one.total)
        assertTrue(one.more)
        assertFalse(one.plus(page(null, item("u", "x"))).more)
        assertFalse(one.plus(page(null)).more)
        assertFalse("总数说还有，却一条都不给，也得停", CommunityPage().plus(full(0, 100)).plus(page(100)).more)
        assertFalse("不会翻到请求不收的页码", CommunityPage(page = CommunityPage.LAST_PAGE - 1).plus(full(0, 9_999_999)).more)
    }

    @Test fun nothingFoundIsNotTheSameAsNotUnderstood() {
        val none = page(0)
        assertFalse(none.failed)
        assertEquals(CommunityPage(page = 1, total = 0), CommunityPage().plus(none))
        assertTrue(ModelScopeCatalog.parseSearchResponse("<html>").failed)
        val partly = page(2, item("u", "good"), item("..", "bad"))
        assertFalse(partly.failed)
        assertEquals("没读懂的也算对方给过", 2, partly.received)
    }

    // ---- 卡片 ----

    @Test fun cardsShowCountsDateAndLicence() {
        val card = card { put("Downloads", 13992).put("Stars", 41).put("LastUpdatedTime", 1711714611L).put("License", "Apache License 2.0") }
        assertEquals("下载 1.3 万 · 收藏 41", CommunityCardText.stats(card))
        assertEquals("2024-03-29 更新", CommunityCardText.updated(card, ZoneOffset.UTC))
        assertEquals("许可：Apache License 2.0", CommunityCardText.license(card))
        assertEquals(listOf("0", "9999", "1 万", "12 万", "3248.9 万"), listOf(0L, 9_999L, 10_000L, 120_400L, 32_489_999L).map(CommunityCardText::count))
    }

    @Test fun whatTheSiteLeavesOutIsNotInvented() {
        val bare = card { put("LastUpdatedTime", -62135596800L).put("License", "") }
        assertEquals("没有下载数据", CommunityCardText.stats(bare))
        assertEquals("更新时间没写明", CommunityCardText.updated(bare))
        assertEquals("许可：没写明，请自己确认", CommunityCardText.license(bare))
        assertEquals("下载 0", CommunityCardText.stats(card { put("Downloads", 0) }))
        assertEquals("许可：其他，见仓库说明", CommunityCardText.license(card { put("License", "other") }))
    }
}
