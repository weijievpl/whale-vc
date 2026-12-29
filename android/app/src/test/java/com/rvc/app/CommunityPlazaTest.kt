/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ModelScopeCatalog.SortBy
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 社区广场：回来还是原样、旧的先摆着新的悄悄换、重启后也秒开、换了词旧的不算、收藏不会丢。 */
class CommunityPlazaTest {
    private val root = Files.createTempDirectory("plaza-state").toFile()
    private var clock = 1_800_000_000_000L
    private val asked = ArrayList<Pair<CommunityAsk, SortBy>>()
    private val said = ArrayList<String>()
    private var answer: suspend (CommunityAsk) -> ModelScopeCatalog.SearchResult = { ask -> page(ask, "a", "b") }
    /** 第三家怎么答；它自己的规矩在 [VoiceModelsPlazaTest] 里试，这里不设就总是说没有。 */
    private var third: (CommunityAsk) -> ModelScopeCatalog.SearchResult = { ask -> page(ask) }
    private var look: (CommunitySource, String) -> ModelScopeCatalog.ModelCard? = { _, _ -> null }

    /** 设了它，按链接找仓库就要等到它放行。 */
    private var slow: CompletableDeferred<Unit>? = null
    private var looking = false

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    private fun card(source: CommunitySource, name: String) = ModelScopeCatalog.ModelCard(
        "u/$name", name, "u", null, 1, null, null, emptyList(), null,
        if (source == CommunitySource.HUGGINGFACE) "https://huggingface.co/u/$name" else "https://modelscope.cn/models/u/$name", source = source,
    )

    /** 这一路的一页。名字前面带上问的是第几页，好认。 */
    private fun page(ask: CommunityAsk, vararg names: String, last: Boolean = true) = ModelScopeCatalog.SearchResult(
        names.map { card(ask.lane.source, "${it}${ask.page}") }, emptyList(), received = names.size, next = if (last) null else "to${ask.page + 1}", last = last,
    )

