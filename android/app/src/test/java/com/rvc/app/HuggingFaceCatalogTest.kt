/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ModelScopeCatalog.FileKind
import com.rvc.app.ModelScopeCatalog.SortBy
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** HuggingFace：怎么问、怎么读、哪些地址能去、官网不通时换镜像。样本字段照 2026-12-27 实测的接口返回写。 */
class HuggingFaceCatalogTest {
    private val sha = "0123456789abcdef".repeat(4)

    private fun repo(id: String, vararg files: String, edit: JSONObject.() -> Unit = {}) = JSONObject()
        .put("id", id).put("author", id.substringBefore('/')).put("gated", false).put("downloads", 600).put("likes", 15)
        .put("lastModified", "2026-12-13T06:37:39.000Z").put("tags", JSONArray(listOf("rvc", "audio-to-audio", "region:us", "license:mit")))
        .put("siblings", JSONArray(files.map { JSONObject().put("rfilename", it) })).apply(edit)

    private fun search(vararg items: JSONObject, link: String? = null) = HuggingFaceCatalog.parseSearch(JSONArray(items.toList()).toString(), link)

    // ---- 问 ----

    @Test fun eachSortIsSentTheWayThisSiteSpellsIt() {
        val sent = SortBy.entries.associate { it.label to HuggingFaceCatalog.searchUrl("huggingface.co", "rvc girl", it, after = null) }
        assertEquals(
            mapOf("最多下载" to "downloads", "最多收藏" to "likes", "最新更新" to "lastModified", "综合" to "trendingScore"),
            sent.mapValues { it.value.substringAfter("&sort=").substringBefore('&') },
        )
        assertTrue(sent.values.all { it.startsWith("https://huggingface.co/api/models?search=rvc%20girl&") && "cursor" !in it && HuggingFaceCatalog.apiUrl(it) != null })
        assertTrue("词里的记号不能变成别的参数", "search=a%26limit%3D9%23&" in HuggingFaceCatalog.searchUrl("huggingface.co", "a&limit=9#", SortBy.STARS, null))
        assertFalse("清单太长时，再问一次不要清单的", "full=true" in HuggingFaceCatalog.searchUrl("huggingface.co", "rvc", SortBy.STARS, null, withFiles = false))
    }

    @Test fun onlyTheMarkIsTakenFromTheNextPageLink() {
        val link = "<https://huggingface.co/api/models?search=rvc&limit=20&cursor=eyJfaWQiOnt9fQ%3D%3D>; rel=\"next\""
        val mark = HuggingFaceCatalog.nextCursor(link)!!
        assertEquals("eyJfaWQiOnt9fQ%3D%3D", mark)
        assertTrue("原样带回去，不再编码一遍", HuggingFaceCatalog.searchUrl("hf-mirror.com", "rvc", SortBy.DOWNLOADS, mark).endsWith("&cursor=$mark"))
        assertEquals("地址是谁家的不管，反正不去", "abc", HuggingFaceCatalog.nextCursor("<https://evil.example/x?cursor=abc>; rel=\"next\""))
        for (none in listOf(null, "", "<https://huggingface.co/api/models?cursor=abc>; rel=\"prev\"", "<https://huggingface.co/api/models?limit=20>; rel=\"next\"", "<https://huggingface.co/?cursor=a b>; rel=\"next\"")) {
            assertNull("$none", HuggingFaceCatalog.nextCursor(none))
        }
    }

    // ---- 读搜索结果 ----

    @Test fun aRepoReadsLikeAnyOtherCommunityCard() {
        val card = search(repo("YukiKaze1337/DaFeiYu_rvc_v2_40k", "README.md", "dafeiyu.pth", "added_dafeiyu.index")).models.single()
        assertEquals("YukiKaze1337/DaFeiYu_rvc_v2_40k", card.repoId)
        assertEquals("HUGGINGFACE:YukiKaze1337/DaFeiYu_rvc_v2_40k", card.key)
        assertEquals(listOf("YukiKaze1337", 600L, 15L, "mit", 1_797_143_859L), listOf(card.author, card.downloads, card.likes, card.license, card.updatedAtSec))
        assertEquals("登记项不是作者写的标签", listOf("rvc", "audio-to-audio"), card.tags)
        assertEquals("里面有 1 个 .pth、1 个索引", CommunityCardText.intro(card))
        assertEquals("https://huggingface.co/YukiKaze1337/DaFeiYu_rvc_v2_40k", card.modelUrl)
        assertFalse(card.needsAccount)
        assertEquals(card, HuggingFaceCatalog.parseRepo(repo("YukiKaze1337/DaFeiYu_rvc_v2_40k", "README.md", "dafeiyu.pth", "added_dafeiyu.index").toString()))
    }

