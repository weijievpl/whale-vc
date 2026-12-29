/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.nio.file.Files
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

/** T-197：点导入成功卡上的搜索词，只是把字填进搜索框：怎么来回切都不上网，人点了搜索才搜，而且只搜一次。 */
class LibraryDraftTest {
    private val root = Files.createTempDirectory("draft").toFile()
    private val place = LibraryPlace()
    private var clock = 1_800_000_000_000L

    /** 上过几次网：搜索、找仓库、看官方目录，都记在这。 */
    private val calls = ArrayList<String>()

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    private fun app(use: suspend (CommunityPlaza) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            use(
                CommunityPlaza(
                    scope, PlazaShelf({ File(root, "stars.json") }, { File(root, "lists") }) { clock },
                    search = { ask, _ ->
                        calls += "搜 ${ask.lane.source} ${ask.lane.phrase}"
                        ModelScopeCatalog.SearchResult(emptyList(), emptyList(), received = 0, next = null, last = true)
                    },
                    look = { _, owner, name -> null.also { calls += "找 $owner/$name" } },
                    notice = { }, now = { clock }, disk = Dispatchers.Unconfined,
                ),
            )
        } finally {
            scope.cancel()
        }
    }

    private suspend fun CommunityPlaza.settle() = withTimeout(5_000) { while (view.value.let { it.asked == null || it.searching || it.loadingMore }) delay(1) }

    /** 切走又回来、转屏、去别的应用再回来，页面会做的那几件事。 */
    private suspend fun wander(plaza: CommunityPlaza) {
        repeat(2) {
            place.open(plaza) { calls += "官方目录" }
            place.back(plaza)
            clock += PlazaHeld.FRESH_MS
            place.back(plaza)
            delay(10)
        }
    }

    @Test fun fillingTheBoxNeverTouchesTheNetwork() = app { plaza ->
        place.draft("少女 古风")
        assertTrue(place.drafting)
        assertEquals(ModelSearchPolicy.COMMUNITY, place.tab)
        assertEquals("少女 古风", place.queries[ModelSearchPolicy.COMMUNITY])
        wander(plaza)
        assertEquals("一个请求都没有", emptyList<String>(), calls)
        assertNull(plaza.view.value.asked)
    }

    @Test fun anOldListIsNotRefreshedBehindTheDraft() = app { plaza ->
        place.tab = ModelSearchPolicy.COMMUNITY
        place.queries = place.queries.with(ModelSearchPolicy.COMMUNITY, "胡桃")
        place.open(plaza) { calls += "官方目录" }
        plaza.settle()
        assertTrue(calls.size > 1)
        calls.clear()
        place.draft("原神 唱歌")
        wander(plaza)
        assertEquals("以前搜过的那份放旧了，这时也不去换新", emptyList<String>(), calls)
        assertEquals("搜过的还记着", "胡桃", plaza.view.value.asked)
    }

    @Test fun searchingIsDoneOnceAndOnlyByHand() = app { plaza ->
        place.draft("原神")
        place.search(plaza, "原神")
        assertFalse(place.drafting)
        assertTrue("搜出来是新的一列，从头看", place.fromTop)
        plaza.settle()
        val once = calls.toList()
        assertTrue(once.isNotEmpty())
        assertEquals("同一句没有问两遍", once.distinct(), once)
        place.open(plaza) { }
        place.back(plaza)
        delay(10)
        assertEquals("页面跟着重新打开，不会再搜一遍", once, calls)
        assertEquals("原神", plaza.view.value.asked)
    }

    @Test fun cancellingGoesBackToWhereItWas() = app { plaza ->
        place.queries = place.queries.with(ModelSearchPolicy.MINE, "我的").with(ModelSearchPolicy.COMMUNITY, "胡桃")
        place.leave(ModelSearchPolicy.COMMUNITY, LibraryPlace.Spot(7, 30))
        place.draft("原神")
        place.draft("少女 古风")
        place.undraft()
        assertEquals("连点两个词，回去还是最早那里", listOf("我的", "胡桃"), listOf(place.queries[ModelSearchPolicy.MINE], place.queries[ModelSearchPolicy.COMMUNITY]))
        assertEquals(ModelSearchPolicy.MINE, place.tab)
        assertEquals("滚到哪也没动", LibraryPlace.Spot(7, 30), place.spot(ModelSearchPolicy.COMMUNITY))
        assertFalse(place.drafting || place.fromTop)
        place.undraft()
        assertEquals("再点一下没有动静", ModelSearchPolicy.MINE, place.tab)
        assertNull(plaza.view.value.asked)
    }

    /** 框里原来就有没搜过的字：取消只是放回去，不顺手替人搜了。 */
    @Test fun cancellingDoesNotSearchWhatWasOnlyTyped() = app { plaza ->
        place.tab = ModelSearchPolicy.COMMUNITY
        place.queries = place.queries.with(ModelSearchPolicy.COMMUNITY, "胡桃")
        place.open(plaza) { }
        plaza.settle()
        place.queries = place.queries.with(ModelSearchPolicy.COMMUNITY, "原神")
        calls.clear()
        place.draft("少女 古风")
        place.open(plaza) { calls += "官方目录" }
        place.undraft()
        place.open(plaza) { calls += "官方目录" }
        delay(10)
        assertEquals(emptyList<String>(), calls)
        assertEquals("字还在框里，列表还是搜过的那份", listOf("原神", "胡桃"), listOf(place.queries[ModelSearchPolicy.COMMUNITY], plaza.view.value.asked))
        place.open(plaza) { }
        plaza.settle()
        assertEquals("以后自己切回来，照旧替人搜", "原神", plaza.view.value.asked)
    }

    @Test fun lookingAtMyVoicesMeanwhileKeepsTheDraft() = app { plaza ->
        place.draft("原神")
        place.tab = ModelSearchPolicy.MINE
        assertFalse("看的是自己的音色，照常", place.drafting)
        place.open(plaza) { calls += "官方目录" }
        assertEquals(listOf("官方目录"), calls)
        place.tab = ModelSearchPolicy.COMMUNITY
        assertTrue("切回来，还是没搜的那份", place.drafting)
        calls.clear()
        wander(plaza)
        assertEquals(emptyList<String>(), calls)
    }
}
