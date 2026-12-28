/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ModelScopeCatalog.FileKind
import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 仓库的文件列表存进手机、再读出来：一样不差；过期的、被改坏的、太大的都不会带出来，也不会留着。 */
class RepoFileShelfTest {
    private val root = Files.createTempDirectory("repo-files").toFile()
    private var clock = 1_800_000_000_000L
    private val shelf = RepoFileShelf({ root }) { clock }
    private val saved: List<File> get() = root.listFiles().orEmpty().toList()

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    private fun card(source: CommunitySource, name: String = "voices") = ModelScopeCatalog.ModelCard(
        "u/$name", name, "u", null, null, null, null, emptyList(), null,
        if (source == CommunitySource.HUGGINGFACE) "https://huggingface.co/u/$name" else "https://modelscope.cn/models/u/$name", source = source,
    )

    private val here = card(CommunitySource.MODELSCOPE)
    private val there = card(CommunitySource.HUGGINGFACE)

    private fun file(card: ModelScopeCatalog.ModelCard, path: String, sha: String? = "b".repeat(64), url: String = ModelHubNetwork.fileUrl(card, path)!!) =
        ModelHubNetwork.ModelScopeFile(ModelScopeCatalog.ModelFile(path, path.substringAfterLast('/'), 57_000_000L, sha, FileKind.of(path)!!, url, card.source), sha)

    private fun list(card: ModelScopeCatalog.ModelCard, vararg files: ModelHubNetwork.ModelScopeFile = arrayOf(file(card, "派蒙/a b.pth"), file(card, "派蒙/a b.index"), file(card, "x.zip", sha = null))) =
        ModelHubNetwork.ModelScopeFilesResult(files.toList(), listOf("x.zip 没有记号"), emptyList(), setOf("md", "wav"), truncated = true, hidden = true)

    @Test fun aListComesBackExactlyAsItWas() {
        for (card in listOf(here, there)) {
            val held = RepoHeld(list(card), clock)
            shelf.keep(card, held)
            assertEquals(held, shelf.read(card))
        }
        assertNull("同名、换一家，不是同一个仓库", shelf.read(card(CommunitySource.HUGGINGFACE, "other")))
        shelf.drop(here)
        assertNull(shelf.read(here))
        assertNotNull("只丢掉这一个", shelf.read(there))
    }

    /** 大仓库一个文件夹存一份：各是各的，丢的时候一起丢。 */
    @Test fun eachFolderOfABigRepoHasItsOwnList() {
        val outside = RepoHeld(list(here).copy(doors = listOf("派蒙", "派蒙/冬装"), cut = setOf("派蒙")), clock)
        val inside = RepoHeld(list(here, file(here, "派蒙/a b.pth")).copy(truncated = false), clock)
        val onlyDoors = RepoHeld(list(here).copy(files = emptyList(), doors = listOf("派蒙/冬装/上")), clock)
        shelf.keep(here, outside)
        shelf.keep(here, inside, "派蒙")
        shelf.keep(here, onlyDoors, "派蒙/冬装")
        shelf.keep(there, RepoHeld(list(there), clock))
        assertEquals(listOf(outside, inside, onlyDoors), listOf("", "派蒙", "派蒙/冬装").map { shelf.read(here, it) })
        assertNull(shelf.read(here, "可莉"))
        shelf.drop(here)
        assertEquals(listOf(null, null, null), listOf("", "派蒙", "派蒙/冬装").map { shelf.read(here, it) })
        assertNotNull(shelf.read(there))
    }

    @Test fun whatTheSitesReallyAnswerSurvivesTheTrip() {
        val json = """{"Data":{"Files":[{"Path":"a/模型 1.pth","Size":57000000,"Type":"blob","Sha256":"${"c".repeat(64)}"},{"Path":"b/x.zip","Size":9,"Type":"blob"}]}}"""
        val fromHere = ModelHubNetwork.parseModelScopeFilesBounded(json, "u", "voices", "master")
        val tree = listOf(JSONObject("""{"type":"file","path":"v2/a (1).pth","size":3,"lfs":{"oid":"${"d".repeat(64)}","size":57000000}}"""))
        val fromThere = HuggingFaceCatalog.readTree(tree, "u", "voices")
        for ((card, got) in listOf(here to fromHere, there to fromThere)) {
            assertTrue(got.files.isNotEmpty())
            shelf.keep(card, RepoHeld(got, clock))
            assertEquals(got, shelf.read(card)?.result)
        }
        assertEquals("照着路径写得出来的地址不占地方", 0, saved.sumOf { Regex("resolve").findAll(it.readText()).count() })
    }

    @Test fun anAddressOfItsOwnIsKept() {
        val odd = file(here, "a.pth", url = "https://www.modelscope.cn/api/v1/models/u/voices/repo?FilePath=a.pth")
        shelf.keep(here, RepoHeld(list(here, odd), clock))
        assertEquals(odd, shelf.read(here)!!.result.files.single())
    }