    @Test fun reposWithNothingToImportAreMarked() {
        val got = search(
            repo("a/llm", "model.safetensors", "config.json"), repo("a/checkpoint", "G_2333333.pth", "D_2333333.pth"),
            repo("a/index-only", "x.index"), repo("a/zip", "音色.ZIP"), repo("a/unknown") { remove("siblings") },
        )
        assertEquals("没给清单的不知道有没有，不能算不行", listOf("zip", "unknown"), got.models.filter { it.usable }.map { it.name })
        assertEquals(listOf(emptySet<FileKind>(), emptySet<FileKind>(), setOf(FileKind.INDEX), setOf(FileKind.ZIP), null), got.models.map { it.inside })
        assertEquals(5, got.received)
        assertNull("不知道就不写", got.models.last().description)
        assertFalse("整页都没有能导入的，不是没读懂", search(repo("a/llm", "x.bin")).failed)
    }

    @Test fun lockedReposSaySo() {
        fun locked(value: Any?) = search(repo("a/b", "a.pth") { put("gated", value) }).models.single().needsAccount
        assertTrue(locked("manual") && locked("auto") && locked(true))
        assertFalse(locked(false) || locked(JSONObject.NULL) || locked(null))
    }

    @Test fun badEntriesAndWrongPagesDoNotBreakTheRest() {
        val got = search(repo("../b", "a.pth"), repo("onlyname", "a.pth"), repo("a/b/c", "a.pth"), repo("a/good", "a.pth"), JSONObject())
        assertEquals(listOf("good"), got.models.map { it.name })
        assertEquals(4, got.issues.size)
        assertFalse(got.failed)
        for (page in listOf("<html>网关</html>", """{"error":"rate limited"}""", "")) assertTrue(page, HuggingFaceCatalog.parseSearch(page, null).failed)
        val none = HuggingFaceCatalog.parseSearch("[]", null)
        assertTrue("没搜到不是没读懂", !none.failed && none.last == true)
        assertNull(HuggingFaceCatalog.parseRepo("<html>"))
    }

    @Test fun theLastPageIsTheOneWithoutAMark() {
        assertEquals(true, search(repo("a/b", "a.pth")).last)
        val more = search(repo("a/b", "a.pth"), link = "<https://huggingface.co/api/models?cursor=M1>; rel=\"next\"")
        assertEquals("只有一条也还有下一页", listOf(false, "M1"), listOf(more.last, more.next))
        assertTrue(CommunityPage().plus(more).more)
    }

    // ---- 能去的地址 ----

    @Test fun onlyTheSiteItsMirrorAndTheirOwnStorageAreReachable() {
        val api = "https://huggingface.co/api/models?search=rvc"
        assertEquals(api, HuggingFaceCatalog.apiUrl(api))
        assertTrue(HuggingFaceCatalog.apiUrl("https://hf-mirror.com/api/models/a/b") != null)
        val file = "https://us.aws.cdn.hf.co/xet-bridge-us/6adf/6dd7?response-content-disposition=inline%3B+filename*%3DUTF-8%27%27a.pth&Signature=MEQC%7Eb-A__"
        assertEquals("签过名的地址一个字都不能动", file, HuggingFaceCatalog.fileUrl(file))
        assertNull("放文件的地方不能当接口用", HuggingFaceCatalog.apiUrl(file))
        for (ok in listOf("https://huggingface.co/a/b/resolve/main/a.pth", "https://cdn-lfs.huggingface.co/x", "https://cdn-lfs.hf-mirror.com/x")) {
            assertTrue(ok, HuggingFaceCatalog.fileUrl(ok) != null)
        }
        for (no in listOf(
            "http://huggingface.co/a/b/resolve/main/a.pth", "https://huggingface.co.evil.example/a", "https://evilhf.co/a", "https://evil-huggingface.co/a",
            "https://hf.co.evil.example/a", "https://user:pw@huggingface.co/a", "https://huggingface.co:8443/a", "https://modelscope.cn/a",
            "https://huggingface.co/a/../../b", "https://127.0.0.1/a", "file:///data/data/com.whalevc.app/a", "",
        )) assertNull(no, HuggingFaceCatalog.fileUrl(no))
        assertNull("两家的白名单互不相通", ModelScopeCatalog.validateUrl("https://huggingface.co/a/b"))
    }

