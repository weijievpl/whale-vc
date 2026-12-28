/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ModelScopeCatalog.FileKind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 魔搭仓库里的文件：认出 .zip，配索引、起名字，还有下载前就能看出来的毛病。 */
class CommunityFitTest {
    private val sha = "0123456789abcdef".repeat(4)

    private fun entry(path: String, size: Long = 55_192_782L, hash: String? = sha, type: String = "blob") =
        JSONObject().put("Path", path).put("Name", path.substringAfterLast('/')).put("Size", size).put("Type", type).apply { if (hash != null) put("Sha256", hash) }

    private fun list(entries: List<JSONObject>) = ModelHubNetwork.parseModelScopeFilesBounded(
        JSONObject().put("Code", 200).put("Data", JSONObject().put("Files", JSONArray(entries))).toString(), "alice", "voices", "master",
    )

    private fun list(vararg paths: String) = list(paths.map { entry(it) })

    private fun card(name: String, title: String? = null, vararg tags: String) = ModelScopeCatalog.ModelCard(
        repoId = "alice/$name", name = name, namespace = "alice", author = null, downloads = null, likes = null, description = null,
        tags = tags.toList(), license = null, modelUrl = "https://modelscope.cn/models/alice/$name", displayName = title,
    )

    private fun doubt(path: String, card: ModelScopeCatalog.ModelCard = card("voices"), size: Long = 55_192_782L) =
        CommunityFit.doubt(list(listOf(entry(path, size))).files.single().metadata, card)

    // ---- 列表不全时配索引（T-159 P2-1 的反例，走真的解析器） ----

    /** 列表里第一个音色配上的索引、标出来的第几代、手动挑时排在最前的那个。 */
    private fun first(entries: List<JSONObject>): Triple<String?, String?, String?> {
        val got = list(entries)
        val voices = RepoVoices.of(got.files, got.whole, card("voices"), got.holes)
        val voice = voices.all.first()
        return Triple(voice.index?.metadata?.name, voice.title.tags.map { it.text }.singleOrNull { it in setOf("v1", "v2") }, voices.indexesFor(voice).firstOrNull()?.metadata?.name)
    }

    private val unnamed = "added_IVF256_Flat_nprobe_1_default_exp_name_v2.index"
    private val notes = (1..2_998).map { entry("0/$it.txt") }

    @Test fun aListCutInsideAFolderDoesNotPairWhateverIsLeft() {
        assertEquals("正好断在 alice 里面，后面可能还有别人", Triple(null, null, unnamed), first(notes + entry("alice/alice.pth") + entry("alice/$unnamed")))
        assertEquals("断在后面的文件夹里，alice 是列全了的", Triple(unnamed, "v2", unnamed), first(notes.drop(1) + entry("alice/alice.pth") + entry("alice/$unnamed") + entry("bob/bob.pth")))
        assertEquals("名字一字不差的照样配", "added_IVF256_Flat_nprobe_1_alice_v2.index", first(notes + entry("alice/alice.pth") + entry("alice/added_IVF256_Flat_nprobe_1_alice_v2.index")).first)
        assertEquals("列表没断，也没有挡下的，那就真的只有这一对", Triple(unnamed, "v2", unnamed), first(listOf(entry("alice/alice.pth"), entry("alice/$unnamed"))))
    }

    @Test fun aVoiceThatWasTurnedAwayMayOwnTheIndex() {
        fun three(bob: Long, index: String = unnamed) = listOf(entry("alice/alice.pth"), entry("alice/$index"), entry(if (index == unnamed) "alice/bob.pth" else "alice/AliceBob.pth", size = bob))
        assertEquals("bob 的大小不对，没列出来，但索引可能是他的", Triple(null, null, unnamed), first(three(bob = 0)))
        assertEquals("bob 列出来了，更看不出是谁的", Triple(null, null, unnamed), first(three(bob = 55_192_782L)))
        assertEquals("索引写着 AliceBob，alice 不能拿", Triple(null, null, "AliceBob.index"), first(three(bob = 0, index = "AliceBob.index")))
    }

    // ---- 认出 .zip ----

