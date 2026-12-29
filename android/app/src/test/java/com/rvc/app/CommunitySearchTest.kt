/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ModelScopeCatalog.Input
import com.rvc.app.ModelScopeCatalog.SortBy
import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/** 社区广场：常用词、两家几路合着搜、排序、直达、翻页和卡片上的字。样本字段照 2026-12-25 实测的接口返回写。 */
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
        val wanted = Input.Repo("aihobbyist", "RVC_Model.Collection-2", link = CommunitySource.MODELSCOPE)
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
        val there = wanted.copy(link = CommunitySource.HUGGINGFACE)
        for (text in listOf(
            "https://huggingface.co/aihobbyist/RVC_Model.Collection-2",
            "http://www.huggingface.co/aihobbyist/RVC_Model.Collection-2/",
            "https://huggingface.co/aihobbyist/RVC_Model.Collection-2/tree/main/40k",
            "https://huggingface.co/aihobbyist/RVC_Model.Collection-2/resolve/main/a.pth?download=true",
            "https://hf-mirror.com/aihobbyist/RVC_Model.Collection-2#files",
            "hf.co/aihobbyist/RVC_Model.Collection-2",
            "  这个也行：https://huggingface.co/aihobbyist/RVC_Model.Collection-2，英文的 ",
        )) assertEquals(text, there, ModelScopeCatalog.readInput(text))
    }

    @Test fun ownerSlashRepoGoesStraightThereAndPlainWordsDoNot() {
        assertEquals(Input.Repo("seed200", "MYSIR_DFY_YU1", link = null), ModelScopeCatalog.readInput(" seed200/MYSIR_DFY_YU1 "))
        for (words in listOf("RVC", "派蒙", "原神/派蒙", "a/b/c", "a /b", "/a", "a/", "../b", "a/..", "a/.", "hatsune miku", "v2.0")) {
            assertEquals(words, Input.Words(words), ModelScopeCatalog.readInput(words))
        }
    }

    @Test fun linksThatAreNotModelPagesAreCalledOut() {
        for (link in listOf(
            "https://huggingface.co/datasets/a/b",
            "https://huggingface.co/spaces/a/b",
            "https://huggingface.co/api/models/a/b",
            "https://huggingface.co/onlyowner",
            "https://huggingface.co/a/..",
            "https://huggingface.co.evil.example/a/b",
            "https://nothuggingface.co/a/b",
            "https://evil.example/huggingface.co/a/b",
            "https://user@hf-mirror.com/a/b",
            "huggingface.co",
            "https://github.com/a/b",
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

    @Test fun aSiteThatKeepsHandingBackTheSamePageIsLetGo() {
        fun answer(next: String, vararg names: String) =
            ModelScopeCatalog.SearchResult(names.map { card("u", it) }, emptyList(), received = names.size, next = next, last = false)
        val one = CommunityPage().plus(answer("甲", "a", "b"))
        assertTrue("头一次给的记号，还没问过", one.more)
        val two = one.plus(answer("甲", "a", "b"))
        assertEquals(2, two.cards.size)
        assertFalse("同一个记号、同一批东西：再点也是原地打转", two.more)
        assertTrue("记号没变但有新的，接着翻", one.plus(answer("甲", "b", "c")).more)
        val round = one.plus(answer("乙", "c")).plus(answer("甲", "a", "c"))
        assertFalse("绕了一圈回到问过的地方，也算到底", round.more)
        assertTrue("一张新的都没有，但记号是新的，后面可能还有", one.plus(answer("乙", "a")).more)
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

    // ---- 常用词、几路合着搜 ----

    private fun lane(phrase: String) = CommunityLane(CommunitySource.MODELSCOPE, phrase)
    private fun results(vararg phrases: String) = CommunityResults.of(phrases.map(::lane))
    private fun counted(name: String, downloads: Long?, likes: Long? = null, day: Long? = null) = card("u", name) {
        downloads?.let { put("Downloads", it) }; likes?.let { put("Stars", it) }; day?.let { put("LastUpdatedTime", it * 86_400) }
    }
    private fun found(vararg cards: ModelScopeCatalog.ModelCard, total: Long? = cards.size.toLong()) =
        ModelScopeCatalog.SearchResult(cards.toList(), emptyList(), total, cards.size)
    private val broken = ModelScopeCatalog.SearchResult(emptyList(), listOf("ModelScope请求失败（HTTP 500）"))

    @Test fun everyTopicAsksForRvcVoicesNotSpeechModels() {
        assertEquals(listOf("全部 RVC", "通用对话", "唱歌翻唱", "虚拟歌姬", "女声", "男声", "动漫", "游戏"), CommunityTopic.entries.map { it.label })
        for (topic in CommunityTopic.entries) {
            for (source in CommunitySource.entries) {
                val asked = topic.asked(source)
                assertEquals("自己打这个词和点胶囊是一回事", asked.map { CommunityLane(source, it) }, CommunityTopic.lanes(" ${topic.word} ", listOf(source)))
                // VoiceModels 只收 RVC，名字里未必连着写，见 [VoiceModelsPlazaTest]。
                assertTrue("${topic.label}：每一句都带着 RVC", asked.isNotEmpty() && (source == CommunitySource.VOICE_MODELS || asked.all { it.startsWith("rvc", ignoreCase = true) }))
                assertTrue("都是普通的搜索词，不是哪个仓库", asked.all { ModelScopeCatalog.readInput(it) is Input.Words })
            }
            assertTrue("中文在 HuggingFace 上一个也搜不到，不白问", topic.asked(CommunitySource.HUGGINGFACE).all { words -> words.all { it.code < 128 } })
            assertEquals(topic, CommunityTopic.of(topic.word))
        }
        assertEquals(CommunityTopic.ALL, CommunityTopic.of("rvc"))
        assertEquals("别的词原样去搜，两家各一路；VoiceModels 上没有中文名字，不去问", listOf(CommunitySource.MODELSCOPE, CommunitySource.HUGGINGFACE).map { CommunityLane(it, "女声 老王") }, CommunityTopic.lanes("女声 老王", CommunitySource.entries))
        assertNull("粘贴了链接，一颗都不亮", CommunityTopic.of("https://www.modelscope.cn/models/a/b"))
        assertNull(CommunityTopic.of(null))
    }

    @Test fun severalAnswersBecomeOneListInTheChosenOrder() {
        val a = listOf(counted("a1", 900, 1, 5), counted("a2", 30, 9, 1))
        val b = listOf(counted("b1", 500, 7, 9), counted("b2", null, null, null))
        fun order(sort: SortBy) = CommunityResults.merge(listOf(a, b), sort).map { it.name }
        assertEquals(listOf("a1", "b1", "a2", "b2"), order(SortBy.DOWNLOADS))
        assertEquals("一路里面自己的先后不动", listOf("b1", "a1", "a2", "b2"), order(SortBy.STARS))
        assertEquals(listOf("b1", "a1", "a2", "b2"), order(SortBy.UPDATED))
        assertEquals("综合没有能比的数，轮着来", listOf("a1", "b1", "a2", "b2"), order(SortBy.OVERALL))
        assertEquals("短的那路完了，长的接着", listOf("a1", "b1", "b2"), CommunityResults.merge(listOf(a.take(1), b, emptyList()), SortBy.OVERALL).map { it.name })
    }

    @Test fun oneSilentQuestionDoesNotHoldBackTheOthers() = runBlocking {
        val asked = Collections.synchronizedList(ArrayList<Pair<String, Int>>())
        val start = results("RVC 女声", "rvc female", "rvc girl")
        val got = start.next(SortBy.DOWNLOADS) { (lane, page) ->
            asked += lane.phrase to page
            when (lane.phrase) {
                "RVC 女声" -> error("timeout")
                "rvc female" -> found(counted("x", 5), counted("same", 3))
                else -> found(counted("same", 3), counted("y", 1))
            }
        }
        assertEquals(setOf("RVC 女声" to 1, "rvc female" to 1, "rvc girl" to 1), asked.toSet())
        assertEquals("两路都搜到的只摆一次", listOf("x", "same", "y"), got.cards.map { it.name })
        assertEquals(mapOf(lane("RVC 女声") to "timeout"), got.issues)
        assertNull("还有一路没答上来，说不准一共几个", got.total)
        assertEquals("先列出 3 个，往下还有", CommunityCardText.found(got, searching = false))
        asked.clear()
        val again = got.next(SortBy.DOWNLOADS) { (lane, page) -> asked += lane.phrase to page; found(counted("late", 99)) }
        assertEquals("再来一次只问没答上来的那一路，还是第一页", listOf("RVC 女声" to 1), asked.toList())
        assertEquals("已经摆出来的不挪位置", listOf("x", "same", "y", "late"), again.cards.map { it.name })
        assertTrue(again.issues.isEmpty() && !again.more)
        assertEquals("共 4 个搜索结果", CommunityCardText.found(again, searching = false))
    }

    @Test fun theQuestionsGoOutTogether() = runBlocking {
        val second = CompletableDeferred<Unit>()
        val got = withTimeout(5_000) {
            results("a", "b").next(SortBy.DOWNLOADS) { (lane) ->
                if (lane.phrase == "a") second.await() else second.complete(Unit)
                found(counted(lane.phrase, 1))
            }
        }
        assertEquals("排队问的话，第一路永远等不到第二路", 2, got.cards.size)
    }

    @Test fun anAbandonedSearchStopsAskingOnEveryLane() = runBlocking {
        val open = Collections.synchronizedSet(HashSet<String>())
        val parts = ArrayList<CommunityResults>()
        val job = launch(Dispatchers.Default) {
            results("a", "b", "c").next(SortBy.DOWNLOADS, patienceMs = 60_000, early = { parts += it }) { (lane) ->
                open += lane.phrase
                try {
                    awaitCancellation()
                } finally {
                    open -= lane.phrase
                }
            }
        }
        withTimeout(5_000) { while (open.size < 3) delay(5) }
        withTimeout(5_000) { job.cancelAndJoin() }
        assertTrue("换了词，旧的几路全都收住：$open", open.isEmpty())
        assertTrue("也不再交出东西来", parts.isEmpty())
    }

    @Test fun turningThePageAsksOnlyWhereThereIsMore() = runBlocking {
        val first = results("long", "short").next(SortBy.DOWNLOADS) { (lane) -> if (lane.phrase == "long") full(0, 45) else found(counted("s", 1)) }
        assertEquals(listOf(CommunityAsk(lane("long"), 2)), first.due)
        assertFalse(first.turned)
        val second = first.next(SortBy.DOWNLOADS) { broken }
        assertEquals("没翻成就停在原处", first.cards, second.cards)
        assertEquals("还能再点一次", listOf(CommunityAsk(lane("long"), 2)), second.due)
        val third = second.next(SortBy.DOWNLOADS) { (_, page) -> full(20 * (page - 1), 45) }
        assertTrue(third.turned)
        assertTrue(third.issues.isEmpty())
        assertEquals(41, third.cards.size)
    }

    @Test fun theHeaderNeverCountsWhatItDoesNotKnow() {
        val searching = results("RVC")
        assertEquals("正在搜索…", CommunityCardText.found(searching, searching = true))
        assertEquals("对方没答上来，不能说成没有", "这次没搜成", CommunityCardText.found(searching.plus(mapOf(lane("RVC") to broken), SortBy.DOWNLOADS), searching = false))
        assertEquals("没有搜到", CommunityCardText.found(searching.plus(mapOf(lane("RVC") to found()), SortBy.DOWNLOADS), searching = false))
        val one = searching.plus(mapOf(lane("RVC") to full(0, 3248)), SortBy.DOWNLOADS)
        assertEquals("共 3248 个搜索结果", CommunityCardText.found(one, searching = false))
    }

    // ---- 两家一起搜 ----

    private val both = CommunityTopic.lanes("老王", CommunitySource.entries)
    private fun there(name: String, downloads: Long?) = counted(name, downloads).copy(source = CommunitySource.HUGGINGFACE)
    private fun CommunityAsk.onHuggingFace() = lane.source == CommunitySource.HUGGINGFACE

    @Test fun answersFromBothSitesMixInTheChosenOrder() = runBlocking {
        val parts = ArrayList<CommunityResults>()
        val got = CommunityResults.of(both).next(SortBy.DOWNLOADS, patienceMs = 5_000, early = { parts += it }) { ask ->
            if (ask.onHuggingFace()) found(there("h1", 700), there("same", 10), total = null) else found(counted("m1", 900), counted("same", 20))
        }
        assertEquals(listOf("m1", "h1", "same", "same"), got.cards.map { it.name })
        assertEquals("同名的两个仓库在两家，是两个东西", 4, got.cards.map { it.key }.toSet().size)
        assertTrue("都来得及，就只摆一次", parts.isEmpty())
        assertEquals("共 4 个搜索结果", CommunityCardText.found(got, searching = false))
    }

    @Test fun aSlowSiteDoesNotHoldBackTheOther() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val parts = ArrayList<CommunityResults>()
        val got = withTimeout(10_000) {
            CommunityResults.of(both).next(SortBy.DOWNLOADS, patienceMs = 50, early = { parts += it; gate.complete(Unit) }) { ask ->
                if (ask.onHuggingFace()) { gate.await(); found(there("late", 9_999)) } else found(counted("quick", 1))
            }
        }
        val part = parts.single()
        assertEquals("先到的先摆", listOf("quick"), part.cards.map { it.name })
        assertEquals(setOf(CommunitySource.HUGGINGFACE), part.waiting)
        assertEquals("先列出 1 个，还在等「HuggingFace」", CommunityCardText.found(part, searching = true))
        assertEquals("迟到的接在后面，下载再多也不插队", listOf("quick", "late"), got.cards.map { it.name })
        assertTrue(got.waiting.isEmpty() && got.issues.isEmpty())
    }

    @Test fun whileNothingHasTurnedUpThePageKeepsSearching() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val parts = ArrayList<CommunityResults>()
        val got = withTimeout(10_000) {
            CommunityResults.of(both).next(SortBy.DOWNLOADS, patienceMs = 30, early = { parts += it }) { ask ->
                if (ask.onHuggingFace()) { gate.await(); found(there("only", 3)) } else { gate.complete(Unit); found() }
            }
        }
        assertTrue("一家说没有、另一家还没答，不能先说没搜到", parts.all { it.cards.isNotEmpty() })
        assertEquals(listOf("only"), got.cards.map { it.name })
    }

    @Test fun aDeadSiteIsNamedAndCanBeAskedAgain() = runBlocking {
        val got = CommunityResults.of(both).next(SortBy.DOWNLOADS) { ask -> if (ask.onHuggingFace()) error("Failed to connect") else found(counted("m", 1)) }
        assertEquals("另一家的照样摆出来", listOf("m"), got.cards.map { it.name })
        assertEquals("「HuggingFace」没搜成：连不上下载地址，请检查网络后再试", CommunityCardText.trouble(got))
        assertEquals("再点一次只问它", listOf(CommunitySource.HUGGINGFACE), got.due.map { it.lane.source })
        val again = got.next(SortBy.DOWNLOADS) { found(there("h", 5)) }
        assertEquals(listOf("m", "h"), again.cards.map { it.name })
        assertNull(CommunityCardText.trouble(again))
        val dark = CommunityResults.of(both).next(SortBy.DOWNLOADS) { error("timeout") }
        assertEquals("两家都没答上来，各说各的", 2, CommunityCardText.trouble(dark)!!.lines().size)
    }

    @Test fun aSiteThatTurnsPagesByMarkGetsItsMarkBack() = runBlocking {
        val lanes = listOf(CommunityLane(CommunitySource.HUGGINGFACE, "rvc"))
        val asked = ArrayList<CommunityAsk>()
        fun answer(name: String, next: String?) = ModelScopeCatalog.SearchResult(listOf(there(name, 1)), emptyList(), received = 20, next = next, last = next == null)
        val one = CommunityResults.of(lanes).next(SortBy.STARS) { asked += it; answer("a", "MARK") }
        assertEquals("先列出 1 个，往下还有", CommunityCardText.found(one, searching = false))
        val two = one.next(SortBy.STARS) { asked += it; answer("b", null) }
        assertEquals(listOf(CommunityAsk(lanes[0], 1, null), CommunityAsk(lanes[0], 2, "MARK")), asked)
        assertFalse("对方说这是最后一页，满 20 条也停", two.more)
    }

    @Test fun aNamedRepoIsLookedForOnEverySite() = runBlocking {
        val mine = counted("x", 1)
        fun find(look: (CommunitySource) -> ModelScopeCatalog.ModelCard?) = runBlocking { CommunityResults.find(listOf(CommunitySource.MODELSCOPE, CommunitySource.HUGGINGFACE), "u/x") { look(it) } }
        val one = find { source -> mine.takeIf { source == CommunitySource.MODELSCOPE } }
        assertEquals(listOf(mine), one.cards)
        assertFalse(one.more)
        assertEquals("指名找到的就是一个", "共 1 个搜索结果", CommunityCardText.found(one, searching = false))
        assertEquals("两家都有，都列出来让人自己认", 2, find { mine.copy(source = it) }.cards.size)
        val none = find { null }
        assertTrue("哪家都没有", none.cards.isEmpty() && none.issues.isEmpty())
        val unsure = find { source -> if (source == CommunitySource.HUGGINGFACE) error("timeout") else null }
        assertEquals("有一家没答上来，就不能说没有这个仓库", setOf(CommunitySource.HUGGINGFACE), unsure.issues.keys.map { it.source }.toSet())
    }

    // ---- 卡片 ----

    @Test fun theAuthorIsTheTeamWhenARepoBelongsToOne() {
        val face = "https://resouces.modelscope.cn/avatar/a92db60b.png"
        val mine = "https://resources.modelscope.cn/avatar/a679a1be.png"
        val team = card { put("CreatedBy", "baicai1145").put("Avatar", mine).put("Organization", JSONObject().put("Name", "aihobbyist").put("FullName", "AI Hobbyist").put("Avatar", face)) }
        assertEquals("AI Hobbyist", team.author)
        assertEquals("头像和名字说的是同一个人", AuthorFacePolicy.address(face), team.avatarUrl)
        val alone = card { put("CreatedBy", "moyun520").put("Avatar", mine).put("Organization", JSONObject().put("Name", "").put("FullName", "").put("Avatar", "")) }
        assertEquals("moyun520", alone.author)
        assertEquals(AuthorFacePolicy.address(mine), alone.avatarUrl)
        val plainTeam = card { put("CreatedBy", "x").put("Avatar", mine).put("Organization", JSONObject().put("Name", "kalomaze").put("FullName", "").put("Avatar", "https://resources.modelscope.cn/avatar/organization-default-avatar.png")) }
        assertEquals("kalomaze", plainTeam.author)
        assertNull("组织没设头像，不能拿上传者的脸充数", plainTeam.avatarUrl)
    }

    @Test fun introsReadLikeSentences() {
        fun intro(text: String?) = CommunityCardText.intro(card("a", "b") { put("ChineseName", "肥鱼RVC声库v1"); text?.let { put("Description", it) } })
        assertEquals("声库 v1 见 仓库 说明", intro("# 声库 v1\n\n> 见 [仓库](https://x.example/a)   **说明**"))
        assertEquals("好听 的声音", intro("<div align=\"center\">好听</div>\n---\n的声音"))
        assertEquals("a_b 与 v2-40k 原样留着", intro("a_b 与 v2-40k 原样留着"))
        for (nothing in listOf(null, "", "  \n ", "###", "肥鱼RVC声库v1", "b")) assertNull("$nothing", intro(nothing))
        assertTrue(intro("长".repeat(5_000))!!.length <= 200)
    }

    @Test fun tagsSayOnlyWhatTheRepoSaid() {
        val rich = card { put("Tags", JSONArray(listOf("rvc", "Voice-Conversion", "singing-voice-conversion", "feiyu"))).put("Downloads", 13_992).put("Stars", 41).put("LastUpdatedTime", 1711714611L).put("License", "Apache License 2.0") }
        assertEquals(listOf("RVC", "唱歌", "变声", "下载 1.3 万 · 收藏 41", "Apache License 2.0"), CommunityCardText.tags(rich).map { it.text })
        assertTrue("按更新时间排的时候，写上哪天更新的", "2024-03-29 更新" in CommunityCardText.tags(rich, dated = true, zone = ZoneOffset.UTC).map { it.text })
        val bare = card { put("License", "") }
        assertEquals("没有的不写，许可没写要提醒", listOf("没写许可" to CommunityHue.AMBER), CommunityCardText.tags(bare).map { it.text to it.hue })
        assertEquals(CommunityHue.AMBER, CommunityCardText.tags(card { put("License", "other") }).single().hue)
        assertTrue("再长的许可名也不撑满一行", CommunityCardText.tags(card { put("License", "x".repeat(300)) }).single().text.length <= 25)
    }

    @Test fun anEnglishRepoIsReadableAtAGlance() {
        fun tags(name: String, inside: Set<ModelScopeCatalog.FileKind>?) = CommunityCardText.tags(card(name = name).copy(inside = inside, license = "mit")).map { it.text }
        assertEquals(listOf("RVC v2", "女声", "动漫", "含 .zip", "mit"), tags("Anime_Girl_RVC_v2", setOf(ModelScopeCatalog.FileKind.ZIP)))
        assertEquals("RVC2 也是第二代", "RVC v2", tags("RVC2_Keqing", null).first())
        assertEquals("40k 里没有 v2", "RVC", tags("tomori-rvc-40k", null).first())
        assertEquals("导入不了的，第一眼就要看到", "没有能导入的文件", tags("rvc-ops", emptySet()).first())
        assertEquals("名字里没提 RVC 的不替它说", listOf("mit"), tags("MYSIR_DFY_YU1", null))
    }

    @Test fun onlyHopelessReposCountAsUnusable() {
        val plain = card()
        assertTrue("不知道里面有什么的，不能说不行", plain.usable)
        assertFalse("写着加密的", card { put("ChineseName", "精选女声 RVC 加密音色库 #2") }.usable)
        for (said in listOf("未加密", "不加密", "无加密", "没有加密", "无需加密", "不需要加密", "已解除加密", "非加密"))
            assertTrue("写着「$said」的能导入", card { put("ChineseName", "女声 RVC $said 音色") }.usable)
        assertFalse("一半加密的，还是算加密", card { put("ChineseName", "加密音色，附未加密试用") }.usable)
        assertFalse("只有索引", plain.copy(inside = setOf(ModelScopeCatalog.FileKind.INDEX)).usable)
        assertTrue(plain.copy(inside = setOf(ModelScopeCatalog.FileKind.ZIP)).usable)
        assertFalse("整个仓库才 5 MB，装不下一个音色", card { put("StorageSize", 5_722_210L) }.usable)
        assertTrue("最小的真音色也有 55 MB", card { put("StorageSize", 55_177_950L) }.usable)
        assertTrue("0 是对方没统计，不是空的", card { put("StorageSize", 0) }.usable)
    }

    @Test fun translationIsOfferedOnlyForForeignIntros() {
        fun foreign(text: String) = CommunityCardText.foreign(card { put("Description", text) })
        assertTrue(foreign("A soft female voice trained on 30 minutes of clean audio"))
        assertTrue(foreign("ソフトなこえのモデルです。ごじゆうにどうぞ"))
        assertFalse(foreign("RVC v2 训练的女声模型，40k 采样率"))
        assertFalse("只有一两个词的，不用翻", foreign("rmvpe 40k"))
        assertFalse(foreign(""))
        assertFalse("里面有什么是鲸变写的，本来就是中文", CommunityCardText.foreign(there("x", 1).copy(description = "里面有 1 个 .pth、1 个索引")))
    }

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

    @Test fun differentKindsOfDownloadCountsAreNotPassedOffAsTheSame() {
        val here = counted("x", 600, 15)
        assertEquals("下载 600 · 收藏 15", CommunityCardText.stats(here))
        assertEquals("近 30 天下载 600 · 收藏 15", CommunityCardText.stats(here.copy(source = CommunitySource.HUGGINGFACE)))
        val locked = here.copy(needsAccount = true)
        assertEquals("下不了的，第一眼就要看到", CommunityTag("要登录才能下", CommunityHue.AMBER), CommunityCardText.tags(locked).first())
    }
}
