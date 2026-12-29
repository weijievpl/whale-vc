/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-206 S04、S06–S08：离线精标和网上搜到的摆在一起。没网也有；是同一样东西才并；查来源要人点；迟到的不算。 */
class LocalPlazaTest {
    private val root = Files.createTempDirectory("local-plaza").toFile()
    private val ms = CommunitySource.MODELSCOPE
    private val hf = CommunitySource.HUGGINGFACE
    private val vm = CommunitySource.VOICE_MODELS

    private val rows = listOf(
        IndexKit.One(ms, "a/one", "hutao.pth", "原神", "胡桃", "女声", "少女"), IndexKit.One(ms, "a/one", "ganyu.pth", "原神", "甘雨", "女声", "少女"),
        IndexKit.One(hf, "Bob/two", "KR/hutao.zip", "原神", "胡桃", "女声", "少女"), IndexKit.One(hf, "Bob/two", "KR/zhongli.zip", "原神", "钟离", "男声", "大叔"),
        IndexKit.One(vm, "abc123", "", "原神", "胡桃", "女声", "少女"),
    )
    private var baseline: () -> ByteArray = { IndexKit.pack(IndexKit.text(rows)) }
    private val said = ArrayList<String>()
    private val noted = ArrayList<String>()
    private val asked = ArrayList<CommunityAsk>()
    private val sought = ArrayList<LocalCard>()
    private var answer: suspend (CommunityAsk) -> ModelScopeCatalog.SearchResult = { found() }
    private var seek: suspend (LocalCard) -> ModelScopeCatalog.ModelCard? = { null }

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    private fun found(vararg cards: ModelScopeCatalog.ModelCard) = ModelScopeCatalog.SearchResult(cards.toList(), emptyList(), received = cards.size, last = true)

    private fun card(source: CommunitySource, repoId: String, downloads: Long? = 5) = ModelScopeCatalog.ModelCard(
        repoId, repoId.substringAfter('/'), repoId.substringBefore('/'), null, downloads, null, null, emptyList(), null,
        when (source) {
            ms -> "https://modelscope.cn/models/$repoId"
            hf -> "https://huggingface.co/$repoId"
            else -> "https://voice-models.com/model/${repoId.substringAfter('/')}"
        },
        source = source,
    )

    private fun registered(id: String) = card(vm, VoiceModelsCatalog.repoId(id), downloads = null).copy(link = VoiceLink.Hosted("dave", "voice-$id", "voice.zip"))

    private fun voices(disk: CoroutineDispatcher = Dispatchers.Unconfined) = LocalVoices(IndexStore({ File(root, "index") }, { baseline() }, emptyMap()), IndexSync("", emptyMap(), IndexStore({ File(root, "index") }, { baseline() }, emptyMap()), { _, _, _ -> error("没配下载源，不该来") }), { noted += it }, work = Dispatchers.Unconfined, disk = disk)

