/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ModelScopeCatalog.FileKind
import com.rvc.app.RepoSift.Row
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-197：几百个音色堆在一层的仓库，按作品、语种、版本挑；什么时候该有、数得对不对、换仓库和打字飞快时乱不乱。 */
class RepoSiftTest {
    private val root = Files.createTempDirectory("repo-sift").toFile()
    private var clock = 1_800_000_000_000L
    private val asked = ArrayList<String>()

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    private fun card(name: String) = ModelScopeCatalog.ModelCard("u/$name", name, "u", null, null, null, null, emptyList(), null, "https://modelscope.cn/models/u/$name")

    private fun file(path: String, sha: String = "a".repeat(64)) =
        ModelHubNetwork.ModelScopeFile(ModelScopeCatalog.ModelFile(path, path.substringAfterLast('/'), 57_000_000L, sha, FileKind.of(path)!!, "https://modelscope.cn/file"), sha)

    private fun voices(paths: List<String>, whole: Boolean = true) = RepoVoices.of(paths.map { file(it) }, whole, card("voices"))

    /** 30 个原神日语 v2、10 个铁道英语 v1、4 个原神两种语言没写版本、6 个什么都没写。 */
    private val mixed = (1..30).map { "genshin_c${it}_jp_v2.pth" } + (1..10).map { "hsr_c${it}_en_v1.pth" } + (1..4).map { "genshin_b${it}_en_and_jp.pth" } + (1..6).map { "speaker$it.pth" }

    private fun RepoSift.Shown.line(row: Row) = lines.single { it.row == row }.let { line -> line.all to line.chips.map { "${it.value} ${it.count}" } }

    // ---- 什么时候该有 ----

    @Test fun onlyALargeFlatCompleteListIsSorted() {
        fun flat(count: Int, folder: String = "") = (1..count).map { "${folder}genshin_c${it}_jp.pth" }
        assertNull("40 个还看得过来", voices(flat(40)).sift)
        assertNotNull(voices(flat(41)).sift)
        assertNotNull("大家都套在同一层里的，那一层不算", voices(flat(41, "weights/v2/")).sift)
        assertNull("有真的文件夹就按文件夹来", voices(flat(40) + "其他/a.pth").sift)
        assertNull(voices(flat(41, "a/") + flat(41, "b/")).sift)
        assertNull("索引不算音色", voices(flat(40) + (1..100).map { "x$it.index" }).sift)
        assertNull("训练存档、运行环境不算", voices(flat(40) + "G_100.pth" + "密码.zip" + "ai_runtime_cuda.zip").sift)
        val unsure = RepoVoices.of(flat(40).map { file(it) } + file("genshin_x_jp.pth", sha = ""), true, card("voices"))
        assertNull("没法确认是不是原版的下不了，不算数", unsure.sift)
        assertEquals("但还是列出来", 41, unsure.all.size)
        assertNotNull("压缩包也是音色", voices(flat(40) + "b.zip").sift)
        val cut = voices(flat(60), whole = false)
        assertNull("没列全的，不拿看得见的当全部", cut.sift)
        assertTrue(cut.partial)
        assertFalse(voices(flat(60)).partial)
        assertFalse("本来就没几个的不用提", voices(flat(10), whole = false).partial)
    }

    @Test fun nothingWrittenMeansNothingToChooseFrom() {
        val plain = requireNotNull(voices((1..50).map { "speaker$it.pth" }).sift)
        assertTrue(plain.blank)
        assertEquals(emptyList<RepoSift.Line>(), plain.first.lines)
        val same = requireNotNull(voices((1..50).map { "genshin_c${it}_jp_v2.pth" }).sift)
        assertTrue("大家都一样，也挑不出区别", same.blank)
        val versions = requireNotNull(voices((1..50).map { "genshin_c${it}_jp${if (it > 9) "_v2" else ""}.pth" }).sift)
        assertEquals("只有版本分得开，就只摆这一行", listOf(Row.VERSION), versions.first.lines.map { it.row })
    }

    // ---- 数得对不对 ----

