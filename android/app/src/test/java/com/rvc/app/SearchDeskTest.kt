/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-206：打字、拼音、删条件、挑联想、填词都不上网；点了搜索才去问，一次只问一轮，问的就是那一刻的条件。接线和应用里一样。 */
class SearchDeskTest {
    private val root = Files.createTempDirectory("desk").toFile()
    private var clock = 1_800_000_000_000L

    /** 上过几次网，问的是什么。 */
    private val calls = ArrayList<String>()
    private val said = ArrayList<String>()
    private val orders = ArrayList<SearchOrder?>()

    /** 名字是编的：甲真人乙是真人。 */
    private val fake = object : RealNames {
        override fun realAt(text: String, at: Int): Int = if (text.startsWith("甲真人乙", at)) 4 else 0
        override fun isReal(latin: String, alone: Boolean): Boolean = latin == "realperson"
    }
    private val reader = SearchReader(real = fake)

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    private inner class App(scope: CoroutineScope, work: CoroutineDispatcher) {
        val place = LibraryPlace(::boxChanged)
        val plaza = CommunityPlaza(
            scope, PlazaShelf({ File(root, "stars.json") }, { File(root, "lists") }) { clock },
            search = { ask, _ ->
                calls += "${ask.lane.source.label} ${ask.lane.phrase}"
                ModelScopeCatalog.SearchResult(emptyList(), emptyList(), received = 0, next = null, last = true)
            },
            look = { _, owner, name -> null.also { calls += "找 $owner/$name" } },
            notice = { }, now = { clock }, disk = Dispatchers.Unconfined,
        )
        val desk: SearchDesk = SearchDesk(
            scope, SearchHistory({ File(root, "past.json") }, { reader }) { clock },
            send = { text, order ->
                orders += order
                place.search(plaza, text, order)
            },
            put = { place.queries = place.queries.with(ModelSearchPolicy.COMMUNITY, it) }, notice = { said += it }, reader = { reader }, work = work, disk = Dispatchers.Unconfined,
        )
        private fun boxChanged(text: String, drafting: Boolean) = desk.follow(text, drafting)
        val now get() = desk.view.value
        val box get() = place.queries[ModelSearchPolicy.COMMUNITY]
        val labels get() = now.intent.wishes.joinToString(" ") { it.label }

        /** 键盘打进来的字：框里先变，再告诉搜索框。 */
        fun key(text: String, composing: Boolean = false) {
            place.queries = place.queries.with(ModelSearchPolicy.COMMUNITY, text)
            desk.typed(text, composing)
        }

        suspend fun type(text: String) {
            key(text)
            rest()
        }

        /** 停下手，等它算完。 */
        suspend fun rest() {
            delay(SearchDesk.REST_MS + 20)
            until("算完") { now.settled }
        }

        private var seen = 0

        /** 点了搜索以后，等它送出去、问完。 */
        suspend fun answered() {
            until("送出去") { orders.size > seen }
            seen = orders.size
            quiet()
        }

        suspend fun quiet() = until("搜完") { !plaza.view.value.searching && !plaza.view.value.loadingMore }
    }

