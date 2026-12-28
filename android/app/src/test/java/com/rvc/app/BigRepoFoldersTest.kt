/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.CancellationException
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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 几千个文件的大仓库（魔搭一次只给 3000 条，没有下一页）：点哪个文件夹，哪个就看得全。
 * 服务器是照着魔搭的真实答法仿的：先列完一个文件夹再列下一个，列满就断；路径都从仓库最外面写起；没有的文件夹回一张空单子。
 */
class BigRepoFoldersTest {
    private val root = Files.createTempDirectory("big-repo").toFile()
    private var clock = 1_800_000_000_000L
    private val asked = ArrayList<String>()
    private var paths = listOf<String>()
    private var levelFails = false
    private var gate: Pair<String, CompletableDeferred<Unit>>? = null
    private val card = ModelScopeCatalog.ModelCard("u/big", "big", "u", null, null, null, null, emptyList(), null, "https://modelscope.cn/models/u/big")

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    private fun voices(folder: String, count: Int) = (1..count).flatMap { listOf("$folder/角色$it/角色$it.pth", "$folder/角色$it/角色$it.index") }

    private fun serve(at: String, deep: Boolean): String {
        asked += "$at${if (deep) " 全部" else " 这一层"}"
        val inside = paths.filter { at.isEmpty() || it.startsWith("$at/") }
        val listed = LinkedHashSet<Pair<String, Boolean>>()
        for (path in inside) {
            val names = path.removePrefix(if (at.isEmpty()) "" else "$at/").split('/')
            for (depth in 1..(if (deep) names.size else 1)) {
                listed += (listOf(at).filter { it.isNotEmpty() } + names.take(depth)).joinToString("/") to (depth < names.size)
            }
        }
        val files = listed.take(ModelHubNetwork.SERVER_LIST_LIMIT).map { (path, folder) ->
            JSONObject().put("Path", path).put("Name", path.substringAfterLast('/')).put("Type", if (folder) "tree" else "blob").put("Size", if (folder) 0 else 9_000_000)
                .put("Sha256", if (folder) "" else "%064x".format(Locale.ROOT, path.hashCode().toLong() and 0xffffffffL))
        }
        return JSONObject().put("Code", 200).put("Data", JSONObject().put("Files", JSONArray(files))).toString()
    }

    private suspend fun list(at: String): ModelHubNetwork.ModelScopeFilesResult = ModelHubNetwork.listFolder(at) { deep ->
        gate?.takeIf { it.first == at }?.let { withContext(NonCancellable) { it.second.await() } }
        if (!deep && levelFails) error("ModelScope请求失败（HTTP 500）")
        ModelHubNetwork.parseModelScopeFilesBounded(serve(at, deep), "u", "big", "master", deep)
    }