    @Test fun eachLineCountsWhatTheOtherLinesLeave() {
        val sift = requireNotNull(voices(mixed).sift)
        val first = sift.first
        assertEquals(50, first.voices.size)
        assertEquals("多的在前，没写的最后", 50 to listOf("原神 34", "崩坏：星穹铁道 10", "未标注 6"), first.line(Row.WORK))
        assertEquals("写着两种语言的，两边都算", 50 to listOf("日语 34", "英语 14", "未标注 6"), first.line(Row.SPEECH))
        assertEquals("版本照先后", 50 to listOf("v1 10", "v2 30", "未标注 10"), first.line(Row.VERSION))

        val genshin = sift.sift(RepoSift.Pick().tap(Row.WORK, "原神"), "")
        assertEquals(34, genshin.voices.size)
        assertEquals("自己这一行不受自己影响", 50 to listOf("原神 34", "崩坏：星穹铁道 10", "未标注 6"), genshin.line(Row.WORK))
        assertEquals(34 to listOf("日语 34", "英语 4", "未标注 0"), genshin.line(Row.SPEECH))
        assertEquals(34 to listOf("v1 0", "v2 30", "未标注 4"), genshin.line(Row.VERSION))

        val both = sift.sift(genshin.pick.tap(Row.SPEECH, "英语"), "b2")
        assertEquals("三行和搜的词一起算", listOf("genshin_b2_en_and_jp.pth"), both.voices.map { it.key })
        assertEquals(1 to listOf("v1 0", "v2 0", "未标注 1"), both.line(Row.VERSION))
        assertEquals(0, sift.sift(RepoSift.Pick().tap(Row.WORK, "原神").tap(Row.VERSION, "v1"), "").voices.size)
    }

    @Test fun tappingTheSameChipAgainLetsGo() {
        val lit = RepoSift.Pick().tap(Row.WORK, "原神").tap(Row.VERSION, "v2")
        assertEquals(mapOf(Row.VERSION to "v2"), lit.tap(Row.WORK, "原神").lit)
        assertEquals("换一颗", "鸣潮", lit.tap(Row.WORK, "鸣潮").lit[Row.WORK])
        assertEquals("点「全部」", mapOf(Row.WORK to "原神"), lit.tap(Row.VERSION, null).lit)
    }

    /** 和一条条老实数出来的比，每一种点法都要一样。 */
    @Test fun fiveThousandVoicesAddUp() {
        val works = listOf("genshin", "hsr", "")
        val speeches = listOf("jp", "en", "zh", "")
        val versions = listOf("v1", "v2", "")
        val paths = (0 until 5_000).map { i ->
            listOf(works[i % 3], "c$i", speeches[i / 3 % 4], versions[i / 12 % 3]).filter { it.isNotEmpty() }.joinToString("_") + if (i % 7 == 0) ".zip" else ".pth"
        }
        val sift = requireNotNull(voices(paths).sift)
        val names = mapOf(Row.WORK to listOf("原神", "崩坏：星穹铁道", RepoSift.UNMARKED), Row.SPEECH to listOf("日语", "英语", "中文", RepoSift.UNMARKED), Row.VERSION to listOf("v1", "v2", RepoSift.UNMARKED))
        fun at(i: Int, row: Row) = names.getValue(row)[when (row) { Row.WORK -> i % 3; Row.SPEECH -> i / 3 % 4; Row.VERSION -> i / 12 % 3 }]
        for (work in names.getValue(Row.WORK) + null) for (speech in names.getValue(Row.SPEECH) + null) for (version in names.getValue(Row.VERSION) + null) {
            val pick = RepoSift.Pick(listOf(Row.WORK to work, Row.SPEECH to speech, Row.VERSION to version).mapNotNull { (row, value) -> value?.let { row to it } }.toMap())
            val got = sift.sift(pick, "")
            val wanted = paths.indices.filter { i -> pick.lit.all { (row, value) -> at(i, row) == value } }
            assertEquals("$pick", wanted.map { paths[it] }, got.voices.map { it.key })
            for (line in got.lines) {
                val rest = paths.indices.filter { i -> pick.lit.all { (row, value) -> row == line.row || at(i, row) == value } }
                assertEquals("$pick ${line.row}", rest.size, line.all)
                assertEquals("$pick ${line.row}", rest.groupingBy { at(it, line.row) }.eachCount(), line.chips.filter { it.count > 0 }.associate { it.value to it.count })
            }
        }
    }

    @Test fun aNewWordStopsTheOldCount() {
        val sift = requireNotNull(voices((1..5_000).map { "genshin_c${it}_jp.pth" } + mixed).sift)
        var checks = 0
        assertTrue(runCatching { sift.sift(RepoSift.Pick(), "c") { if (++checks == 3) error("换词了") } }.isFailure)
        assertEquals("说停就停，没有数完", 3, checks)
    }

    // ---- 打开着的仓库 ----

    /** 后台那条线程，想让它什么时候干活就什么时候干。 */
    private class Slow : CoroutineDispatcher() {
        var held = false
        val waiting = ArrayList<Runnable>()
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            if (held) waiting += block else block.run()
        }