    @Test fun zipFilesAreOfferedWithASafeAddressAndHash() {
        val file = list(listOf(entry("英雄/Alex Mercer (PROTOTYPE ) - Weights Model.ZIP", 137_632_013L, sha.uppercase()))).files.single()
        assertEquals(FileKind.ZIP, file.metadata.kind)
        assertEquals(sha, file.sha256)
        assertEquals(
            "https://modelscope.cn/models/alice/voices/resolve/master/%E8%8B%B1%E9%9B%84/Alex%20Mercer%20%28PROTOTYPE%20%29%20-%20Weights%20Model.ZIP",
            file.metadata.downloadUrl,
        )
    }

    @Test fun oversizedAndUnverifiableZipsCannotBeDownloaded() {
        val huge = list(listOf(entry("YuVoice-Studio-win64.zip", 3_946_220_426L)))
        assertTrue(huge.files.isEmpty())
        assertEquals("有 1 个文件不能下载：太大，或无法确认是不是原版", CommunityFit.listNote(huge))
        val unknown = list(listOf(entry("a.zip", hash = null))).files.single()
        val dir = java.nio.file.Files.createTempDirectory("modelzip").toFile()
        try {
            var asked = false
            for (bad in listOf(unknown, list("a.pth").files.single())) {
                assertTrue(runCatching { ModelHubNetwork.downloadModelScopeArchive(bad, dir, { asked = true }, { _, _ -> }) }.isFailure)
            }
            assertFalse("还没联网就拒绝了", asked)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun everyFileKeepsItsOwnHash() {
        val nested = JSONObject().put("Path", "b/model.pth").put("Size", 9).put("Lfs", JSONObject().put("Sha256", "b".repeat(64)))
        val files = list(listOf(entry("b", 0, null, "tree"), entry("a/model.pth", hash = "a".repeat(64)), nested, entry("c/model.pth", hash = "123"))).files
        assertEquals(listOf("a".repeat(64), "b".repeat(64), null), files.map { it.sha256 })
    }

    // ---- 配索引、起名字 ----

    @Test fun aZipNeverTakesAnIndexFromOutside() {
        val files = list("派蒙/派蒙.zip", "派蒙/派蒙.pth", "派蒙/派蒙.index").files
        val (zip, pth, index) = files
        assertEquals(mapOf(pth.metadata.path to index), ModelScopeSelectionPolicy.siblingIndexes(files, whole = true))
        assertNull(ModelScopeSelectionPolicy.siblingIndexes(listOf(zip, index), whole = true)[zip.metadata.path])
    }

    @Test fun voicesFromOneRepoGetTheirOwnNames() {
        val repo = card("RVC_Model_Collection", "RVC模型合集")
        assertEquals("qiqi", ModelScopeSelectionPolicy.voiceName("40k/七七/qiqi.pth", repo))
        assertEquals("丽莎", ModelScopeSelectionPolicy.voiceName("40k/丽莎/model.pth", repo))
        assertEquals("说明不了是谁的，才用仓库名", "neco-arc", ModelScopeSelectionPolicy.voiceName("model.pth", card("neco-arc")))
    }

    // ---- 下载前的提醒 ----

    @Test fun checkpointsAreStoppedBeforeDownloading() {
        for (path in listOf("ASOUL-SVC/G_65600.pth", "logs/D_2333333.pth", "pretrained/f0G40k.pth")) assertTrue(path, doubt(path)!!.blocks)
    }

    @Test fun otherKindsOfVoiceModelsAreOnlyWarnedAbout() {
        val speech = doubt("用于做TTS的模型，基于GPT-SOVITS-5/yu_e5_s690.pth")!!
        assertTrue(speech.note, speech.note.contains("GPT-SoVITS"))
        assertFalse("名字说了不算，还是让人下", speech.blocks)
        assertEquals("v3 以后的名字多一段", speech, doubt("yu_kaiyuan3_e5_s690_l32.pth"))
        assertTrue(doubt("歌手/a.zip", card("so-vits-svc-4.1"))!!.note.contains("So-VITS"))
        assertNull("一个仓库两种都有，没写在文件上的不乱说", doubt("a.pth", card("RVC-and-GPT-SoVITS")))
        assertTrue(doubt("a.pth", size = 627_905_309L)!!.note.contains("训练存档"))
    }

    @Test fun ordinaryRvcFilesRaiseNoDoubt() {
        for (path in listOf("Denia_100e_21100s.pth", "FeiyuVoice-RVC-v1.pth", "qiqi_e200_s3000.pth", "CN/Alice-ZH-v1.zip", "G大调.pth")) assertNull(path, doubt(path))
        assertNull("压缩包里可能有好几个，大一点正常", doubt("合集.zip", size = 900L * 1024 * 1024))
        assertNull(doubt("sovits.index"))
    }

    @Test fun nothingUnverifiableOrUndownloadableGetsPastTheButton() {
        val repo = card("a")
        val good = list(listOf(entry("a.pth", hash = "a".repeat(64)), entry("a.index", hash = "b".repeat(64)))).files
        val bare = list(listOf(entry("a.pth", hash = "123"), entry("a.index", hash = "123"))).files
        assertNull(CommunityFit.refusal(repo, good[0], good[1]))
        assertNull(CommunityFit.refusal(repo, good[0], null))
        assertEquals("请先选一个 .pth 或 .zip 文件", CommunityFit.refusal(repo, null, good[1]))
        assertEquals("这个文件无法确认是不是原版，不能下载", CommunityFit.refusal(repo, bare[0], null))
        assertEquals("这个 .index 无法确认是不是原版，不能下载", CommunityFit.refusal(repo, good[0], bare[1]))
        assertEquals("要登录的先说，别让人白挑一遍", CommunityFit.NEEDS_ACCOUNT, CommunityFit.refusal(repo.copy(needsAccount = true), null, null))
        val checkpoint = list(listOf(entry("G_2333333.pth", hash = "a".repeat(64)))).files.single()
        assertEquals(doubt("G_2333333.pth")!!.note, CommunityFit.refusal(repo, checkpoint, null))
    }

    // ---- 列表上面那句话 ----

    @Test fun anEmptyListSaysWhatIsInThere() {
        assertEquals("里面是 RAR / 7z，鲸变打不开。请在电脑上解开，再导入里面的 .pth", CommunityFit.listNote(list("RVC-50N.7z", "说明.md")))
        assertEquals("这里面没有能导入的 .pth 或 .zip", CommunityFit.listNote(list("GPT_weights/a.ckpt", "README.md")))
        assertEquals("这里面只有索引（.index），没有模型（.pth）", CommunityFit.listNote(list("a.index")))
        assertNull(CommunityFit.listNote(list("a.pth", "a.index", "别的.7z")))
        assertNull(CommunityFit.listNote(list("a.zip")))
        assertEquals("文件夹叫什么不算", emptySet<String>(), list(listOf(entry("v1.7z", 0, null, "tree"), entry("v1.7z/a.pth"))).others)
    }

    @Test fun aListCutShortByTheServerIsAdmitted() {
        fun many(count: Int) = list(List(count) { entry("v$it/a.pth", 1) })
        val cut = many(ModelHubNetwork.SERVER_LIST_LIMIT)
        assertEquals(3_000, cut.files.size)
        assertEquals("这个仓库太大，只列得出前 3000 个文件，后面的这里看不到", CommunityFit.listNote(cut))
        assertEquals("这个仓库太大，只列得出前 10000 个文件，后面的这里看不到", CommunityFit.listNote(cut.copy(listLimit = 10_000)))
        assertNull(CommunityFit.listNote(many(ModelHubNetwork.SERVER_LIST_LIMIT - 1)))
    }

    // ---- 任务条 ----

    @Test fun oneBarCoversDownloadAndInstall() {
        val steps = listOf(0L, 1L, 50L, 100L).map { ArchiveProgress.downloading(it, 100) } + listOf(0, 1, 50, 100).map(ArchiveProgress::installing)
        assertEquals("只往前走", steps.sorted(), steps)
        assertEquals(0, steps.first())
        assertEquals(100, steps.last())
        assertEquals("多收了也不会冲过头", ArchiveProgress.downloading(100, 100), ArchiveProgress.downloading(300, 100))
        assertEquals(0, ArchiveProgress.downloading(5, null))
        assertEquals("2 GiB 也不溢出", 30, ArchiveProgress.downloading(1L shl 30, 1L shl 31))
    }
}
