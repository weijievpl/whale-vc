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
            use(RepoBrowser(scope, RepoFileShelf({ root }) { clock }, fetch = { card, _ -> asked += card.name; answer(card) }, now = { clock }, disk = Dispatchers.Unconfined, sorting = Dispatchers.Unconfined))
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

    /** 「下载并导入」现在是不是亮的。 */
    private fun RepoBrowser.mayImport() = order() != null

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

    /** 从离线精标点进来的：文件多的仓库，先替他找到那个角色；一眼看得完的、里面没有的，照常全摆着。 */
    @Test fun comingForOneCharacterItIsFoundFirst() = app { repos ->
        val many = listOf("hutao", "ganyu", "keqing", "zhongli", "venti", "klee", "xiao", "diluc", "jean").map { "genshin/$it.pth" }.toTypedArray()
        answer = { card -> if (card.name == "one") list(*many) else list("hutao.pth", "ganyu.pth") }
        suspend fun come(card: ModelScopeCatalog.ModelCard, words: String) {
            repos.open(card, words)
            until("列表来了") { !repos.seen.loading }
        }
        come(one, "胡桃")
        until("筛好了") { repos.seen.sifted == null || repos.seen.sifted?.typed == repos.seen.typed }
        assertEquals("胡桃", repos.seen.typed)
        come(one, "没这个人")
        assertEquals("里面没有的，全摆着", "", repos.seen.typed)
        come(two, "胡桃")
        assertEquals("一共就两个，不用找", "", repos.seen.typed)
        come(one, "")
        assertEquals("平常点开的，不替他找", "", repos.seen.typed)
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

    /** T-172 P1-A：名字是在取回列表以后整理的，那里抛的错没人接，列表就一直转圈。 */
    @Test fun aSmallFirstLetterDoesNotStopTheList() = app { repos ->
        answer = { list("erikaRatUmi.pth", "erikaRatUmi.index", "akaneSonozaki/model.pth", "Keqing.zip") }
        repos.opened(card("erikaRatUmi"))
        assertEquals(listOf("erikaRatUmi.pth", "akaneSonozaki/model.pth", "Keqing.zip"), repos.keys)
        repos.pick("erikaRatUmi.pth")
        assertEquals("erikaRatUmi.index", repos.seen.index?.metadata?.path)
        assertTrue(repos.mayImport())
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
        assertNull("还没选，没什么可说的", repos.seen.refusal)
        repos.pick("a.pth")
        assertFalse(repos.mayImport())
        assertEquals("这个文件无法确认是不是原版，不能下载", repos.seen.refusal)
        repos.pick("G_100.pth")
        assertFalse("训练存档不用下载了", repos.mayImport())
        assertEquals("一选中就说为什么", CommunityFit.Doubt.CHECKPOINT.note, repos.seen.refusal)
        repos.pick("b.pth")
        assertTrue(repos.mayImport())
        assertNull(repos.seen.refusal)
        repos.close()
        assertFalse("已经关掉了", repos.mayImport())
    }

    /** T-197：确认窗开着的时候，作者换了文件：给人看过的那一份已经不是现在这一份了。 */
    @Test fun aFileSwappedDuringTheConfirmationMustBeConfirmedAgain() {
        for ((what, swapped) in mapOf(
            "内容换了" to listOf(file("a.pth", sha = "b".repeat(64)), file("a.index")),
            "索引换了" to listOf(file("a.pth"), file("a.index", sha = "b".repeat(64))),
            "索引没了" to listOf(file("a.pth")),
            "文件没了" to listOf(file("b.pth"), file("a.index")),
            "什么都没换" to listOf(file("a.pth"), file("a.index"), file("b.pth")),
        )) {
            root.listFiles().orEmpty().forEach { it.delete() }
            answer = { list("a.pth", "a.index") }
            app { repos ->
                repos.opened(one)
                repos.close()
                clock += PlazaHeld.FRESH_MS
                val gate = CompletableDeferred<Unit>()
                answer = { gate.await(); ModelHubNetwork.ModelScopeFilesResult(swapped, emptyList(), emptyList()) }
                repos.opened(one)
                if (repos.seen.picked == null) repos.pick("a.pth")
                val order = requireNotNull(repos.order())
                assertTrue(repos.stands(order))
                val before = repos.seen.voices
                gate.complete(Unit)
                until("新的列表到了") { repos.seen.voices !== before }
                assertEquals(what, what == "什么都没换", repos.stands(order))
                repos.close()
                assertFalse("仓库都关掉了", repos.stands(order))
            }
        }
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

    /** 先摆出旧列表、选好 a.pth，做一次 [touch]，再换上 [fresh] 这份新的。 */
    private suspend fun RepoBrowser.renewedWith(vararg fresh: String, touch: RepoBrowser.() -> Unit) {
        opened(one)
        close()
        clock += PlazaHeld.FRESH_MS
        val gate = CompletableDeferred<Unit>()
        answer = { gate.await(); list(*fresh) }
        opened(one)
        pick("a.pth")
        touch()
        gate.complete(Unit)
        until("换上新的") { seen.voices.all.any { it.key == fresh.first() } }
    }

    private val RepoBrowser.goingWith get() = seen.picked?.key to seen.index?.metadata?.path

    @Test fun anUntouchedIndexFollowsTheNewList() = app { repos ->
        answer = { list("a.pth", "b.pth") }
        repos.renewedWith("new.pth", "a.pth", "a.index", "b.pth") {}
        assertEquals("旧列表没配上，作者后来补了索引：选着的这个也跟着配上", "a.pth" to "a.index", repos.goingWith)
        assertEquals(IndexWish.Auto, repos.seen.wish)
    }

    @Test fun anUntouchedIndexIsDroppedWhenTheNewListHasNone() = app { repos ->
        repos.renewedWith("new.pth", "a.pth", "b.pth") {}
        assertEquals("a.pth" to null, repos.goingWith)
        assertFalse("不是人挑的，没了就没了", repos.seen.indexGone)
        assertTrue(repos.mayImport())
    }

    @Test fun sayingNoIndexIsRemembered() = app { repos ->
        answer = { list("a.pth", "b.pth", "b.index") }
        repos.renewedWith("new.pth", "a.pth", "a.index", "b.pth", "b.index") { useIndex(null) }
        assertEquals("人说了不用，新列表配得出来也不加回去", "a.pth" to null, repos.goingWith)
        repos.pick("b.pth")
        assertEquals("换一个音色就重新算", "b.pth" to "b.index", repos.goingWith)
    }

    @Test fun aHandPickedIndexIsKeptOrMissedOutLoud() {
        app { repos ->
            answer = { list("a.pth", "a.index", "b.pth", "b.index") }
            repos.renewedWith("new.pth", "a.pth", "a.index", "b.pth", "b.index") { useIndex(seen.voices.indexes.single { it.metadata.path == "b.index" }) }
            assertEquals("自己挑的，不换回自动配的", "a.pth" to "b.index", repos.goingWith)
        }
        root.listFiles().orEmpty().forEach { it.delete() }
        app { repos ->
            answer = { list("a.pth", "a.index", "b.pth", "b.index") }
            repos.renewedWith("new.pth", "a.pth", "a.index", "b.pth") { useIndex(seen.voices.indexes.single { it.metadata.path == "b.index" }) }
            assertEquals("作者拿掉了，不悄悄换成别的", "a.pth" to null, repos.goingWith)
            assertTrue(repos.seen.indexGone)
            assertFalse("也不一声不响地少装一样", repos.mayImport())
            assertEquals(RepoBrowser.INDEX_GONE, repos.seen.refusal)
            repos.useIndex(null)
            assertTrue("点了「不用索引」就能下", repos.mayImport())
            assertNull(repos.seen.refusal)
        }
    }

    @Test fun aCutListPairsFoldersThatAreComplete() {
        val index = "added_IVF9_Flat_nprobe_1_default_exp_name_v2.index"
        answer = { list("x/七七/$index", "x/七七/qiqi.pth", "x/其他/$index", "x/其他/abc.pth").copy(truncated = true) }
        for (from in listOf("刚问来的", "从手机里拿出来的")) app { repos ->
            repos.opened(one)
            assertEquals(
                "$from：列到最后断掉的那个文件夹，可能还有别人没露面",
                listOf("x/七七/qiqi.pth" to "x/七七/$index", "x/其他/abc.pth" to null), repos.seen.voices.all.map { it.key to it.index?.metadata?.path },
            )
            assertEquals("只问过一次", 1, asked.size)
        }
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

    /** 魔搭上真有列不出目录的仓库（HTTP 500）。网是好的，不能叫人去检查网络。 */
    @Test fun aSiteThatFailsToListIsNamedAsSuch() = app { repos ->
        answer = { error("ModelScope请求失败（HTTP 500）") }
        repos.opened(two)
        assertEquals(CommunityFit.BROKEN, repos.seen.note)
        answer = { list("a.pth") }
        repos.opened(two)
        repos.close()
        clock += PlazaHeld.FRESH_MS
        answer = { error("ModelScope请求失败（HTTP 500）") }
        repos.opened(two)
        until("说一声") { repos.seen.note != null }
        assertEquals("看过的还摆着上次的", RepoBrowser.THEIR_FAULT to listOf("a.pth"), repos.seen.note to repos.keys)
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