    /** 打开一次应用。同一个 [root] 再打开一次，就是重启。 */
    private fun app(use: suspend (CommunityPlaza) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            use(
                CommunityPlaza(
                    scope, PlazaShelf({ File(root, "data/stars.json") }, { File(root, "lists") }) { clock },
                    search = { ask, sort -> if (ask.lane.source == CommunitySource.VOICE_MODELS) third(ask) else { asked += ask to sort; answer(ask) } }, look = { source, owner, name ->
                        looking = true
                        slow?.await()
                        looking = false
                        look(source, "$owner/$name")
                    },
                    notice = { said += it }, now = { clock }, disk = Dispatchers.Unconfined,
                ),
            )
        } finally {
            scope.cancel()
        }
    }

    private suspend fun until(what: String, done: () -> Boolean) {
        try {
            withTimeout(5_000) { while (!done()) delay(1) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("等不到：$what", e)
        }
    }

    private suspend fun CommunityPlaza.settle() = until("搜完") { view.value.let { it.asked != null && !it.searching && !it.loadingMore } }
    private val CommunityPlaza.names get() = view.value.cards.map { it.name }
    private fun phrases() = asked.map { it.first.lane.phrase }

    /** T-206：头一次打开，摆手机里有的，不替人上网；换来源、换排序也不上，点了才上。 */
    @Test fun theFirstVisitAsksNobody() = app { plaza ->
        plaza.enter()
        // 手快的，还没读完手机里的就去换来源，也一样。
        plaza.pick(PlazaPick(source = CommunitySource.HUGGINGFACE))
        until("摆好") { plaza.view.value.resting }
        plaza.pick(PlazaPick(sort = SortBy.UPDATED))
        until("摆好") { plaza.view.value.resting }
        plaza.enter()
        delay(20)
        assertEquals(emptyList<Any>(), asked)
        assertEquals("还没有搜索", CommunityCardText.header(plaza.view.value))
        assertNull("没搜过，不说没搜到", plaza.view.value.error)
        plaza.submit("")
        plaza.settle()
        assertFalse(plaza.view.value.resting)
        assertEquals("照刚才挑的排序去搜", listOf("RVC" to SortBy.UPDATED, "RVC" to SortBy.UPDATED), asked.map { it.first.lane.phrase to it.second })
        plaza.pick(PlazaPick())
        plaza.settle()
        assertEquals("搜过以后，换排序就是要去搜", 4, asked.size)
    }

    @Test fun comingBackAsksNothing() = app { plaza ->
        plaza.submit("")
        assertTrue(plaza.view.value.searching)
        assertEquals("正在搜索…", CommunityCardText.header(plaza.view.value))
        plaza.settle()
        assertEquals("两家各问一次", listOf("RVC", "RVC"), phrases())
        val before = plaza.view.value
        plaza.enter()
        plaza.freshen()
        delay(20)
        assertEquals("切走再回来，一个请求都不发，东西还是那些", 2, asked.size)
        assertEquals(before, plaza.view.value)
        assertEquals("共 4 个搜索结果", CommunityCardText.header(before))
    }

    @Test fun anOldListStaysUpUntilTheNewOneArrives() = app { plaza ->
        plaza.submit("")
        plaza.settle()
        val gate = CompletableDeferred<Unit>()
        answer = { ask -> gate.await(); page(ask, "new") }
        clock += PlazaHeld.FRESH_MS
        plaza.freshen()
        delay(20)
        assertEquals("放久了也不替人去问，只说一声", 2 to true, asked.size to plaza.view.value.aged)
        plaza.submit("")
        until("人点了才去问") { asked.size == 4 }
        assertEquals("还没问到，旧的照摆，也不转圈", listOf("a1", "a1", "b1", "b1"), plaza.names.sorted())
        assertFalse(plaza.view.value.searching)
        plaza.freshen()
        delay(20)
        assertEquals("已经在问了，不再多问", 4, asked.size)
        gate.complete(Unit)
        until("换上新的") { plaza.names == listOf("new1", "new1") }
        assertFalse("新的不算旧", plaza.view.value.aged)
    }

    @Test fun ifTheRefreshFailsTheOldListIsKeptAndSaysSo() = app { plaza ->
        plaza.submit("")
        plaza.settle()
        answer = { error("timeout") }
        clock += PlazaHeld.FRESH_MS
        plaza.submit("")
        until("没连上") { plaza.view.value.old }
        assertEquals(4, plaza.names.size)
        assertNull(plaza.view.value.error)
        until("人点的，要回一句") { said.isNotEmpty() }
        assertTrue(said.single(), "没搜成" in said.single())
        assertEquals(4, plaza.names.size)
    }

    @Test fun refreshingDoesNotMoveSomeoneWhoHasScrolledFarDown() = app { plaza ->
        answer = { ask -> page(ask, "x", last = ask.page == 3) }
        plaza.pick(PlazaPick(source = CommunitySource.HUGGINGFACE))
        plaza.settle()
        plaza.more()
        plaza.settle()
        assertEquals(listOf("x1", "x2"), plaza.names)
        answer = { ask -> page(ask, "y", "x").let { got -> got.copy(models = got.models.map { it.copy(downloads = 99) }) } }
        clock += PlazaHeld.FRESH_MS
        plaza.submit("")
        until("数字换新") { plaza.view.value.cards.first().downloads == 99L }
        assertEquals("翻过页了：位置不动，新冒出来的不插队", listOf("x1", "x2"), plaza.names)
        assertTrue("还能接着往后翻", plaza.view.value.results.more)
    }

    @Test fun afterARestartTheLastListIsThereAtOnce() {
        app { plaza ->
            answer = { ask -> page(ask, "x", last = false) }
            plaza.submit("")
            plaza.settle()
        }
        asked.clear()
        app { plaza ->
            plaza.enter()
            plaza.settle()
            assertEquals("十分钟内的直接用，不联网", emptyList<Any>(), asked)
            assertEquals(2, plaza.names.size)
            plaza.more()
            plaza.settle()
            assertEquals("还能接着翻第二页", setOf(2 to "to2"), asked.map { it.first.page to it.first.cursor }.toSet())
        }
        asked.clear()
        clock += PlazaHeld.FRESH_MS
        app { plaza ->
            plaza.enter()
            until("先摆旧的") { plaza.names.size == 4 }
            until("说一声是旧的") { plaza.view.value.aged }
            delay(20)
            assertEquals("打开页面不去换新", emptyList<Any>(), asked)
            assertFalse("有以前搜到的摆着，不算没搜过", plaza.view.value.resting)
            plaza.pick(PlazaPick(sort = SortBy.UPDATED))
            until("眼前有列表，换排序就去搜") { asked.isNotEmpty() }
        }
    }

    @Test fun aLateAnswerToTheOldWordsNeverShows() = app { plaza ->
        val gate = CompletableDeferred<Unit>()
        answer = { ask ->
            if (ask.lane.phrase == "旧词") withContext(NonCancellable) { gate.await() }
            page(ask, ask.lane.phrase)
        }
        plaza.submit("旧词")
        until("旧的问出去") { phrases().count { it == "旧词" } == 2 }
        plaza.submit("新词")
        gate.complete(Unit)
        plaza.settle()
        delay(20)
        assertEquals(listOf("新词1", "新词1"), plaza.names)
        assertEquals("新词", plaza.view.value.asked)
    }

    @Test fun goingBackToAWordSearchedBeforeIsInstant() = app { plaza ->
        plaza.submit("甲")
        plaza.settle()
        plaza.submit("乙")
        plaza.settle()
        val count = asked.size
        plaza.submit("甲")
        assertFalse("当场就有，不转圈", plaza.view.value.searching)
        assertEquals(4, plaza.names.size)
        assertEquals(count, asked.size)
        plaza.submit("甲")
        until("眼前这份再点一次搜索，就是要新的") { asked.size == count + 2 }
    }

    @Test fun sortAndSourceApplyToTheWordsAlreadySearched() = app { plaza ->
        plaza.submit("甲")
        plaza.settle()
        asked.clear()
        plaza.pick(plaza.view.value.pick.copy(sort = SortBy.UPDATED))
        plaza.settle()
        assertEquals(listOf("甲" to SortBy.UPDATED, "甲" to SortBy.UPDATED), asked.map { it.first.lane.phrase to it.second })
        asked.clear()
        plaza.pick(plaza.view.value.pick.copy(source = CommunitySource.MODELSCOPE))
        plaza.settle()
        assertEquals(listOf(CommunitySource.MODELSCOPE), asked.map { it.first.lane.source })
        assertEquals("魔搭 · 最新更新", plaza.view.value.pick.label)
        assertEquals("全部 · 最多下载", PlazaPick().label)
    }

    @Test fun whatCannotBeImportedIsHiddenUntilAskedFor() = app { plaza ->
        answer = { ask ->
            val got = page(ask, "ok", "locked", "empty").models
            ModelScopeCatalog.SearchResult(listOf(got[0], got[1].copy(displayName = "精选 RVC 加密音色库"), got[2].copy(inside = emptySet())), emptyList(), received = 3, last = true)
        }
        plaza.pick(PlazaPick(source = CommunitySource.HUGGINGFACE))
        plaza.settle()
        assertEquals(listOf("ok1"), plaza.names)
        assertEquals(2, plaza.view.value.hidden)
        assertEquals("藏起来的不算在里面", "共 1 个搜索结果", CommunityCardText.header(plaza.view.value))
        assertTrue("说清藏了几个", CommunityCardText.hidden(plaza.view.value)!!.startsWith("另有 2 个"))
        val count = asked.size
        plaza.pick(plaza.view.value.pick.copy(onlyUsable = false))
        assertEquals("只是换个看法，不用再搜", listOf("ok1", "locked1", "empty1"), plaza.names)
        assertEquals(count, asked.size)
        assertEquals("共 3 个搜索结果", CommunityCardText.header(plaza.view.value))
        assertNull(CommunityCardText.hidden(plaza.view.value))
    }

    private fun by(author: String, name: String, source: CommunitySource) = card(source, name).copy(repoId = "$author/$name", namespace = author)

    @Test fun aFloodFromOneAuthorIsFoldedAndOpensInPlace() = app { plaza ->
        answer = { ask -> page(ask, last = true).copy(models = (1..16).map { by("sail-rvc", "s$it", ask.lane.source) } + by("bob", "b", ask.lane.source)) }
        plaza.pick(PlazaPick(source = CommunitySource.HUGGINGFACE))
        plaza.settle()
        assertEquals(listOf("s1", "s2", "b"), plaza.names)
        assertEquals("折起来的也算搜到的", "共 17 个搜索结果", CommunityCardText.header(plaza.view.value))
        assertEquals("折起来不是藏起来", 0, plaza.view.value.hidden)
        val fold = plaza.view.value.folds.values.single()
        plaza.unfold(fold)
        assertEquals("列表不动，框里是折着的那 14 个", listOf("s1", "s2", "b"), plaza.names)
        val open = plaza.view.value.folds.values.single()
        assertTrue(open.open)
        assertEquals((3..16).map { "s$it" }, open.rest.map { it.name })
        plaza.unfold(open)
        assertFalse("再点一下收回去", plaza.view.value.folds.values.single().open)
        plaza.unfold(fold)
        plaza.submit("别的")
        plaza.settle()
        assertEquals("换了词，从头来", 3, plaza.names.size)
        plaza.submit("sail-rvc")
        plaza.settle()
        assertEquals("就是来找他的，不折", 17, plaza.names.size)
    }

    /** 默认只留在鲸变里就能下的；放在 Google Drive、Mega 上的要去浏览器，关掉那个开关才列。 */
    @Test fun whatLeadsToAnotherDriveIsHiddenByDefault() = app { plaza ->
        val links = listOf("https://huggingface.co/u/here/resolve/main/a.pth", "https://drive.google.com/file/d/1abc/view", "https://mega.nz/file/abc")
        third = { ask -> page(ask, "here", "drive", "mega").let { got -> got.copy(models = got.models.zip(links) { card, link -> card.copy(link = VoiceLink.read(link)) }) } }
        plaza.pick(PlazaPick(source = CommunitySource.VOICE_MODELS))
        plaza.settle()
        assertEquals(listOf("here1"), plaza.names)
        assertEquals(2, plaza.view.value.hidden)
        assertEquals("共 1 个搜索结果", CommunityCardText.header(plaza.view.value))
        val note = CommunityCardText.hidden(plaza.view.value).orEmpty()
        assertTrue("说清还有要去外部网盘的：$note", "外部网盘" in note && PlazaPick.HIDE in note && "外部网盘" in PlazaPick.HIDE_NOTE)
        plaza.star(plaza.view.value.results.cards[1])
        until("收藏存好了") { plaza.view.value.stars.size == 1 }
        plaza.openStars(true)
        assertEquals("自己收藏的不替人藏", listOf("drive1"), plaza.names)
        plaza.openStars(false)
        plaza.pick(plaza.view.value.pick.copy(onlyUsable = false))
        assertEquals(listOf("here1", "drive1", "mega1"), plaza.names)
        assertNull(CommunityCardText.hidden(plaza.view.value))
    }

    /** 接着加载的几页全是藏起来的：替他翻到有能用的为止，不能点了像没反应；翻几页还没有就停下。 */
    @Test fun loadingMoreSkipsPagesThatAreAllHidden() = app { plaza ->
        third = { ask ->
            val home = if (ask.page == 1 || ask.page == 4) "https://huggingface.co/u" else "https://drive.google.com/file/d"
            page(ask, last = false).copy(models = (1..20).map { by("u${ask.page}n$it", "p${ask.page}n$it", ask.lane.source).copy(link = VoiceLink.read("$home/p${ask.page}n$it")) }, received = 20)
        }
        plaza.pick(PlazaPick(source = CommunitySource.VOICE_MODELS))
        plaza.settle()
        assertEquals(20, plaza.names.size)
        plaza.more()
        plaza.settle()
        assertEquals("跳过第二、三页，第四页的摆出来", 40, plaza.names.size)
        val pages = plaza.view.value.results.cards.size
        plaza.more()
        plaza.settle()
        assertEquals("后面全是藏起来的", 40, plaza.names.size)
        assertEquals("最多替他翻四页", pages + 80, plaza.view.value.results.cards.size)
    }

    /** 整页都是同一位作者时，点一次「加载更多」不能像没反应。 */
    @Test fun loadingMoreGoesOnUntilThereIsSomethingNewToSee() = app { plaza ->
        answer = { ask ->
            val author = if (ask.page < 4) "sail-rvc" else null
            page(ask, last = ask.page == 9).copy(models = (1..20).map { by(author ?: "u$it", "p${ask.page}n$it", ask.lane.source) }, received = 20)
        }
        plaza.pick(PlazaPick(source = CommunitySource.HUGGINGFACE))
        plaza.settle()
        assertEquals(2, plaza.names.size)
        plaza.more()
        plaza.settle()
        assertEquals("翻到有别人的那一页就停", listOf(1, 2, 3, 4), asked.map { it.first.page })
        assertTrue(plaza.names.containsAll((1..20).map { "p4n$it" }))
        plaza.more()
        plaza.settle()
        assertEquals("这一页就够看了，不多翻", 5, asked.size)
    }

    @Test fun anAuthorWithoutEndDoesNotKeepUsAskingForever() = app { plaza ->
        answer = { ask -> page(ask, last = false).copy(models = (1..20).map { by("sail-rvc", "p${ask.page}n$it", ask.lane.source) }, received = 20) }
        plaza.pick(PlazaPick(source = CommunitySource.HUGGINGFACE))
        plaza.settle()
        plaza.more()
        plaza.settle()
        assertEquals("最多替他翻几页", 5, asked.size)
        assertTrue("还能接着点", plaza.view.value.results.more)
    }

    /** 角标说的是真下载量的前三名，不是卡片摆在第几个。 */
    @Test fun onlyTheRealTopThreeGetARank() {
        fun made(name: String, downloads: Long?, likes: Long? = null) = card(CommunitySource.MODELSCOPE, name).copy(downloads = downloads, likes = likes)
        val lane = PlazaPick(source = CommunitySource.MODELSCOPE)
        fun ranks(cards: List<ModelScopeCatalog.ModelCard>, pick: PlazaPick = lane, starsOpen: Boolean = false): Map<String, Int> {
            var seen = emptyMap<String, Int>()
            root.deleteRecursively()
            answer = { ModelScopeCatalog.SearchResult(cards, emptyList(), received = cards.size, last = true) }
            app { plaza ->
                plaza.pick(pick)
                plaza.settle()
                assertEquals(cards.size, plaza.names.size)
                seen = plaza.view.value.copy(starsOpen = starsOpen).ranks.mapKeys { it.key.substringAfterLast('/') }
            }
            return seen
        }
        val cards = listOf(made("a", 10, 9), made("b", 500), made("c", null, 3), made("d", 70, 5), made("e", 70), made("f", 1))
        val nobody = emptyMap<String, Int>()
        assertEquals("看数不看位置；一样多的，摆在前面的在前", mapOf("b" to 1, "d" to 2, "e" to 3), ranks(cards))
        assertEquals("按收藏排就看收藏", mapOf("a" to 1, "d" to 2, "c" to 3), ranks(cards, lane.copy(sort = SortBy.STARS)))
        assertEquals("按时间排没有名次", nobody, ranks(cards, lane.copy(sort = SortBy.UPDATED)))
        assertEquals("自己的收藏不排名", nobody, ranks(cards, starsOpen = true))
        val base = made("rvc-model", 14_005).copy(displayName = "rvc一键运行模型")
        assertEquals("下载再多，底模也不占名次", mapOf("b" to 1, "d" to 2, "e" to 3), ranks(listOf(base) + cards))
        assertEquals("一共就几个，不排名", nobody, ranks(cards.take(3)))
        assertEquals("没人下过的不能写第一", nobody, ranks(cards.map { it.copy(downloads = 0) }))
    }

    @Test fun aPastedLinkIsOpenedEvenIfItWouldBeHidden() = app { plaza ->
        look = { source, id -> card(source, "library").copy(displayName = "加密音色库").takeIf { id == "u/library" && source == CommunitySource.MODELSCOPE } }
        plaza.submit("https://modelscope.cn/models/u/library")
        plaza.settle()
        assertEquals("u/library", plaza.view.value.direct?.repoId)
        assertEquals("指名要看的不藏", listOf("library"), plaza.names)
        assertEquals("u/library", plaza.takeDirect()?.repoId)
        assertNull("只打开一次", plaza.takeDirect())
        assertNull(plaza.view.value.direct)
        assertEquals(emptyList<Any>(), asked)
        clock += PlazaHeld.FRESH_MS * 2
        plaza.freshen()
        delay(20)
        assertEquals("找来的这一个不会被换成别的", listOf("library"), plaza.names)
        plaza.pick(PlazaPick(sort = SortBy.STARS))
        plaza.settle()
        assertEquals("接着换排序，按它的名字搜", setOf("library"), phrases().toSet())
    }

    @Test fun aLinkIsNotOpenedOnceSomeoneHasGoneElsewhere() = app { plaza ->
        val link = "https://modelscope.cn/models/u/library"
        look = { source, _ -> card(source, "library") }
        // 找到了，页面还没来得及打开，人已经去看收藏了。
        plaza.submit(link)
        plaza.settle()
        plaza.openStars(true)
        assertNull(plaza.takeDirect())
        // 还没找到，就去看收藏或者「我的」了：迟到的结果只摆在列表里，切回来也不弹。
        for (away in listOf<() -> Unit>({ plaza.openStars(true) }, { plaza.leave() })) {
            val gate = CompletableDeferred<Unit>()
            slow = gate
            plaza.submit(link)
            until("正在找") { looking }
            away()
            gate.complete(Unit)
            plaza.settle()
            plaza.openStars(false)
            assertNull(plaza.view.value.direct)
            assertEquals(listOf("library"), plaza.names)
        }
        slow = null
        plaza.submit(link)
        plaza.settle()
        assertEquals("重新贴一次，照样直接打开", "u/library", plaza.takeDirect()?.repoId)
    }

    @Test fun aSlashThatIsNoRepoIsJustAWord() = app { plaza ->
        plaza.submit("rock/pop")
        plaza.settle()
        assertEquals(setOf("rock/pop"), phrases().toSet())
        assertEquals(4, plaza.names.size)
        plaza.submit("https://github.com/a/b")
        assertTrue(plaza.names.isEmpty() && "不是模型页" in plaza.view.value.error.orEmpty())
        look = { _, _ -> null }
        plaza.submit("https://huggingface.co/u/gone")
        plaza.settle()
        assertTrue(plaza.view.value.error.orEmpty(), "没有这个仓库" in plaza.view.value.error.orEmpty())
    }

    @Test fun starsSurviveARestartAndOpenWithoutTheNetwork() {
        val first = card(CommunitySource.HUGGINGFACE, "first")
        val second = card(CommunitySource.MODELSCOPE, "second")
        app { plaza ->
            plaza.star(first)
            plaza.star(second)
            until("都收下") { plaza.view.value.stars.size == 2 }
            assertTrue(plaza.view.value.isStarred(first))
            assertFalse("另一家的同名仓库不是它", plaza.view.value.isStarred(first.copy(source = CommunitySource.MODELSCOPE)))
        }
        app { plaza ->
            // 上次存的还没读出来就又点了一颗星：不能把以前的冲掉。
            plaza.star(card(CommunitySource.MODELSCOPE, "third"))
            until("三个都在") { plaza.view.value.stars.size == 3 }
            plaza.openStars(true)
            assertEquals("后收藏的在前", listOf("third", "second", "first"), plaza.names)
            assertEquals("收藏了 3 个仓库", CommunityCardText.header(plaza.view.value))
            plaza.star(second)
            until("再点就取消") { plaza.names == listOf("third", "first") }
            plaza.submit("女声")
            assertFalse("去搜东西，就不再看收藏", plaza.view.value.starsOpen)
        }
        assertTrue(said.isEmpty())
    }

    @Test fun leavingTheStarsForTheSameWordDoesNotSearchAgain() = app { plaza ->
        plaza.submit("女声")
        plaza.settle()
        val count = asked.size
        plaza.openStars(true)
        assertTrue(plaza.names.isEmpty())
        plaza.submit("女声")
        delay(20)
        assertEquals("刚才那份还在，直接摆回来", count, asked.size)
        assertTrue(plaza.names.isNotEmpty() && !plaza.view.value.starsOpen)
    }

    @Test fun aStarThatCouldNotBeSavedSaysSo() {
        root.mkdirs()
        File(root, "data").writeText("占住了")
        app { plaza ->
            plaza.star(card(CommunitySource.MODELSCOPE, "x"))
            until("说一声") { said.isNotEmpty() }
            assertTrue("没能存下来" in said.single())
            assertTrue("没存成就不能亮着星", plaza.view.value.stars.isEmpty())
        }
    }

    @Test fun aFailedStarLeavesTheOldOnesAsTheyWere() {
        val old = listOf("b", "a").map { card(CommunitySource.MODELSCOPE, it) }
        app { plaza ->
            old.reversed().forEach(plaza::star)
            until("先收两个") { plaza.view.value.stars == old }
            val blocked = File(root, "data/stars.json.part/x").apply { mkdirs() }
            plaza.star(card(CommunitySource.MODELSCOPE, "c"))
            plaza.star(old.first())
            until("两次都没存成") { said.size == 2 }
            assertEquals("多的收回去，少的补回来", old, plaza.view.value.stars)
            blocked.parentFile!!.deleteRecursively()
            plaza.star(card(CommunitySource.MODELSCOPE, "c"))
            until("腾出地方就又能存了") { plaza.view.value.stars.size == 3 }
        }
        app { plaza ->
            plaza.warmUp().join()
            assertEquals(listOf("c", "b", "a"), plaza.view.value.stars.map { it.name })
        }
    }

    private val starsFile = File(root, "data/stars.json")

    /** 185 条写得满满的收藏，全写出来正好 [bytes] 个字节。最后收藏的那条的名字用来凑数。 */
    private fun starsWeighing(bytes: Long): List<ModelScopeCatalog.ModelCard> {
        val full = (0 until 185).map { i ->
            card(CommunitySource.MODELSCOPE, "r$i").copy(description = "说".repeat(600), tags = List(20) { "$it" + "标".repeat(152) })
        }
        val bench = File(root, "bench.json")
        assertTrue(PlazaShelf({ bench }, { root }).keepStars(full))
        val short = bytes - bench.length()
        assertTrue("先得装得下，才好往上凑：还差 $short", short > 0)
        return listOf(full[0].copy(name = full[0].name + "x".repeat(short.toInt()))) + full.drop(1)
    }

    /** 存到正好 [bytes] 个字节，重启，再收藏一条，再重启：一条都不能少。 */
    private fun starAcrossRestarts(bytes: Long, check: (saved: List<ModelScopeCatalog.ModelCard>, wanted: List<ModelScopeCatalog.ModelCard>) -> Unit) {
        val wanted = starsWeighing(bytes)
        assertTrue(PlazaShelf({ starsFile }, { root }).keepStars(wanted.drop(1)))
        app { plaza ->
            plaza.star(wanted[0])
            until("收下第 185 条") { plaza.view.value.stars.size == wanted.size }
            until("存好了") { PlazaShelf({ starsFile }, { root }).stars().size == wanted.size }
        }
        assertTrue("写得出就读得回", starsFile.length() <= PlazaShelf.MAX_BYTES)
        check(PlazaShelf({ starsFile }, { root }).stars(), wanted)
        val one = card(CommunitySource.HUGGINGFACE, "one-more")
        app { plaza ->
            plaza.star(one)
            until("再收一条") { plaza.view.value.stars.size == wanted.size + 1 }
        }
        app { plaza ->
            plaza.warmUp().join()
            assertEquals("又重启一次，旧的一条不少，顺序也没变", listOf(one.key) + wanted.map { it.key }, plaza.view.value.stars.map { it.key })
        }
        assertTrue(starsFile.length() <= PlazaShelf.MAX_BYTES)
        assertTrue("从头到尾没出过岔子", said.isEmpty())
    }

    @Test fun oneByteUnderTheLimitIsKeptInFull() = starAcrossRestarts(PlazaShelf.MAX_BYTES - 1) { saved, wanted ->
        assertEquals(PlazaShelf.MAX_BYTES - 1, starsFile.length())
        assertEquals(wanted, saved)
    }

    @Test fun exactlyTheLimitIsKeptInFull() = starAcrossRestarts(PlazaShelf.MAX_BYTES) { saved, wanted ->
        assertEquals(PlazaShelf.MAX_BYTES, starsFile.length())
        assertEquals(wanted, saved)
    }

    @Test fun oneByteOverDropsOnlyTheOldestIntro() = starAcrossRestarts(PlazaShelf.MAX_BYTES + 1) { saved, wanted ->
        assertEquals("最早收藏的那条少记一段简介，别的都不动", wanted.dropLast(1) + wanted.last().copy(description = null), saved)
    }

    @Test fun aFileAlreadyOverTheLimitLosesNobodyWhenOneMoreIsStarred() {
        val old = (0 until 190).map { card(CommunitySource.MODELSCOPE, "r$it") }
        val tags = org.json.JSONArray(List(20) { "$it" + "标".repeat(154) })
        starsFile.parentFile!!.mkdirs()
        starsFile.writeText(org.json.JSONObject().put("cards", org.json.JSONArray(old.map {
            org.json.JSONObject().put("src", it.source.name).put("id", it.repoId).put("name", it.name).put("url", it.modelUrl).put("intro", "说".repeat(600)).put("tags", tags)
        })).toString())
        val original = starsFile.readBytes()
        assertTrue("预置的这份真的超了：${original.size}", original.size > PlazaShelf.MAX_BYTES)
        val one = card(CommunitySource.HUGGINGFACE, "one-more")
        app { plaza ->
            plaza.star(one)
            until("收下新的") { plaza.view.value.stars.size == old.size + 1 }
        }
        assertTrue("跟人说一声：$said", "找回了 190 个" in said.single())
        val copy = starsFile.parentFile!!.listFiles { file -> file.name.endsWith(".bak") }!!.single()
        assertTrue("原来那份一个字节不差地留着", original.contentEquals(copy.readBytes()))
        assertTrue(starsFile.length() <= PlazaShelf.MAX_BYTES)
        app { plaza ->
            plaza.warmUp().join()
            assertEquals(listOf(one.key) + old.map { it.key }, plaza.view.value.stars.map { it.key })
        }
        assertEquals("修好了，下次不再说", 1, said.size)
    }
}