    @Test fun oldListsAreThrownAway() {
        shelf.keep(here, RepoHeld(list(here), clock))
        clock += PlazaShelf.EXPIRE_MS - 1
        assertNotNull(shelf.read(here))
        clock += 1
        assertNull(shelf.read(here))
        assertTrue("过期的文件也不留", saved.isEmpty())
        shelf.keep(here, RepoHeld(list(here), clock + 60_000))
        assertNull("手机时间往回调过", shelf.read(here))
    }

    /** 有一处不对，整份都不能信：删掉，下次重新问。 */
    @Test fun aTamperedListIsDeletedNotRepaired() {
        val good = run { shelf.keep(here, RepoHeld(list(here), clock)); JSONObject(saved.single().readText()) }
        fun entry(vararg parts: Any) = JSONArray(parts.toList())
        val sha = "b".repeat(64)
        fun spoil(what: String, edit: JSONObject.() -> Unit) = what to edit
        val bad = listOf(
            spoil("往上跳的路径") { getJSONArray("files").put(entry("../../a.pth", 9, sha)) },
            spoil("绕着写的路径") { getJSONArray("files").put(entry("%2e%2e/a.pth", 9, sha)) },
            spoil("别处的地址") { getJSONArray("files").put(entry("b.pth", 9, sha, "https://evil.example/b.pth")) },
            spoil("不加密的地址") { getJSONArray("files").put(entry("b.pth", 9, sha, "http://modelscope.cn/b.pth")) },
            spoil("大得离谱") { getJSONArray("files").put(entry("b.pth", ModelScopeCatalog.MAX_FILE_BYTES + 1, sha)) },
            spoil("没有大小") { getJSONArray("files").put(entry("b.pth", 0, sha)) },
            spoil("记号少一截") { getJSONArray("files").put(entry("b.pth", 9, "abc")) },
            spoil("认不得的文件") { getJSONArray("files").put(entry("b.exe", 9, sha)) },
            spoil("同一个路径两次") { getJSONArray("files").put(getJSONArray("files").getJSONArray(0)) },
            spoil("一条都没有") { put("files", JSONArray()) },
            spoil("少了一样") { remove("limit") },
            spoil("别的仓库的") { put("repo", "HUGGINGFACE:u/voices") },
            spoil("别的文件夹的") { put("root", "派蒙") },
            spoil("往上跳的文件夹") { put("doors", JSONArray(listOf("派蒙", "../别人"))) },
        )
        for ((what, edit) in bad) {
            shelf.keep(here, RepoHeld(list(here), clock))
            saved.single().writeText(JSONObject(good.toString()).apply(edit).toString())
            assertNull(what, shelf.read(here))
            assertTrue("$what：坏的不留着", saved.isEmpty())
        }
        for (text in listOf("", "{", "[]", "<html>")) {
            shelf.keep(here, RepoHeld(list(here), clock))
            saved.single().writeText(text)
            assertNull(text, shelf.read(here))
            assertTrue(saved.isEmpty())
        }
    }

    /** 两头卡在 2 MiB 上：刚好的存得下读得回，多一个字节就不存，也不留旧的。 */
    @Test fun nothingOverTwoMegabytesIsWrittenOrRead() {
        fun padded(extra: Int) = list(here).copy(rejected = listOf("x".repeat(extra)))
        shelf.keep(here, RepoHeld(padded(0), clock))
        val room = (ShelfFile.MAX_BYTES - saved.single().length()).toInt()
        for (extra in listOf(room - 1, room)) {
            shelf.keep(here, RepoHeld(padded(extra), clock))
            assertEquals(ShelfFile.MAX_BYTES - room + extra, saved.single().length())
            assertEquals(padded(extra), shelf.read(here)?.result)
        }
        shelf.keep(here, RepoHeld(padded(room + 1), clock))
        assertTrue("新的存不下，旧的也不能当新的用", saved.isEmpty())
        shelf.keep(here, RepoHeld(padded(room), clock))
        saved.single().appendText(" ")
        assertNull("别处写大了的也不读", shelf.read(here))
        assertTrue(saved.isEmpty())
    }

    @Test fun halfAnswersAreNotKept() {
        shelf.keep(here, RepoHeld(list(here), clock))
        shelf.keep(here, RepoHeld(list(here).copy(issues = listOf("timeout")), clock))
        assertTrue("没问全的不存", saved.isEmpty())
        shelf.keep(here, RepoHeld(list(here).copy(files = emptyList()), clock))
        assertTrue("空的不存，说不定作者正在传", saved.isEmpty())
    }

    @Test fun onlyTheLatestReposStay() {
        for (i in 1..RepoFileShelf.MAX_LISTS + 5) {
            val card = card(CommunitySource.MODELSCOPE, "r$i")
            shelf.keep(card, RepoHeld(list(card), clock))
            saved.first { it.name == ShelfFile.nameOf(card.key) }.setLastModified(1_000_000_000_000L + i * 10_000L)
        }
        assertEquals(RepoFileShelf.MAX_LISTS, saved.size)
        assertNotNull(shelf.read(card(CommunitySource.MODELSCOPE, "r${RepoFileShelf.MAX_LISTS + 5}")))
        assertNull(shelf.read(card(CommunitySource.MODELSCOPE, "r1")))
        assertFalse("写的时候用的那份不留下", saved.any { it.name.endsWith(".part") })
    }
}