    private fun app(use: suspend (CommunityPlaza) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        val local = voices()
        try {
            use(
                CommunityPlaza(
                    scope, PlazaShelf({ File(root, "stars.json") }, { File(root, "lists") }),
                    search = { ask, _ -> asked += ask; answer(ask) }, look = { _, _, _ -> null },
                    local = local::find, seek = { card -> sought += card; seek(card) }, notice = { said += it }, disk = Dispatchers.Unconfined,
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

    private val CommunityPlaza.now get() = view.value
    private val CommunityPlaza.offline get() = now.offline.map { "${it.card.source.short} ${it.card.character}" }
    private suspend fun CommunityPlaza.settle() = until("搜完") { !now.searching && !now.loadingMore && now.local.date != null }
    private suspend fun CommunityPlaza.ask(text: String) {
        submit(SearchOrder(SearchReader.shared.read(text)))
        settle()
    }

    @Test fun theFirstVisitShowsWhatIsInTheApp() = app { plaza ->
        plaza.enter()
        until("摆好") { plaza.now.resting && plaza.now.local.works.isNotEmpty() }
        assertEquals("原神有三个角色", listOf("原神" to 3), plaza.now.local.works)
        assertEquals("一个请求都没发", 0, asked.size)
        val said = LocalText.overview(plaza.now.local)
        assertTrue(said, "5 个音色文件" in said && "1 部作品" in said && "2026-12-29" in said)
        assertNull("还没搜，不写对得上几个", LocalText.above(plaza.now))
        plaza.pick(PlazaPick(source = vm))
        until("换了来源") { plaza.now.local.works == listOf("原神" to 1) }
        assertEquals(0, asked.size)
    }

    /** 三家都连不上，手机里的照样在，也说清楚哪里没连上。 */
    @Test fun withNoNetworkTheListInTheAppStillAnswers() = app { plaza ->
        answer = { throw IOException("Unable to resolve host") }
        plaza.ask("胡桃")
        assertEquals(setOf("魔搭 胡桃", "HF 胡桃", "VM 胡桃"), plaza.offline.toSet())
        assertEquals("离线精标 · 3 个 · 数据截至 2026-12-29", LocalText.above(plaza.now))
        assertTrue(plaza.now.cards.isEmpty())
        assertNotNull("网上为什么没有，也要说", plaza.now.error)
        assertTrue(plaza.now.offline.all { it.live == null && LocalText.status(it, visiting = false) == "离线精标，点开现查来源" })
    }

    /** 手机里的不等网：三家还没答，就已经摆出来了。 */
    @Test fun theListInTheAppDoesNotWaitForTheNetwork() = app { plaza ->
        val gate = CompletableDeferred<Unit>()
        answer = { gate.await(); found(card(ms, "new/repo")) }
        plaza.submit(SearchOrder(SearchReader.shared.read("甘雨")))
        until("先摆出来") { plaza.offline == listOf("魔搭 甘雨") }
        assertTrue(plaza.now.searching && plaza.now.cards.isEmpty())
        gate.complete(Unit)
        plaza.settle()
        assertEquals("后来的接在下面，上面的不动", listOf("魔搭 甘雨"), plaza.offline)
        assertEquals(listOf("new/repo"), plaza.now.cards.map { it.repoId })
    }

    /** 三家各自搜到的胡桃，有几个手机里也记着。 */
    private fun online(source: CommunitySource) = when (source) {
        ms -> found(card(ms, "a/one", downloads = 77), card(ms, "a/hutao"))
        // 仓库名只差大小写；另一个只是名字和文件名像。
        hf -> found(card(hf, "bob/Two").copy(sole = "KR/hutao.zip"), card(hf, "carol/two").copy(sole = "KR/hutao.zip"))
        else -> found(registered("abc123"), registered("abc124"))
    }

    /** 三家谁先答都一样：手机里的那几张从头到尾不挪位置，最后并成的、剩下的都是那些。 */
    @Test fun whoeverAnswersFirstTheEndIsTheSame() {
        val all = CommunitySource.entries
        val orders = all.flatMap { a -> (all - a).map { b -> listOf(a, b) + (all - a - b) } }
        assertEquals(6, orders.distinct().size)
        val ends = orders.map { order ->
            File(root, "lists").deleteRecursively()
            val end = ArrayList<Any>()
            app { plaza ->
                val gates = order.associateWith { CompletableDeferred<Unit>() }
                answer = { ask -> gates.getValue(ask.lane.source).await(); online(ask.lane.source) }
                plaza.submit(SearchOrder(SearchReader.shared.read("胡桃")))
                until("先摆手机里的") { plaza.offline.size == 3 }
                val first = plaza.offline
                for (source in order) {
                    gates.getValue(source).complete(Unit)
                    delay(10)
                    assertEquals("${source.label} 答了以后", first, plaza.offline)
                }
                plaza.settle()
                end.add(plaza.now.offline.map { it.key to it.merged })
                end.add(plaza.now.cards.map { it.key }.toSet())
            }
            end
        }
        assertEquals(ends.toString(), 1, ends.distinct().size)
    }

    @Test fun onlyTheSameThingIsMerged() = app { plaza ->
        answer = { ask -> online(ask.lane.source) }
        plaza.ask("胡桃")
        val byKind = plaza.now.offline.associateBy { it.card.source }
        assertTrue("编号一样、文件一样的并成一张", byKind.getValue(vm).merged && byKind.getValue(hf).merged)
        val inRepo = byKind.getValue(ms)
        assertTrue("只是同一个仓库：离线的说里面有谁，网上的说整个仓库，都留着", !inRepo.merged && inRepo.live?.downloads == 77L)
        assertEquals(setOf("a/one", "a/hutao", "carol/two", VoiceModelsCatalog.repoId("abc124")), plaza.now.cards.map { it.repoId }.toSet())
        assertEquals(2, plaza.now.merged)
        assertEquals("并掉的不算藏起来", 0, plaza.now.hidden)
        assertEquals("并掉的还是搜到的", "共 6 个搜索结果", CommunityCardText.header(plaza.now))
        assertTrue(LocalText.status(inRepo, visiting = false).startsWith("精标 + 实时 · "))
    }

    /** 登记的那一条指着 HuggingFace 上的同一个文件，也是它；指着别的文件就不是。 */
    @Test fun aRegisteredLinkToTheSameFileIsTheSameThing() {
        val local = IndexKit.index(rows).find(SearchReader.shared.read("胡桃"), listOf(hf)).cards
        fun linked(file: String) = registered("zzz").copy(link = VoiceLink.Hosted("bob", "TWO", file))
        assertEquals(setOf(linked("KR/hutao.zip").key), LocalFusion.of(local, listOf(linked("KR/hutao.zip")), onlyUsable = true).taken)
        assertEquals(emptySet<String>(), LocalFusion.of(local, listOf(linked("kr/hutao.zip")), onlyUsable = true).taken)
        // 仓库里这个角色有好几个文件，说不准是哪一个。
        val two = IndexKit.index(rows + IndexKit.One(hf, "Bob/two", "KR/hutao_v2.zip", "原神", "胡桃")).find(SearchReader.shared.read("胡桃"), listOf(hf)).cards
        assertEquals(emptySet<String>(), LocalFusion.of(two, listOf(linked("KR/hutao.zip")), onlyUsable = true).taken)
    }

    /** 刚查到已经不能下的，不拿手机里的旧数据说它能下。 */
    @Test fun whatTheSiteJustSaidWins() = app { plaza ->
        answer = { ask -> if (ask.lane.source == vm) found(registered("abc123").copy(link = VoiceLink.Outside("https://drive.google.com/x", "Google 网盘"))) else found() }
        plaza.ask("胡桃")
        assertEquals(setOf("魔搭 胡桃", "HF 胡桃"), plaza.offline.toSet())
        assertEquals("藏起来的这个，数在藏起来的里", 1, plaza.now.hidden)
        plaza.pick(plaza.now.pick.copy(onlyUsable = false))
        assertEquals("不藏了，就摆出来", setOf("魔搭 胡桃", "HF 胡桃", "VM 胡桃"), plaza.offline.toSet())
        assertEquals(0, plaza.now.hidden)
    }

    @Test fun refusedWordsAndPickedSourcesApplyHereToo() = app { plaza ->
        plaza.ask("原神，不要男声")
        assertEquals(setOf("魔搭 胡桃", "魔搭 甘雨", "HF 胡桃", "VM 胡桃"), plaza.offline.toSet())
        plaza.pick(plaza.now.pick.copy(source = hf))
        plaza.settle()
        assertEquals(listOf("HF 胡桃"), plaza.offline)
        plaza.ask("胡桃 男声")
        assertEquals(emptyList<String>(), plaza.offline)
        assertEquals("离线精标里没有同时符合的，去掉「男声」有 1 个。", LocalText.above(plaza.now))
    }

    @Test fun whatWasTypedAsIsIsNotGuessedAt() = app { plaza ->
        plaza.submit(SearchOrder(SearchReader.shared.read("胡桃"), raw = true))
        until("搜完") { asked.isNotEmpty() && !plaza.now.searching }
        assertEquals("按原词搜索，不拿离线的凑", emptyList<String>(), plaza.offline)
        assertNull(LocalText.above(plaza.now))
    }

    @Test fun theSourceIsLookedUpOnlyWhenTapped() = app { plaza ->
        seek = { card(ms, "a/one") }
        plaza.ask("甘雨")
        assertEquals("光摆着，不去查", 0, sought.size)
        val searched = asked.size
        plaza.visit(plaza.now.offline.single().card)
        assertEquals("正在查的那张写着", plaza.now.offline.single().key, plaza.now.visiting)
        until("查到了") { plaza.now.direct != null }
        assertEquals("打开以后先找这个角色", "甘雨", plaza.now.directWords)
        assertEquals("a/one", plaza.takeDirect()?.repoId)
        assertNull(plaza.now.visiting)
        assertEquals("只问这一个，不重新搜", 1 to searched, sought.size to asked.size)
    }

    @Test fun aSourceThatIsGoneOrSilentSaysSo() = app { plaza ->
        plaza.ask("甘雨")
        plaza.visit(plaza.now.offline.single().card)
        until("说一声") { said.size == 1 }
        assertEquals("魔搭上找不到它了，可能已经删除，或没有公开", said.single())
        seek = { throw IOException("timeout") }
        plaza.visit(plaza.now.offline.single().card)
        until("说一声") { said.size == 2 }
        assertTrue(said.last(), said.last().startsWith("魔搭没答上来："))
        assertTrue(plaza.now.visiting == null && plaza.now.direct == null)
        assertEquals("列表还在", listOf("魔搭 甘雨"), plaza.offline)
    }

    /** 点了来源又去搜别的、打字、看收藏：查到了也不再弹出来。 */
    @Test fun aLateSourceNeverPopsUp() = app { plaza ->
        for (away in listOf<suspend () -> Unit>({ plaza.ask("胡桃") }, { plaza.rest() }, { plaza.openStars(true) })) {
            plaza.openStars(false)
            plaza.ask("甘雨")
            val gate = CompletableDeferred<Unit>()
            seek = { withContext(NonCancellable) { gate.await() }; card(ms, "a/one") }
            val before = sought.size
            plaza.visit(plaza.now.offline.single().card)
            until("去查了") { sought.size > before }
            away()
            gate.complete(Unit)
            delay(20)
            assertNull(plaza.takeDirect())
            assertNull(plaza.now.visiting)
        }
        assertEquals(emptyList<String>(), said)
    }

    @Test fun manyAreShownAFewAtATime() = app { plaza ->
        val cast = listOf("胡桃", "钟离", "甘雨", "可莉", "温迪", "神里绫华", "雷电将军", "八重神子")
        baseline = { IndexKit.pack(IndexKit.text(cast.mapIndexed { i, who -> IndexKit.One(ms, "a/one", "$i.pth", "原神", who) })) }
        plaza.ask("原神")
        assertEquals("再看 2 个离线精标", LocalText.more(plaza.now))
        plaza.showLocal(true)
        assertEquals("收起离线精标", LocalText.more(plaza.now))
        plaza.ask("胡桃")
        assertFalse("换了一次搜索，又从头几张看起", plaza.now.localOpen)
        assertNull(LocalText.more(plaza.now))
    }

    /** 带的那份坏了：当没有，社区照常能搜，诊断报告里记一笔。 */
    @Test fun aBrokenListIsNotTheEnd() = app { plaza ->
        baseline = { ByteArray(100) }
        answer = { ask -> if (ask.lane.source == ms) found(card(ms, "a/one")) else found() }
        plaza.submit(SearchOrder(SearchReader.shared.read("胡桃")))
        until("搜完") { plaza.now.cards.isNotEmpty() && !plaza.now.searching }
        assertEquals(emptyList<String>(), plaza.offline)
        assertTrue(noted.toString(), noted.single().startsWith("离线精标读不出来"))
    }

    /** 头一次读到一半，人又搜了别的：下一次照样读得出来，不是从此就没有了。 */
    @Test fun beingInterruptedWhileReadingIsNotTheEnd() = runBlocking {
        val queue = ArrayDeque<Runnable>()
        val slow = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queue += block
            }
        }
        val local = voices(disk = slow)
        val first = launch(start = CoroutineStart.UNDISPATCHED) { local.find("胡桃", null, CommunitySource.entries) }
        assertEquals("正要去读", 1, queue.size)
        first.cancel()
        while (queue.isNotEmpty()) queue.removeFirst().run()
        first.join()
        val second = async(start = CoroutineStart.UNDISPATCHED) { local.find("胡桃", null, CommunitySource.entries) }
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(3, second.await().cards.size)
    }

    /** VoiceModels 只能搜名字再对编号：翻得到后面几页，换得了写法；没翻完不说没有，编号不一样的不拿来顶替。 */
    @Test fun aRegisteredVoiceIsFoundByItsNumber() = runBlocking {
        val card = IndexKit.index(rows).find(SearchReader.shared.read("胡桃"), listOf(vm)).cards.single()
        val calls = ArrayList<Pair<String, Int>>()
        suspend fun look(vararg phrases: String, answer: (String, Int) -> ModelScopeCatalog.SearchResult): ModelScopeCatalog.ModelCard? {
            calls.clear()
            return LocalLookup.find(card, phrases.toList()) { ask -> calls += ask.lane.phrase to ask.page; answer(ask.lane.phrase, ask.page) }
        }
        val other = found(registered("abc124")).copy(last = false)
        assertEquals("在第二页", card.repoId, look("hutao") { _, page -> if (page == 2) found(registered("abc123")) else other }?.repoId)
        assertEquals("换一种写法才有", card.repoId, look("hutao", "hu tao") { phrase, _ -> if (phrase == "hu tao") found(registered("abc123")) else found(registered("abc124")) }?.repoId)
        assertEquals(listOf("hutao" to 1, "hu tao" to 1), calls)
        assertNull("翻完了都不是它", look("hutao") { _, _ -> found(registered("abc124")) })
        assertTrue("还有很多页，不能说没有", runCatching { look("hutao") { _, _ -> other } }.exceptionOrNull() is IOException)
        assertEquals(LocalLookup.PAGES, calls.size)
        val aya = checkNotNull(CharacterNames.fiction["东方Project" to "射命丸文"])
        assertTrue("那边先写名后写姓", "aya shameimaru" in LocalLookup.phrases(aya))
    }

    /** 诊断报告里只记花了多久、对上几张，不记搜了什么。 */
    @Test fun whatWasSearchedIsNotWrittenDown() = app { plaza ->
        plaza.ask("胡桃")
        plaza.ask("温柔的御姐")
        assertEquals("读一次，查两次", 3, noted.size)
        assertTrue(noted.toString(), noted.none { "胡桃" in it || "御姐" in it || "温柔" in it })
    }

    @Test fun aRealPersonGetsNothingFromHere() = runBlocking {
        val local = voices()
        val named = SearchReader.shared.read("爱莉安娜·格兰德")
        assertTrue("认得出是真人", named.real)
        assertEquals("连「去掉哪个就有」都不说", LocalHits.NONE, local.find(named.text, null, CommunitySource.entries))
        for (name in listOf("爱莉安娜·格兰德", "周杰伦")) assertEquals(name, 0, local.find(name, SearchOrder(SearchReader.shared.read(name)), CommunitySource.entries).cards.size)
    }

    @Test fun withoutASourceOfUpdatesNothingHappens() = runBlocking {
        voices().renew { true }
        assertEquals(emptyList<String>(), noted)
        assertFalse(File(root, "index").exists())
    }

    @Test fun theCardSaysWhatIsKnownAndNoMore() {
        val all = rows + IndexKit.One(ms, "a/one", "hutao_en.pth", "原神", "胡桃", "女声", "少女", listOf("元气", "可爱", "清亮"), listOf("英语"))
        val card = IndexKit.index(all).find(SearchReader.shared.read("胡桃"), listOf(ms)).cards.single()
        assertEquals("原神 · a/one", LocalText.from(card))
        assertEquals(listOf("女声", "少女", "元气", "清亮", "英语", "2 个文件"), LocalText.tags(card).map { it.text })
        val registered = IndexKit.index(rows).find(SearchReader.shared.read("胡桃"), listOf(vm)).cards.single()
        assertEquals("编号对人没用，不写", "原神", LocalText.from(registered))
        assertEquals("正在查来源…", LocalText.status(LocalShown(registered), visiting = true))
    }
}
