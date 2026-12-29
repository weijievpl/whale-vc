/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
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

/** T-206：按条件搜的那份列表。一家一句，扩大才多问；没答上来的单独再问；少一个条件就是另一份。 */
class SmartPlazaTest {
    private val root = Files.createTempDirectory("smart").toFile()
    private var clock = 1_800_000_000_000L
    private val asked = ArrayList<CommunityAsk>()
    private var answer: suspend (CommunityAsk) -> ModelScopeCatalog.SearchResult = { ask -> page(ask, "a") }

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    /** 每张是谁传的。平时各有各的作者，不会折起来。 */
    private var owner: (String) -> String = { it }

    /** 名字里带上是第几家、哪句、第几页来的，好认。 */
    private fun page(ask: CommunityAsk, vararg names: String, last: Boolean = true) = ModelScopeCatalog.SearchResult(
        names.map { name ->
            val id = "$name-${ask.lane.source.ordinal}-${ask.lane.phrase.hashCode().toUInt()}-${ask.page}"
            ModelScopeCatalog.ModelCard("${owner(id)}/$id", id, owner(id), null, 1, null, null, emptyList(), null, "https://modelscope.cn/models/${owner(id)}/$id", source = ask.lane.source)
        },
        emptyList(), received = names.size, next = if (last) null else "to${ask.page + 1}", last = last,
    )