    // ---- 文件列表 ----

    private fun entry(path: String, size: Long = 55_192_782L, hash: String? = sha, type: String = "file") = JSONObject()
        .put("type", type).put("path", path).put("size", size)
        .apply { if (hash != null) put("lfs", JSONObject().put("oid", hash).put("size", size).put("pointerSize", 133)) }

    private fun tree(vararg entries: JSONObject, complete: Boolean = true) = HuggingFaceCatalog.readTree(entries.toList(), "alice", "voices", complete)

    @Test fun filesKeepTheirOwnFolderHashAndAddress() {
        val got = tree(entry("weights", 0, null, "directory"), entry("weights/派蒙 v2.pth", hash = "A".repeat(64)), entry("logs/派蒙 v2.index", 9), entry("all.zip"), entry("说明.7z", hash = null))
        assertEquals(listOf("weights/派蒙 v2.pth", "logs/派蒙 v2.index", "all.zip"), got.files.map { it.metadata.path })
        assertEquals(listOf(FileKind.PTH, FileKind.INDEX, FileKind.ZIP), got.files.map { it.metadata.kind })
        val pth = got.files.first()
        assertEquals("a".repeat(64), pth.sha256)
        assertEquals("https://huggingface.co/alice/voices/resolve/main/weights/%E6%B4%BE%E8%92%99%20v2.pth", pth.metadata.downloadUrl)
        assertEquals("换到镜像，只换主机", "https://hf-mirror.com/alice/voices/resolve/main/all.zip", HuggingFaceCatalog.onHost(got.files.last().metadata.downloadUrl, HuggingFaceCatalog.MIRROR))
        assertTrue(got.files.all { it.metadata.source == CommunitySource.HUGGINGFACE && HuggingFaceCatalog.fileUrl(it.metadata.downloadUrl) != null })
        assertEquals(setOf("7z"), got.others)
    }

    @Test fun filesThatCannotBeCheckedCannotBeDownloaded() {
        val got = tree(entry("a.pth", hash = null), entry("b.pth", hash = "123"), entry("../c.pth"), entry("d.pth", size = 0), entry("e.pth", size = ModelScopeCatalog.MAX_FILE_BYTES + 1), entry("f.pth"), entry("f.pth"))
        assertEquals("往上跳的、空的、太大的不列；同一条路径只列一次", listOf("a.pth", "b.pth", "f.pth"), got.files.map { it.metadata.path })
        assertEquals(listOf(null, null, sha), got.files.map { it.sha256 })
        assertEquals("这个文件无法确认是不是原版，不能下载", CommunityFit.refusal(search(repo("alice/voices", "a.pth")).models.single(), got.files.first(), null))
    }

    @Test fun aListThatWasCutShortIsAdmitted() {
        assertNull(CommunityFit.listNote(tree(entry("a.pth"))))
        assertEquals("这个仓库太大，只列得出前 10000 个文件，后面的这里看不到", CommunityFit.listNote(tree(entry("a.pth"), complete = false)))
    }

    /** 按 [answers] 一页页回答；没写到的记号一律答空的一页、没有下一页。 */
    private fun walked(answers: (String?) -> Pair<List<JSONObject>, String?>): Pair<HuggingFaceCatalog.Tree, List<String?>> {
        val asked = ArrayList<String?>()
        return runBlocking { HuggingFaceCatalog.walkTree { asked += it; answers(it).let { (items, next) -> JSONArray(items) to next } } } to asked
    }

