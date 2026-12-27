/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ModelScopeCatalog.FileKind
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

/** 打开仓库、挑音色：迟到的列表不串台、看过的马上摆出来、换上新的不动人已经选好的、不能下的说清楚。 */
class RepoBrowserTest {
    private val root = Files.createTempDirectory("repo-browser").toFile()
    private var clock = 1_800_000_000_000L
    private val asked = ArrayList<String>()
    private var answer: suspend (ModelScopeCatalog.ModelCard) -> ModelHubNetwork.ModelScopeFilesResult = { list("a.pth", "a.index", "b.pth", "c.zip") }

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    private fun card(name: String) = ModelScopeCatalog.ModelCard("u/$name", name, "u", null, null, null, null, emptyList(), null, "https://modelscope.cn/models/u/$name")
    private val one = card("one")
    private val two = card("two")

    private fun file(path: String, sha: String? = "a".repeat(64)) =
        ModelHubNetwork.ModelScopeFile(ModelScopeCatalog.ModelFile(path, path.substringAfterLast('/'), 57_000_000L, sha, FileKind.of(path)!!, ModelHubNetwork.fileUrl(one, path)!!), sha)

    private fun list(vararg paths: String) = ModelHubNetwork.ModelScopeFilesResult(paths.map { file(it) }, emptyList(), emptyList())