    private fun app(use: suspend (CommunityPlaza) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            use(
                CommunityPlaza(
                    scope, PlazaShelf({ File(root, "stars.json") }, { File(root, "lists") }) { clock },
                    search = { ask, _ ->
                        asked += ask
                        answer(ask)
                    },
                    look = { _, _, _ -> null }, notice = { }, now = { clock }, disk = Dispatchers.Unconfined,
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
    private suspend fun CommunityPlaza.ask(text: String, edits: WishEdits = WishEdits()) {
        submit(SearchOrder(SearchReader.shared.read(text, edits)))
        settle()
    }

    private val CommunityPlaza.names get() = view.value.cards.map { it.name }
    private fun phrases() = asked.map { it.lane.phrase }.sorted()

    @Test fun oneSentenceEachAndMoreOnlyWhenAsked() = app { plaza ->
        plaza.ask("温柔的御姐，打游戏用")
        assertEquals(listOf("RVC 御姐 温柔", "female", "rvc female soft"), phrases())
        assertEquals("温柔的御姐，打游戏用", plaza.view.value.asked)
        assertEquals(listOf("RVC 女声", "rvc female"), plaza.view.value.wider.map { it.phrase }.sorted())
        val before = plaza.names
        asked.clear()
        plaza.widen()
        plaza.settle()
        assertEquals("魔搭和 HuggingFace 各补一句，问过的不再问", listOf("RVC 女声", "rvc female"), phrases())
        assertEquals("新的接在后面，原来的不动", before, plaza.names.take(before.size))
        assertEquals(before.size + 2, plaza.names.size)
        assertTrue("扩大过就没有更宽的了", plaza.view.value.wider.isEmpty())
        asked.clear()
        plaza.widen()
        delay(20)
        assertEquals(0, asked.size)
    }

    @Test fun loadingMoreTurnsOnePageAtATime() = app { plaza ->
        // 全是同一位作者的，后面来的都折起来了：点常用词搜的会替人接着翻，这里不会。
        owner = { "same" }
        answer = { ask -> page(ask, "a", "b", "c", last = false) }
        plaza.ask("御姐")
        asked.clear()
        plaza.more()
        plaza.settle()
        assertEquals("按条件搜的，点一次每家只翻一页", listOf(2, 2, 2), asked.map { it.page })
    }

    @Test fun onlyTheOnesThatFailedAreAskedAgain() = app { plaza ->
        answer = { ask -> if (ask.lane.source == CommunitySource.HUGGINGFACE) error("timeout") else page(ask, "a", last = false) }
        plaza.ask("御姐")
        assertEquals(setOf(CommunitySource.HUGGINGFACE), plaza.view.value.results.issues.keys.map { it.source }.toSet())
        val before = plaza.names
        answer = { ask -> page(ask, "b") }
        asked.clear()
        plaza.retry()
        plaza.settle()
        assertEquals("别家的不重来，也不往后翻", listOf(CommunitySource.HUGGINGFACE to 1), asked.map { it.lane.source to it.page })
        assertTrue(plaza.view.value.results.issues.isEmpty() && plaza.names.containsAll(before) && plaza.names.size == before.size + 1)
        asked.clear()
        plaza.retry()
        delay(20)
        assertEquals("都答上来了，没有可重试的", 0, asked.size)
    }

    @Test fun oneThatNeverAnswersIsGivenUp() = runBlocking {
        val lanes = SearchOrder(SearchReader.shared.read("御姐")).plan(CommunitySource.entries.toList()).first
        val parts = ArrayList<Int>()
        val got = CommunityResults.of(lanes).next(ModelScopeCatalog.SortBy.DOWNLOADS, patienceMs = 20, deadlineMs = 120, early = { parts += it.cards.size }) { ask ->
            if (ask.lane.source == CommunitySource.MODELSCOPE) awaitCancellation() else page(ask, "a")
        }
        assertEquals("先答的先摆", 2, parts.first())
        assertEquals("到点就算它没答上来，不一直转圈", listOf(CommunitySource.MODELSCOPE), got.issues.keys.map { it.source })
        assertEquals(2, got.cards.size)
    }

    @Test fun whatWasRefusedIsNotShownButCounted() = app { plaza ->
        answer = { ask -> if (ask.lane.source == CommunitySource.MODELSCOPE) page(ask, "甜美御姐", "sweet.lady", "御姐") else page(ask) }
        plaza.ask("御姐，不要甜美")
        assertEquals(1, plaza.names.size)
        assertTrue(plaza.names.single().startsWith("御姐"))
        assertEquals("按「不要」拿掉了 2 个。", SearchText.refused(plaza.view.value))
        plaza.ask("御姐")
        assertEquals("没说不要，就都在", 3, plaza.names.size)
        assertNull(SearchText.refused(plaza.view.value))
    }

    @Test fun oneConditionLessIsAnotherList() {
        val whole = SearchReader.shared.read("温柔的御姐")
        val without = WishEdits().without(whole.wishes.single { it.value == "御姐" })
        answer = { ask -> if (ask.lane.source == CommunitySource.VOICE_MODELS) page(ask) else page(ask, "a") }
        app { plaza ->
            plaza.ask("温柔的御姐")
            val first = plaza.names
            asked.clear()
            plaza.ask("温柔的御姐", without)
            assertEquals("去掉御姐，重新去问", listOf("RVC 温柔", "rvc soft"), phrases())
            asked.clear()
            plaza.ask("御姐，温柔")
            assertEquals("条件一样的那份拿来就用", first, plaza.names)
            assertEquals(0, asked.size)
        }
        app { plaza ->
            plaza.ask("温柔的御姐")
            assertEquals("重启以后也还在，十分钟内不用再问", 0, asked.size)
            assertEquals(2, plaza.names.size)
            clock += PlazaHeld.FRESH_MS
            plaza.freshen()
            assertTrue("放久了说一声", plaza.view.value.aged)
            assertEquals("这是之前搜到的，再搜一次就换新的。", SearchText.above(plaza.view.value))
            assertEquals(0, asked.size)
        }
    }

    @Test fun pressingAgainWhileItIsSearchingDoesNothing() = app { plaza ->
        val gate = CompletableDeferred<Unit>()
        answer = { ask -> gate.await(); page(ask, "a") }
        val order = SearchOrder(SearchReader.shared.read("御姐"))
        plaza.submit(order)
        until("问出去") { asked.size == 3 }
        plaza.submit(order)
        plaza.submit(SearchOrder(SearchReader.shared.read("御姐音")))
        delay(20)
        assertEquals(3, asked.size)
        gate.complete(Unit)
        plaza.settle()
        plaza.submit(order)
        until("搜完再点，就是要新的") { asked.size == 6 }
        plaza.settle()
    }

    @Test fun goingBackToTypingStopsTheNextPage() = app { plaza ->
        answer = { ask -> page(ask, "a", last = false) }
        plaza.ask("御姐")
        val before = plaza.names
        val gate = CompletableDeferred<Unit>()
        answer = { ask -> gate.await(); page(ask, "late") }
        plaza.more()
        until("在翻") { plaza.view.value.loadingMore }
        plaza.rest()
        gate.complete(Unit)
        delay(20)
        assertFalse(plaza.view.value.loadingMore)
        assertEquals("摆出来的都在，迟到的不算", before, plaza.names)
        assertTrue("还能接着翻", plaza.view.value.results.more)
    }

    @Test fun conditionsFollowWhenTheSiteChanges() = app { plaza ->
        plaza.ask("胡桃")
        asked.clear()
        plaza.pick(plaza.view.value.pick.copy(source = CommunitySource.HUGGINGFACE))
        plaza.settle()
        assertEquals("只问选中的那家，还是那几个条件", listOf("rvc hu tao"), phrases())
        plaza.submit("虚拟歌姬")
        plaza.settle()
        assertNull("点了常用词，条件就不算了", plaza.view.value.order)
    }
}