    @Test fun aLongListIsReadToTheEndButNeverInCircles() {
        val (all, asked) = walked { if (it == null) listOf(entry("a.pth")) to "M1" else listOf(entry("b.pth")) to null }
        assertEquals(listOf(null, "M1"), asked)
        assertTrue(all.complete && all.entries.size == 2)
        val (round, twice) = walked { emptyList<JSONObject>() to "M1" }
        assertEquals("记号绕回来了就停，不会一直问下去", listOf(null, "M1"), twice)
        assertFalse("没取完就得承认", round.complete)
        var n = 0
        val (endless, pages) = walked { emptyList<JSONObject>() to "M${n++}" }
        assertEquals("每次都给新记号，也有个头", HuggingFaceCatalog.MAX_TREE_PAGES, pages.size)
        assertFalse(endless.complete)
        val (big, turns) = walked { List(6_000) { i -> JSONObject().put("n", i) } to "M${n++}" }
        assertEquals("到上限就不再要", 2 to ModelHubNetwork.MAX_RECURSIVE_FILE_ENTRIES, turns.size to big.entries.size)
        assertFalse(big.complete)
    }

    @Test fun aModelLeftOutOfTheListMakesItNotWhole() {
        assertTrue(tree(entry("a.pth"), entry("a.index")).whole)
        assertFalse("大小没写的那个没列出来", tree(entry("a.pth"), entry("b.pth", size = 0), entry("b.index")).whole)
        assertFalse(tree(entry("a.pth"), complete = false).whole)
        assertTrue("能看见、只是不能下的，不算少", tree(entry("a.pth"), entry("b.pth", hash = null)).whole)
    }

    /** T-172 P2-1：和魔搭那边同一条规矩，见 [CommunityFitTest]。 */
    @Test fun aFileThatCannotBeVerifiedRulesOutTheShortcutHereToo() {
        fun index(vararg names: String): String? {
            val got = tree(*(names.map { entry("alice/$it") } + entry("alice/另一个.zip", hash = null)).toTypedArray())
            assertTrue(got.whole && got.holes == setOf("alice"))
            return ModelScopeSelectionPolicy.siblingIndexes(got.files, got.whole, got.holes)["alice/${names.first()}"]?.metadata?.name
        }
        assertNull(index("model.pth", "model.index"))
        assertNull(index("default_exp_name.pth", "default_exp_name.index"))
        assertEquals("名字一字不差的照样配", "Alice.index", index("Alice.pth", "Alice.index"))
        assertNull("列全了的文件夹里，第几代对不上也不配", tree(entry("Alice_v1.pth"), entry("Alice_v2.index")).let { ModelScopeSelectionPolicy.siblingIndexes(it.files, it.whole, it.holes)["Alice_v1.pth"] })
    }

    // ---- 官网不通换镜像 ----

    private class Gone : IOException("HTTP 404")

    private fun MirrorHosts.asked(answer: (String) -> String): Pair<Result<String>, List<String>> {
        val tried = ArrayList<String>()
        return runCatching { ask({ it !is Gone }) { host -> tried += host; answer(host) } } to tried
    }

    @Test fun theMirrorStepsInAndIsAskedFirstNextTime() {
        val hosts = MirrorHosts(listOf("home", "mirror"))
        val (first, tried) = hosts.asked { if (it == "home") throw IOException("timeout") else "好" }
        assertEquals("好", first.getOrNull())
        assertEquals(listOf("home", "mirror"), tried)
        assertEquals("已经知道官网不通，不再每次白等", listOf("mirror"), hosts.asked { "好" }.second)
        assertEquals("镜像坏了再回头问官网", listOf("mirror", "home"), hosts.asked { if (it == "mirror") throw IOException("HTTP 502") else "好" }.second)
        assertEquals("home", hosts.current)
    }

    @Test fun aClearNoIsNotAskedTwice() {
        val hosts = MirrorHosts(listOf("home", "mirror"))
        val (gone, tried) = hosts.asked { throw Gone() }
        assertTrue(gone.exceptionOrNull() is Gone)
        assertEquals(listOf("home"), tried)
        val (cancelled, once) = hosts.asked { throw CancellationException("导入已取消") }
        assertTrue("取消了就停，不去换地址", cancelled.exceptionOrNull() is CancellationException)
        assertEquals(1, once.size)
    }

    @Test fun whenEveryHostFailsTheFirstReasonIsTold() {
        val hosts = MirrorHosts(listOf("home", "mirror"))
        val (got, tried) = hosts.asked { throw IOException("$it 不通") }
        assertEquals("home 不通", got.exceptionOrNull()?.message)
        assertEquals(2, tried.size)
        assertEquals("都不通时不乱记", "home", hosts.current)
    }
}