    private fun app(use: suspend (RepoBrowser) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            use(RepoBrowser(scope, RepoFileShelf({ root }) { clock }, fetch = { _, at -> list(at) }, now = { clock }, disk = Dispatchers.Unconfined, sorting = Dispatchers.Unconfined))
        } finally {
            scope.cancel()
        }
    }

    private val RepoBrowser.seen get() = view.value!!
    private suspend fun RepoBrowser.ready() = withTimeout(20_000) { while (seen.loading) delay(1) }

    @Test fun aSmallRepoIsAskedOnceAndHasNoDoors() = app { repos ->
        paths = voices("原神", 20) + "合照.pth"
        repos.open(card)
        repos.ready()
        assertEquals(listOf(" 全部"), asked)
        assertEquals(21, repos.seen.voices.all.size)
        assertTrue(repos.seen.doors.isEmpty())
        assertNull(repos.seen.note)
    }

    @Test fun everyFolderOfABigRepoCanBeSeenInFull() = app { repos ->
        // 新版那个文件夹自己就超过 3000，要再往里走一层；最外面的单个文件排在最后，第一次根本列不到。
        paths = voices("40k（旧版）", 900) + voices("48k（新版）/原神", 700) + voices("48k（新版）/星铁", 800) + ".git/x.pth" + "合照.pth"
        repos.open(card)
        repos.ready()
        assertEquals("断了才多问一次这一层", listOf(" 全部", " 这一层"), asked)
        assertEquals(listOf("40k（旧版）", "48k（新版）"), repos.seen.doors)
        assertTrue("最外面的文件一个不少", repos.seen.voices.all.any { it.key == "合照.pth" })
        assertEquals("这个仓库太大，一次列不全。点上面的文件夹进去，里面的就能看全", repos.seen.note)

        asked.clear()
        repos.enter("40k（旧版）")
        assertEquals("先清空，不把外面的留在这里", 0, repos.seen.voices.all.size)
        repos.ready()
        assertEquals(listOf("40k（旧版） 全部"), asked)
        assertEquals(900, repos.seen.voices.all.size)
        assertTrue("看全了的，索引都配得上", repos.seen.voices.all.all { it.index != null })
        assertTrue(repos.seen.doors.isEmpty())
        assertNull(repos.seen.note)

        repos.up()
        repos.enter("48k（新版）")
        repos.ready()
        assertEquals("还是太大，就再给一层门", listOf("48k（新版）/原神", "48k（新版）/星铁"), repos.seen.doors)
        repos.enter("48k（新版）/星铁")
        repos.ready()
        assertEquals(800, repos.seen.voices.all.size)
        assertNull(repos.seen.note)
        val before = asked.size
        repos.up()
        repos.ready()
        assertEquals("48k（新版）" to 2, repos.seen.at to repos.seen.doors.size)
        repos.up()
        repos.ready()
        repos.up()
        assertEquals("已经在最外面了，再点没事", "" to 2, repos.seen.at to repos.seen.doors.size)
        assertEquals("看过的都不再问", before, asked.size)
    }

    @Test fun foldersSeenBeforeAreThereAfterARestart() {
        paths = voices("a", 900) + voices("b", 900)
        app { repos ->
            repos.open(card)
            repos.ready()
            repos.enter("b")
            repos.ready()
        }
        val count = asked.size
        app { repos ->
            repos.open(card)
            repos.ready()
            assertEquals(listOf("a", "b"), repos.seen.doors)
            repos.enter("b")
            repos.ready()
            assertEquals(900, repos.seen.voices.all.size)
            assertEquals("都是手机里存着的", count, asked.size)
            repos.close()
            repos.forget(card)
            withTimeout(5_000) { while (root.listFiles().orEmpty().isNotEmpty()) delay(1) }
            repos.open(card)
            repos.ready()
            assertTrue("忘掉这个仓库，里面的文件夹也一起忘", asked.size > count)
        }
    }

    @Test fun aLateFolderNeverLandsInAnother() = app { repos ->
        paths = voices("a", 900) + voices("b", 800)
        repos.open(card)
        repos.ready()
        val slow = CompletableDeferred<Unit>()
        gate = "a" to slow
        repos.enter("a")
        delay(5)
        repos.enter("b")
        repos.ready()
        slow.complete(Unit)
        delay(50)
        assertEquals("b", repos.seen.at)
        assertEquals(800, repos.seen.voices.all.size)
        assertTrue(repos.seen.voices.all.all { it.key.startsWith("b/") })
    }

    /** 前 3000 个全是录音，一个音色都没露面：不能说这里面没有。 */
    @Test fun aBigRepoThatStartsWithRecordingsStillShowsItsDoors() = app { repos ->
        paths = (1..3_100).map { "录音/$it.wav" } + voices("音色", 3)
        repos.open(card)
        repos.ready()
        assertEquals(listOf("录音", "音色"), repos.seen.doors)
        assertEquals("这个仓库太大，一次列不全。点上面的文件夹进去，里面的就能看全", repos.seen.note)
        repos.enter("音色")
        repos.ready()
        assertEquals(3, repos.seen.voices.all.size)
    }

    @Test fun withoutTheSecondAnswerTheFirstPartStillShows() = app { repos ->
        paths = voices("a", 900) + voices("b", 900)
        levelFails = true
        repos.open(card)
        repos.ready()
        assertTrue(repos.seen.voices.all.size > 900)
        assertTrue(repos.seen.doors.isEmpty())
        assertFalse("没有门就不叫人点门", "点上面的文件夹" in repos.seen.note.orEmpty())
        levelFails = false
        repos.close()
        repos.open(card)
        withTimeout(20_000) { while (repos.seen.doors.isEmpty()) delay(1) }
        assertEquals("下次打开再问一遍，门就有了", listOf("a", "b"), repos.seen.doors)
    }

    @Test fun cancellingIsNotMistakenForAFailure() = runBlocking {
        val whole = ModelHubNetwork.ModelScopeFilesResult(emptyList(), emptyList(), emptyList(), truncated = true)
        val got = runCatching { ModelHubNetwork.listFolder("") { deep -> if (deep) whole else throw CancellationException("走了") } }
        assertTrue(got.exceptionOrNull() is CancellationException)
    }

    /** 只认得这一层的门；断在哪个文件夹里，那里面配不准的就不配。 */
    @Test fun onlyTheFolderThatWasCutLosesItsPairs() = runBlocking {
        val index = "added_IVF9_Flat_nprobe_1_default_exp_name_v2.index"
        paths = listOf("甲/$index", "甲/甲.pth") + (1..1498).map { "占位/$it.pth" } + (1..1498).map { "占位二/$it.pth" } + "丙/丙.pth" + "$index" + "外面.pth"
        val got = list("")
        assertEquals("占位二里还差一个没列出来", setOf("占位二"), got.holes)
        val voices = RepoVoices.of(got.files, got.whole, card, got.holes).all.associate { it.key to it.index?.metadata?.path }
        assertEquals("甲列全了", "甲/$index", voices["甲/甲.pth"])
        assertNull("最外面不是专门放一个音色的地方，说不准是谁的，留给人自己点", voices["外面.pth"])
        assertFalse("甲在里面，丙要点进去才有", "丙/丙.pth" in voices)
        assertEquals(listOf("甲", "占位", "占位二", "丙"), got.doors)
    }

    @Test fun theFolderIsWrittenIntoTheAddress() {
        val base = "https://modelscope.cn/api/v1/models/u/big/repo/files?Revision=master"
        assertEquals("$base&Recursive=true", ModelScopeCatalog.repoFilesUrl("u", "big"))
        assertEquals("$base&Recursive=false", ModelScopeCatalog.repoFilesUrl("u", "big", deep = false))
        assertEquals(
            "名字里的 &、#、空格都得包好", "$base&Recursive=true&Root=48k%EF%BC%88%E6%96%B0%EF%BC%89%2FA%20%26%20B%23",
            ModelScopeCatalog.repoFilesUrl("u", "big", root = "48k（新）/A & B#"),
        )
    }
}