    private suspend fun until(what: String, done: () -> Boolean) {
        try {
            withTimeout(5_000) { while (!done()) delay(1) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("等不到：$what", e)
        }
    }

    /** 打开应用、停在社区广场，默认那份已经摆好。 */
    private fun app(work: CoroutineDispatcher = Dispatchers.Unconfined, use: suspend App.() -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            App(scope, work).run {
                place.tab = ModelSearchPolicy.COMMUNITY
                place.open(plaza) { }
                quiet()
                desk.warmUp().join()
                assertEquals("光是打开这一页，不上网", emptyList<String>(), calls)
                use()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun nothingButTheSearchKeyTouchesTheNetwork() = app {
        desk.focused()
        for (text in listOf("温", "温柔", "温柔的御", "温柔的御姐", "ht", "hutao", "胡逃", "")) type(text)
        type("温柔的御姐唱歌")
        desk.togglePanel()
        desk.toggle(WishField.STYLE, "甜美")
        rest()
        desk.drop(now.intent.wishes.first { it.value == "御姐" })
        rest()
        desk.restore()
        rest()
        type("ht")
        desk.fill(now.rows.first())
        rest()
        desk.close()
        desk.focused()
        desk.clear()
        repeat(2) {
            place.open(plaza) { }
            clock += PlazaHeld.FRESH_MS
            place.back(plaza)
        }
        delay(20)
        assertEquals("打字、删条件、填词、切来切去，一次网也没上", emptyList<String>(), calls)
        type("胡桃")
        desk.enter()
        answered()
        assertEquals("点了搜索，每家一句", listOf("HuggingFace rvc hu tao", "VoiceModels hutao", "魔搭 RVC 胡桃"), calls.sorted())
    }

    /** 点一部作品就是搜这部作品，和角色同名的也一样。 */
    @Test fun tappingAWorkSearchesThatWork() = app {
        desk.ask("原神")
        answered()
        assertEquals("原神" to "原神", box to labels)
        desk.ask("索尼克")
        answered()
        val wish = orders.last()!!.intent.wishes.single()
        assertEquals("说的是作品，不是那个角色", WishField.WORK to "索尼克", wish.field to wish.value)
        delay(20)
        assertEquals("历史里照字念会变成那个角色的，不记", listOf("原神"), now.past.entries.map { it.words })
        assertEquals("索尼克", box)
        type("胡桃")
        assertEquals("接着打别的，不带着它", "胡桃", labels)
    }

    /** 点了作品，还没拆完就接着打字：听后来打的，不把他的字冲掉。 */
    @Test fun aLateTapNeverReplacesNewerWords() {
        val work = Held()
        app(work) {
            work.open = false
            desk.ask("原神")
            until("在拆") { work.waiting == 1 }
            key("胡桃")
            work.open()
            delay(SearchDesk.REST_MS + 30)
            until("算完") { now.settled }
            assertEquals("胡桃" to 0, box to orders.size)
        }
    }

    @Test fun lettersStillBeingSpelledAreNotWords() = app {
        type("温柔")
        key("温柔hu", composing = true)
        delay(SearchDesk.REST_MS + 20)
        assertTrue(now.composing && !now.settled)
        assertEquals("还在拼：条件和联想不动", "温柔", labels)
        desk.enter()
        delay(20)
        assertEquals("这一下是选字，不是搜索", 0, orders.size)
        key("温柔胡桃", composing = false)
        rest()
        assertEquals("胡桃 温柔", labels)
        desk.enter()
        answered()
        assertEquals(1, orders.size)
        assertEquals("温柔胡桃", orders.single()!!.text)
    }

    @Test fun fastTypingIsReadOnce() {
        val work = Held()
        app(work) {
            work.open = false
            key("胡")
            key("胡桃")
            key("胡桃唱")
            delay(SearchDesk.REST_MS + 30)
            assertEquals("连着打的那几个字只算一次", 1, work.waiting)
            assertFalse(now.settled)
            key("甘雨")
            desk.drop(Wish(WishField.CHARACTER, "胡桃"))
            delay(SearchDesk.REST_MS + 30)
            work.open()
            until("算完") { now.settled }
            assertEquals("迟到的那次写不进来", "甘雨", labels)
            assertTrue(now.edits.none)
        }
    }

    @Test fun pressingTwiceIsOneSearchAndLaterEditsDoNotChangeIt() {
        val work = Held()
        app(work) {
            type("温柔的御姐")
            work.open = false
            desk.search()
            desk.search()
            until("在拆") { work.waiting == 1 }
            key("温柔的御姐唱歌")
            work.open()
            until("送出去") { orders.isNotEmpty() }
            answered()
            assertEquals(1, orders.size)
            assertEquals("搜的是点下去那一刻的字", "温柔的御姐" to "御姐 温柔", orders.single()!!.let { it.text to it.intent.words })
            assertEquals("后来接着打的字还在框里", "温柔的御姐唱歌", box)
            assertEquals(3, calls.size)
            rest()
            assertEquals("唱歌 御姐 温柔", labels)
            assertTrue("和搜过的不一样了，说一声", SearchText.changed(plaza.view.value.order, now))
        }
    }

    @Test fun aRemovedConditionStaysRemovedAndIsNotSent() = app {
        type("温柔的御姐")
        desk.drop(now.intent.wishes.single { it.value == "御姐" })
        rest()
        type("温柔的御姐唱歌")
        assertEquals("接着打，不冒出来", "唱歌 温柔", labels)
        desk.search()
        answered()
        assertTrue("没有一家收到去掉的那个：$calls", calls.none { "御姐" in it || "female" in it })
        assertFalse("搜完了还是去掉的", SearchText.changed(plaza.view.value.order, now))
        type("温柔的")
        type("温柔的御姐")
        assertEquals("那几个字删了重打，才重新认", "御姐 温柔", labels)
    }

    @Test fun conditionsCanBePickedWithoutTyping() = app {
        desk.focused()
        desk.togglePanel()
        desk.toggle(WishField.GENDER, SearchWords.FEMALE)
        rest()
        desk.toggle(WishField.SCENE, SearchWords.SING)
        rest()
        assertEquals("唱歌 女声", labels)
        desk.search()
        answered()
        assertEquals(listOf("HuggingFace rvc female singing", "VoiceModels singer", "魔搭 RVC 女声 唱歌"), calls.sorted())
        for (style in listOf("温柔", "甜美", "可爱", "元气")) {
            desk.toggle(WishField.STYLE, style)
            rest()
        }
        desk.toggle(WishField.STYLE, "高冷")
        rest()
        assertEquals("唱歌 女声 温柔 甜美 可爱 元气", labels)
        assertEquals("风格最多挑 4 个，先去掉一个", said.single())
    }

    @Test fun aSuggestionIsSearchedOrOnlyFilledIn() = app {
        type("ht 唱歌")
        val row = now.rows.first { it.title == "胡桃" }
        desk.fill(row)
        assertEquals("箭头只填字", "胡桃 唱歌", box)
        rest()
        assertEquals("唱歌 胡桃", labels)
        assertTrue(now.open && calls.isEmpty())
        type("ht")
        desk.choose(now.rows.first())
        answered()
        assertEquals("点那一行就搜", listOf("HuggingFace rvc hu tao", "VoiceModels hutao", "魔搭 RVC 胡桃"), calls.sorted())
        assertEquals("胡桃", box)
        assertFalse("搜了就收起来", now.open)
    }

    @Test fun theWordsAsTypedCanStillBeSent() = app {
        type("胡逃")
        val raw = now.rows.last()
        assertEquals(Suggestion.Kind.RAW, raw.kind)
        desk.choose(raw)
        answered()
        assertEquals("照原话问；VoiceModels 上没有中文名，不去凑数", listOf("HuggingFace 胡逃", "魔搭 胡逃"), calls.sorted())
        assertEquals("VoiceModels 上没有对应的说法，这次没去问。", SearchText.skipped(plaza.view.value.plan))
        assertTrue("没认出来的话不记", now.past.entries.isEmpty())
    }

    @Test fun pickingWhichWorkSticksToTheSearch() = app {
        type("露西")
        desk.choose(now.rows.first { it.note == "重返未来：1999" })
        until("送出去") { orders.isNotEmpty() }
        assertEquals(setOf("重返未来：1999"), orders.single()!!.intent.wishes.single().works)
    }

    @Test fun aRealPersonIsNeverSent() = app {
        type("像甲真人乙那样温柔的")
        assertTrue(now.intent.real && now.rows.isEmpty())
        desk.search()
        until("回一句") { said.isNotEmpty() }
        assertEquals(SearchText.REAL, said.single())
        assertTrue(calls.isEmpty() && orders.isEmpty() && now.past.entries.isEmpty())
        assertTrue("字还在，能接着改", now.open && box == "像甲真人乙那样温柔的")
        desk.search(raw = true)
        until("照原话也不行") { said.size == 2 }
        desk.search(nameless = true)
        answered()
        assertEquals("去掉名字，只按别的条件搜", "温柔", orders.single()!!.intent.words)
        assertTrue("名字没发出去：$calls", calls.isNotEmpty() && calls.none { "真人" in it || "甲" in it })
        type("realperson")
        desk.search(nameless = true)
        until("没有别的条件") { said.size == 3 }
        assertEquals(1, orders.size)
        until("存完") { now.past.entries.isNotEmpty() }
        assertEquals("历史里没有名字", listOf("温柔"), now.past.entries.map { it.words })
        assertFalse("甲真人乙" in File(root, "past.json").readText())
    }

    @Test fun twoThatDisagreeAreAskedAbout() = app {
        type("御姐 少年")
        desk.search()
        until("回一句") { said.isNotEmpty() }
        assertEquals("「御姐」和「少年」对不上，先点一个", said.single())
        assertTrue(calls.isEmpty())
        desk.settle(WishField.VOICE, "少年")
        rest()
        assertEquals("少年", labels)
        desk.search()
        answered()
        assertEquals("少年", orders.single()!!.intent.words)
    }

    @Test fun linksAndChipsGoTheOldWay() = app {
        type("https://modelscope.cn/models/someone/voices")
        assertTrue("链接不拆成条件", now.intent.plain && now.rows.isEmpty())
        desk.search()
        until("去找") { calls.isNotEmpty() }
        assertEquals(listOf("找 someone/voices"), calls)
        assertNull(orders.single())
        answered()
        calls.clear()
        desk.chip("虚拟歌姬")
        place.search(plaza, "虚拟歌姬")
        quiet()
        assertTrue("常用词还是问挑好的那几句：$calls", calls.size > 3)
        assertNull(plaza.view.value.order)
        assertFalse(SearchText.shows(now))
        assertTrue("网址和常用词都不记", now.past.entries.isEmpty())
    }

    /** 点导入卡上的词填进来，再取消：字、条件都回到原样，一次网也没上。 */
    @Test fun aDraftPutsEverythingBack() = app {
        type("温柔的御姐")
        desk.drop(now.intent.wishes.single { it.value == "御姐" })
        rest()
        desk.search()
        answered()
        calls.clear()
        place.draft("少女 古风")
        rest()
        assertEquals("少女 古风", labels)
        assertEquals("替人填的，不弹联想", false, now.open)
        place.draft("元气")
        repeat(2) {
            place.open(plaza) { }
            place.back(plaza)
        }
        place.undraft()
        rest()
        assertEquals("温柔的御姐" to "温柔", box to labels)
        assertFalse("条件和搜过的那份对得上", SearchText.changed(plaza.view.value.order, now))
        assertEquals(emptyList<String>(), calls)
    }

    @Test fun whatWasSearchedIsRememberedAndCanBeDropped() = app {
        for (text in listOf("温柔的御姐", "胡桃", "没人认得的几个字")) {
            type(text)
            desk.search()
            answered()
        }
        until("存完") { now.past.entries.size == 2 }
        assertEquals("记的是认得的词，不是原话", listOf("胡桃", "御姐 温柔"), now.past.entries.map { it.words })
        desk.focused()
        desk.clear()
        rest()
        assertEquals(2, now.before.size)
        type("御")
        val row = now.rows.first { it.kind == Suggestion.Kind.HISTORY }
        desk.choose(row)
        until("再搜") { orders.size == 4 }
        assertEquals("御姐 温柔", orders.last()!!.intent.words)
        desk.forget(now.past.entries.first { it.words == "胡桃" })
        until("删一条") { now.past.entries.map { it.words } == listOf("御姐 温柔") }
        desk.record(false)
        until("关了就清空") { now.past.entries.isEmpty() && !now.past.on }
        type("甘雨")
        desk.search()
        until("搜了") { orders.size == 5 }
        delay(20)
        assertTrue("关着不记", now.past.entries.isEmpty())
    }

    /** 关上就先排着队，打开才往下做。 */
    private class Held : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        var open = true
        val waiting get() = queue.size

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (open) block.run() else queue += block
        }

        fun open() {
            open = true
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }
}