    /** 打开一次应用。同一个 [root] 再打开一次，就是重启。 */
    private fun app(use: suspend (RepoBrowser) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            use(RepoBrowser(scope, RepoFileShelf({ root }) { clock }, fetch = { asked += it.name; answer(it) }, now = { clock }, disk = Dispatchers.Unconfined, sorting = Dispatchers.Unconfined))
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

    private val RepoBrowser.seen get() = view.value!!
    private val RepoBrowser.keys get() = seen.voices.all.map { it.key }
    private suspend fun RepoBrowser.opened(card: ModelScopeCatalog.ModelCard) {
        open(card)
        until("列表来了") { view.value?.loading == false }
    }

    private fun RepoBrowser.pick(key: String) = pick(seen.voices.all.single { it.key == key })

    @Test fun aLateListNeverLandsInAnotherRepo() = app { repos ->
        val gates = mapOf("one" to CompletableDeferred<Unit>(), "two" to CompletableDeferred<Unit>())
        // 对方不理会取消，照样把结果送回来。
        answer = { card -> withContext(NonCancellable) { gates.getValue(card.name).await() }; list("${card.name}.pth") }
        repos.open(one)
        until("去问第一个") { asked.size == 1 }
        repos.open(two)
        until("去问第二个") { asked.size == 2 }
        gates.getValue("two").complete(Unit)
        until("第二个到了") { !repos.seen.loading }
        gates.getValue("one").complete(Unit)
        delay(20)
        assertEquals("two", repos.seen.card.name)
        assertEquals(listOf("two.pth"), repos.keys)
    }

    @Test fun closingDropsWhatIsStillOnItsWay() = app { repos ->
        val gate = CompletableDeferred<Unit>()
        answer = { withContext(NonCancellable) { gate.await() }; list("a.pth") }
        repos.open(one)
        until("去问了") { asked.size == 1 }
        repos.close()
        gate.complete(Unit)
        delay(20)
        assertNull("关掉了就不会自己再弹出来", repos.view.value)
    }

    @Test fun pickingTakesItsIndexAlong() = app { repos ->
        repos.opened(one)
        assertNull("好几个的，不替人选", repos.seen.picked)
        repos.pick("a.pth")
        assertEquals("a.index", repos.seen.index?.metadata?.path)
        repos.useIndex(null)
        assertNull(repos.seen.index)
        repos.pick("b.pth")
        assertNull("b 没有自己的索引", repos.seen.index)
        repos.useIndex(repos.seen.voices.indexes.single())
        assertEquals("手动给它一个", "a.index", repos.seen.index?.metadata?.path)
        repos.pick("c.zip")
        repos.useIndex(repos.seen.voices.indexes.single())
        assertNull("压缩包里的索引自己配，外面的不掺和", repos.seen.index)
        repos.pick("c.zip")
        assertNull("再点一下是取消", repos.seen.picked)
    }

    @Test fun theOnlyVoiceIsAlreadyPicked() = app { repos ->
        answer = { list("model.pth", "added_IVF9.index") }
        repos.opened(one)
        assertEquals("model.pth" to "added_IVF9.index", repos.seen.picked?.key to repos.seen.index?.metadata?.path)
        assertTrue(repos.mayImport())
        answer = { list("logs/G_100.pth") }
        repos.opened(two)
        assertNull("用不了的不替人选上", repos.seen.picked)
    }

    @Test fun whatCannotBeDownloadedSaysWhy() = app { repos ->
        answer = { ModelHubNetwork.ModelScopeFilesResult(listOf(file("a.pth", sha = null), file("G_100.pth"), file("b.pth")), emptyList(), emptyList()) }
        repos.opened(one)
        assertFalse(repos.mayImport())
        assertEquals("请先选一个 .pth 或 .zip 文件", repos.seen.refusal)
        repos.pick("a.pth")
        assertNull("换了一个，上次的话就收起来", repos.seen.refusal)
        assertFalse(repos.mayImport())
        assertEquals("这个文件无法确认是不是原版，不能下载", repos.seen.refusal)
        repos.pick("G_100.pth")
        assertFalse("训练存档不用下载了", repos.mayImport())
        repos.pick("b.pth")
        assertTrue(repos.mayImport())
        assertNull(repos.seen.refusal)
        repos.close()
        assertFalse("已经关掉了", repos.mayImport())
    }

    @Test fun aRepoSeenBeforeOpensWithoutAsking() {
        app { repos ->
            repos.opened(one)
            repos.close()
            repos.opened(one)
            assertEquals("十分钟内不再问", 1, asked.size)
            assertEquals(3, repos.seen.voices.all.size)
        }
        app { repos ->
            repos.opened(one)
            assertEquals("重启以后，从手机里拿出来的也算", 1, asked.size)
            assertEquals(listOf("a.pth", "b.pth", "c.zip"), repos.keys)
        }
    }

    @Test fun anOldListStaysUpUntilTheNewOneArrivesAndKeepsYourChoice() = app { repos ->
        repos.opened(one)
        repos.close()
        clock += PlazaHeld.FRESH_MS
        val gate = CompletableDeferred<Unit>()
        answer = { gate.await(); list("a.pth", "a.index", "new.pth", "b.pth") }
        repos.opened(one)
        until("悄悄去问") { asked.size == 2 }
        assertEquals("先摆上次的", listOf("a.pth", "b.pth", "c.zip"), repos.keys)
        repos.pick("a.pth")
        repos.useIndex(null)
        repos.type("a")
        gate.complete(Unit)
        until("换上新的") { "new.pth" in repos.keys }
        assertEquals("选好的、去掉的索引、打的字都没动", listOf("a.pth", null, "a"), listOf(repos.seen.picked?.key, repos.seen.index, repos.seen.typed))
    }

    @Test fun aVoiceThatIsGoneIsNoLongerPicked() = app { repos ->
        repos.opened(one)
        repos.close()
        clock += PlazaHeld.FRESH_MS
        val gate = CompletableDeferred<Unit>()
        answer = { gate.await(); list("b.pth") }
        repos.opened(one)
        repos.pick("a.pth")
        gate.complete(Unit)
        until("换上新的") { repos.keys == listOf("b.pth") }
        assertNull("作者删掉了，不能还写着选了它，也不悄悄换成别的", repos.seen.picked)
        assertNull(repos.seen.index)
    }

    @Test fun offlineShowsTheLastListAndSaysSo() = app { repos ->
        repos.opened(one)
        repos.close()
        clock += PlazaHeld.FRESH_MS
        answer = { error("timeout") }
        repos.opened(one)
        until("说一声") { repos.seen.note != null }
        assertEquals("这次没连上，先看上次的列表。", repos.seen.note)
        assertEquals(3, repos.seen.voices.all.size)
        repos.opened(two)
        assertTrue("没看过的，直接说为什么", repos.keys.isEmpty() && repos.seen.note != null)
        answer = { list("a.pth") }
        repos.opened(two)
        assertEquals("没连上的那次不记着", listOf("a.pth"), repos.keys)
    }

    @Test fun afterAFailedImportTheListIsAskedAgain() = app { repos ->
        repos.opened(one)
        repos.close()
        repos.forget(one)
        until("手机里那份也没了") { root.listFiles().orEmpty().isEmpty() }
        repos.opened(one)
        assertEquals(listOf("one", "one"), asked)
    }

    @Test fun theLitFolderAndSearchSurviveAFreshList() = app { repos ->
        val paths = (1..6).map { "genshin/$it.pth" } + (1..6).map { "hsr/$it.pth" }
        answer = { list(*paths.toTypedArray()) }
        repos.opened(one)
        repos.light(repos.seen.voices.folders.single { it.folder == "hsr" })
        assertEquals(6, repos.seen.let { it.voices.shown(it.folder, it.typed) }.size)
        val next = RepoVoices.of(list(*(paths + "hsr/7.pth").toTypedArray()).files, true, one)
        val renewed = repos.seen.renewed(next, null)
        assertEquals("还亮着，个数是新的", 7, renewed.folder?.count)
        assertNull("文件夹没了就回到全部", repos.seen.renewed(RepoVoices.of(list("genshin/1.pth", "x.pth").files, true, one), null).folder)
    }
}