        fun release() {
            held = false
            waiting.toList().also { waiting.clear() }.forEach { it.run() }
        }
    }

    private val sorting = Slow()
    private var answer: (ModelScopeCatalog.ModelCard) -> List<ModelHubNetwork.ModelScopeFile> = { mixed.map { path -> file(path) } + file("genshin_c1_jp_v2.index") }

    private fun app(use: suspend (RepoBrowser) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            use(
                RepoBrowser(
                    scope, RepoFileShelf({ root }) { clock }, now = { clock }, disk = Dispatchers.Unconfined, sorting = sorting,
                    fetch = { card, _ -> asked += card.name; ModelHubNetwork.ModelScopeFilesResult(answer(card), emptyList(), emptyList()) },
                ),
            )
        } finally {
            scope.cancel()
        }
    }

    private suspend fun until(what: String, done: () -> Boolean) = try {
        withTimeout(5_000) { while (!done()) delay(1) }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("等不到：$what", e)
    }

    private val RepoBrowser.seen get() = view.value!!
    private val RepoBrowser.shown get() = seen.sifted!!.voices.size
    private suspend fun RepoBrowser.opened(name: String) {
        open(card(name))
        until("列表来了") { view.value?.loading == false }
    }

    private suspend fun RepoBrowser.settled() = until("筛完了") { seen.sifted!!.let { it.pick == seen.lit && it.typed == seen.typed } }

    @Test fun choosingNeverAsksTheNetwork() = app { repos ->
        repos.opened("one")
        assertEquals(50, repos.shown)
        repos.tap(Row.WORK, "原神")
        repos.tap(Row.VERSION, "v2")
        repos.type("c1")
        repos.settled()
        assertEquals("c1 和 c10 到 c19", 11, repos.shown)
        repos.clear()
        repos.settled()
        assertEquals("一键清空，搜的词也清掉", listOf(50, "", RepoSift.Pick()), listOf(repos.shown, repos.seen.typed, repos.seen.lit))
        assertEquals("从头到尾只问过一次列表", listOf("one"), asked)
    }

    @Test fun whatIsNoLongerShownIsNoLongerPicked() = app { repos ->
        repos.opened("one")
        fun pick(key: String) = repos.pick(repos.seen.voices.all.single { it.key == key })
        pick("genshin_c2_jp_v2.pth")
        repos.useIndex(repos.seen.voices.indexes.single())
        repos.tap(Row.WORK, "原神")
        repos.settled()
        assertEquals("还看得见的不动，手挑的索引也不动", "genshin_c2_jp_v2.pth" to "genshin_c1_jp_v2.index", repos.seen.picked?.key to repos.seen.index?.metadata?.path)
        repos.tap(Row.VERSION, "v1")
        repos.settled()
        assertEquals(0, repos.shown)
        assertNull(repos.seen.picked)
        assertEquals("索引一起放下", IndexWish.Auto, repos.seen.wish)
        assertNull("看不见的不能下", repos.order())
    }

    @Test fun aSlowCountNeverOverwritesANewerOne() = app { repos ->
        repos.opened("one")
        sorting.held = true
        repos.type("c1")
        until("开始数了") { sorting.waiting.isNotEmpty() }
        repos.type("speaker")
        delay(20)
        assertEquals("新的没数完，先留着原来的", 50, repos.shown)
        sorting.release()
        repos.settled()
        assertEquals(6, repos.shown)

        sorting.held = true
        repos.tap(Row.WORK, "原神")
        until("又开始数了") { sorting.waiting.isNotEmpty() }
        val before = sorting.waiting.toList()
        sorting.waiting.clear()
        sorting.held = false
        answer = { mixed.map { path -> file("$path".replace("genshin", "hsr")) } }
        repos.opened("two")
        before.forEach { it.run() }
        delay(20)
        assertEquals("换了仓库，上一个仓库数出来的不会摆进来", listOf(50, RepoSift.Pick(), ""), listOf(repos.shown, repos.seen.lit, repos.seen.typed))
        assertFalse(repos.seen.sifted!!.lines.first().chips.any { it.value == "原神" })
    }

    @Test fun comingBackFindsEverythingAsItWas() = app { repos ->
        repos.opened("one")
        repos.tap(Row.SPEECH, "英语")
        repos.type("hsr")
        repos.settled()
        repos.close()
        repos.scrolled(card("one"), "", 7 to 30)
        repos.opened("two")
        assertEquals("别的仓库从头来", listOf(50, RepoSift.Pick(), "", null), listOf(repos.shown, repos.seen.lit, repos.seen.typed, repos.seen.spot))
        repos.opened("one")
        assertEquals("回到原来那个：筛成什么样、看到哪里都在", listOf(10, "英语", "hsr", 7 to 30), listOf(repos.shown, repos.seen.lit.lit[Row.SPEECH], repos.seen.typed, repos.seen.spot))
        repos.arrived()
        assertNull("滚过一次就算了，不会再拽回去", repos.seen.spot)
        repos.close()

        clock += PlazaHeld.FRESH_MS
        answer = { mixed.map { path -> file(path) } + file("hsr_new_en_v1.pth") }
        repos.opened("one")
        until("作者更新过，换上新的") { repos.seen.voices.all.size == 51 }
        assertEquals("列表变了，胶囊从头点", RepoSift.Pick(), repos.seen.lit)
    }
}
