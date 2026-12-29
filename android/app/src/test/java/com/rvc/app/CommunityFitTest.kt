/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.CommunityFit.Doubt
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

    /** [path] 的毛病，要紧的在前；[beside] 是同一个仓库里别的文件。 */
    private fun doubts(path: String, card: ModelScopeCatalog.ModelCard = card("voices"), size: Long = 55_192_782L, beside: List<String> = emptyList(), whole: Boolean = true): List<Doubt> {
        val files = list(listOf(entry(path, size)) + beside.map { entry(it) }).files.map { it.metadata }
        return CommunityFit.doubts(files.first { it.path == path }, card, CommunityFit.Around(card, files, whole))
    }

    private fun doubt(path: String, card: ModelScopeCatalog.ModelCard = card("voices"), size: Long = 55_192_782L) = doubts(path, card, size).firstOrNull()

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

    /** T-164 P2-1：alice 文件夹里少列了东西。少列的原因有两种：有一个被挡下了，或者列到这里断了。 */
    @Test fun aFolderWithSomethingMissingOnlyPairsOneToOneByRealNames() {
        fun trained(name: String) = "added_IVF9_Flat_nprobe_1_$name.index"
        val cases = mapOf(
            listOf("default_exp_name.pth", "default_exp_name.index") to emptyMap(),
            listOf("default_exp_name_e200.pth", trained("default_exp_name_v2")) to emptyMap(),
            listOf("model.pth", "model.index") to emptyMap(),
            listOf("1.pth", "1.index") to emptyMap(),
            listOf("Alice_v1.pth", "Alice_v2.pth", trained("Alice_v2")) to mapOf("Alice_v2.pth" to trained("Alice_v2")),
            listOf("Alice_e100.pth", "Alice_e200.pth", trained("Alice_v2")) to emptyMap(),
            listOf("Alice.pth", "default_exp_name.index") to emptyMap(),
            listOf("Alice.pth", "AliceBob.index") to emptyMap(),
            listOf("Alice_v1.pth", trained("Alice_v2")) to emptyMap(),
            listOf("Alice.pth", "Alice.index") to mapOf("Alice.pth" to "Alice.index"),
            listOf("Alice_e200_s900.pth", trained("Alice_v2")) to mapOf("Alice_e200_s900.pth" to trained("Alice_v2")),
        )
        for ((names, wanted) in cases) {
            val shown = names.map { entry("alice/$it") }
            val turnedAway = list(shown + entry("alice/另一个.pth", size = 0))
            val cut = list((1..ModelHubNetwork.SERVER_LIST_LIMIT - shown.size).map { entry("0/$it.txt") } + shown)
            for ((why, got) in mapOf("有一个被挡下" to turnedAway, "列到这里断了" to cut)) {
                assertTrue("$why：真的少列了", !got.whole && "alice" in got.holes)
                val voices = RepoVoices.of(got.files, got.whole, card("voices"), got.holes)
                assertEquals("$why $names", wanted, voices.all.mapNotNull { voice -> voice.index?.let { voice.main.metadata.name to it.metadata.name } }.toMap())
                assertTrue("没配上的还能自己挑", voices.all.all { voices.indexesFor(it).isNotEmpty() })
                for (voice in voices.all.filter { it.index == null }) {
                    assertTrue("没配上的索引，不拿来标第几代：${voice.key}", voice.title.tags.none { it.text == "v2" } || "_v2" in voice.key)
                }
            }
        }
    }

    /** T-172 P2-1：有一个文件看得见、却没法校验，列表照样是全的；它在的那个文件夹里，配对一样不走捷径。 */
    @Test fun aFileThatCannotBeVerifiedAlsoRulesOutTheShortcut() {
        for ((names, wanted) in listOf(
            listOf("model.pth", "model.index") to null, listOf("default_exp_name.pth", "default_exp_name.index") to null, listOf("Alice.pth", "other.index") to null,
            listOf("Alice_v1.pth", "Alice_v2.index") to null, listOf("Alice.pth", "Alice.index") to "Alice.index",
        )) {
            val got = list(names.map { entry("alice/$it") } + entry("alice/另一个.zip", hash = null) + entry("bob/bob.pth") + entry("bob/$unnamed"))
            assertTrue("两种说法同时成立", got.whole && got.holes == setOf("alice"))
            val voices = RepoVoices.of(got.files, got.whole, card("voices"), got.holes).all.associate { it.key to it.index?.metadata?.name }
            assertEquals("$names", wanted, voices["alice/${names.first()}"])
            assertEquals("别的文件夹不受牵连", unnamed, voices["bob/bob.pth"])
        }
    }

    @Test fun aCompleteFolderStillKeepsGenerationsApart() {
        assertEquals("不替他配，标的还是文件名上写的 v1，自己照样能挑", Triple(null, "v1", "Alice_v2.index"), first(listOf(entry("alice/Alice_v1.pth"), entry("alice/Alice_v2.index"))))
        assertEquals(Triple("Alice_v2.index", "v2", "Alice_v2.index"), first(listOf(entry("alice/Alice_v2.pth"), entry("alice/Alice_v2.index"))))
    }

    // ---- 运行环境不是音色 ----

    @Test fun softwarePackedAsZipIsNotAVoice() {
        for (path in listOf(
            "ai_runtime_cuda.zip", "models/onnx_output/ai_runtime_ollama.zip", "ai_runtime_transcribe.zip", "assets (rvc_lightwight).zip", "assets.zip", "rvc_lightweight.zip", "pretrained_v2.zip",
            "hubert_base.zip", "rmvpe.zip", "torch-2.1.0-cu118.zip", "python-3.10-embed-amd64.zip", "python.zip", "ffmpeg.zip", "RVC-webui.zip", "RVC1006Nvidia.zip", "uvr5_weights.zip",
        )) assertTrue(path, CommunityFit.runtime(path))
        for (path in listOf(
            "Barracuda.zip", "Human Torch.zip", "Monty Python.zip", "Hubert.zip", "Hubert_e200.zip", "Alice_rmvpe_e200.zip", "RVC_v2.zip", "Assetsu.zip", "ai_hoshino.zip",
            "Pythor.zip", "torch.pth", "ai_runtime_cuda/Alice.zip", "Cuda.index",
        )) assertFalse(path, CommunityFit.runtime(path))
    }

    @Test fun whatWasLeftOutIsAdmitted() {
        fun note(vararg paths: String) = list(*paths).let { CommunityFit.listNote(it, RepoVoices.of(it.files, it.whole, card("x"), it.holes).runtimes) }
        assertEquals("有 2 个压缩包是电脑上用的运行环境，不是音色，没列出来", note("ai_runtime_cuda.zip", "assets.zip", "Alice.zip"))
        assertEquals("这里面的压缩包是电脑上用的运行环境，不是音色", note("ai_runtime_cuda.zip", "README.md"))
        assertNull(note("Alice.zip"))
    }

    // ---- 对方出错和没连上网是两回事 ----

    @Test fun aBrokenSiteIsNotBlamedOnTheNetwork() {
        fun note(issue: String) = CommunityFit.listNote(ModelHubNetwork.ModelScopeFilesResult(emptyList(), emptyList(), listOf(issue)))
        for (code in listOf(400, 403, 429, 500, 502, 503)) assertEquals("$code", CommunityFit.BROKEN, note("ModelScope请求失败（HTTP $code）"))
        assertEquals("目录读不懂，也是对方的事", CommunityFit.BROKEN, note("ModelScope文件列表JSON无效"))
        assertEquals("连一个文件都没有", CommunityFit.BROKEN, CommunityFit.listNote(list(emptyList())))
        assertEquals("这才是没连上", "连不上下载地址，请检查网络后再试", note("Unable to resolve host modelscope.cn"))
        assertEquals("连不上下载地址，请检查网络后再试", note("Read timed out"))
        assertEquals("仓库已经没有了，另有说法", "这个地址上没有文件，可能已经下架", note("请求失败（HTTP 404）"))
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
                assertTrue(runCatching { ModelHubNetwork.downloadModelScopeArchive(ImportOrder(card("voices"), bad, null), dir, dir, { asked = true }, { }, { _, _ -> }) }.isFailure)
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
        for (path in listOf("ASOUL-SVC/G_65600.pth", "logs/D_2333333.pth", "pretrained/f0G40k.pth", "G_2333333.pth", "d_latest.PTH", "Ｇ_100.pth")) {
            assertEquals(path, listOf(Doubt.CHECKPOINT), doubts(path))
        }
    }

    /** T-197：只看文件自己的名字，写成单独一个词才算。 */
    @Test fun otherEnginesAreStoppedByTheirOwnNameOnly() {
        for (name in listOf(
            "demo-gpt_sovits.zip", "so-vits-svc-4.1.zip", "sovits.pth", "alice_diff-svc.pth", "fish_speech.pth", "Seed-VC.zip", "ddsp-svc 6.pth", "alice_vits.pth", "派蒙vits模型.pth", "ＶＩＴＳ.pth",
        )) assertEquals(name, Doubt.OTHER_ENGINE, doubt(name))
        for (name in listOf("invitsong.pth", "vits2.pth", "Levitsky.pth", "seedvc.pth", "évits.pth", "vits/alice.pth")) assertFalse(name, doubts(name).any { it.blocks })
    }

    @Test fun lockedArchivesAreStopped() {
        for (name in listOf("密码.zip", "解压密码123.zip", "加密版.zip", "alice_password_1.zip", "passwd.zip", "Encrypted-Alice.pth", "密码无名.zip", "未加密说明 密码123.zip")) assertEquals(name, Doubt.LOCKED, doubt(name))
        for (name in listOf(
            "无密码.zip", "未加密.pth", "alice (no password).zip", "passwords2.zip", "密码/alice.zip", "无解压密码.zip", "免解压密码.zip", "没有设置密码.zip", "解压密码：无.zip", "已去除密码.zip",
            "password-free.zip", "alice (not encrypted).pth", "no zip password.zip", "alice_password_none.zip",
        )) assertFalse(name, doubts(name).any { it.blocks })
        val said = card("voices").copy(description = "解压密码：1234")
        assertEquals("作者说了有解压密码", Doubt.ZIP_PASSWORD, doubt("a.zip", said))
        assertNull("单个的 .pth 用不着解压", doubt("a.pth", said))
        for (none in listOf("无解压密码", "解压密码：无。直接解压", "不需要解压密码", "ZIP password: none", "ZIP password is not required", "No zip password")) assertNull(none, doubt("a.zip", said.copy(description = none)))
        for (has in listOf("解压密码：无名", "Zip Password: 1234", "本体未加密，压缩包密码 666")) assertEquals(has, Doubt.ZIP_PASSWORD, doubt("a.zip", said.copy(description = has)))
    }

    /** 拦下的一个请求都不发；压缩包和单个文件走的是同一份规矩。 */
    @Test fun aStoppedFileNeverReachesTheNetwork() {
        val dir = java.nio.file.Files.createTempDirectory("blocked").toFile()
        try {
            var asked = 0
            for (path in listOf("demo-gpt_sovits.zip", "密码.zip", "so-vits.zip")) {
                val order = ImportOrder(card("voices"), list(path).files.single(), null)
                val why = runCatching { ModelHubNetwork.downloadModelScopeArchive(order, dir, dir, { asked++ }, { }, { _, _ -> }) }.exceptionOrNull()?.message
                assertEquals("说的就是为什么", doubt(path)!!.note, why)
            }
            assertEquals(0, asked)
            for (path in listOf("G_2333333.pth", "d_latest.PTH")) assertEquals(Doubt.CHECKPOINT.note, ImportOrder(card("voices"), list(path).files.single(), null).refusal)
            assertEquals("索引不能当音色下", Doubt.WRONG_KIND.note, ImportOrder(card("voices"), list("a.index").files.single(), null).refusal)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** 文件夹、仓库、旁边的文件说明不了这一个文件：只提醒。说不到它头上的，选中了才说。 */
    @Test fun whatSurroundsAFileOnlyWarns() {
        assertEquals(listOf(Doubt.NEAR_ENGINE), doubts("so-vits-svc-rvc-models/RVC_v2_Public_Models/voice.zip"))
        assertEquals(listOf(Doubt.NEAR_CHECKPOINT), doubts("G_123/voice.pth"))
        assertEquals("歌手的名字不是训练存档", emptyList<Doubt>(), doubts("G_Dragon/voice.pth"))
        assertEquals(listOf(Doubt.BESIDE_CHECKPOINT), doubts("logs/alice.pth", beside = listOf("logs/G_100.pth")))
        assertEquals("不在一个文件夹里的不相干", emptyList<Doubt>(), doubts("alice.pth", beside = listOf("logs/G_100.pth")))
        for (words in listOf("进群领口令", "加群获取", "完整版付费")) assertEquals(words, listOf(Doubt.CONDITIONS), doubts("alice.pth", card("voices").copy(description = words)))
        assertEquals(emptyList<Doubt>(), doubts("alice.pth", card("voices").copy(description = "免费，无需付费")))
        assertTrue("说的是整个仓库，不在每一行都写", listOf(Doubt.REPO_ENGINE, Doubt.BESIDE_CHECKPOINT, Doubt.CONDITIONS, Doubt.NO_GENERATION).all { it.quiet })
        assertTrue("拦下的一定写在那一行上", Doubt.entries.none { it.blocks && it.quiet })
    }

    @Test fun roundsWithoutAGenerationAreMentionedQuietly() {
        for (path in listOf("Denia_100e_21100s.pth", "qiqi_e200_s3000.pth", "qiqi_e200.pth", "qiqi 300 epochs.pth")) assertEquals(path, listOf(Doubt.NO_GENERATION), doubts(path))
        for (path in listOf("qiqi_e200_s3000_v2.pth", "RVC2/qiqi_e200.pth", "v2/qiqi_e200.pth", "Alice_e200.zip", "Elle200.pth")) assertEquals(path, emptyList<Doubt>(), doubts(path))
        assertEquals("仓库名里写了", emptyList<Doubt>(), doubts("qiqi_e200.pth", card("qiqi-rvc-v2")))
    }

    @Test fun aHugeFileIsJudgedTogetherWithItsList() {
        val big = 300_000_001L
        assertEquals(listOf(Doubt.BIG_ALONE), doubts("a.pth", size = big))
        assertEquals("没列全的不说没有", listOf(Doubt.BIG_UNSEEN), doubts("a.pth", size = big, whole = false))
        assertEquals(listOf(Doubt.BIG), doubts("a.pth", size = big, beside = listOf("a.index")))
        assertEquals("刚好三亿字节的不算", emptyList<Doubt>(), doubts("a.pth", size = 300_000_000L))
    }

    @Test fun theConfirmationShowsWhatIsAboutToBeDownloaded() {
        val files = list(listOf(entry("歌手/a.pth", 300_000_001L), entry("歌手/a.index"))).files
        val words = ImportOrder(card("voices").copy(license = "mit"), files[0], files[1], listOf(Doubt.BIG, Doubt.CONDITIONS)).words()
        for (part in listOf("文件：a.pth（338 MB · 含索引）", "许可：mit", Doubt.BIG.note, Doubt.CONDITIONS.note, "公开可见不等于可以转发或商用")) assertTrue("$part\n$words", part in words)
        assertEquals("魔搭 · alice · 许可未注明", CommunityCardText.origin(card("voices")))
        assertEquals("魔搭 · alice · mit", CommunityCardText.origin(card("voices").copy(license = " mit ")))
    }

    @Test fun otherKindsOfVoiceModelsAreOnlyWarnedAbout() {
        val speech = doubt("用于做TTS的模型，基于GPT-SOVITS-5/yu_e5_s690.pth")!!
        assertTrue(speech.note, speech.note.contains("GPT-SoVITS"))
        assertFalse("名字说了不算，还是让人下", speech.blocks)
        assertEquals("v3 以后的名字多一段", speech, doubt("yu_kaiyuan3_e5_s690_l32.pth"))
        assertTrue(doubt("歌手/a.zip", card("so-vits-svc-4.1"))!!.note.contains("So-VITS"))
        assertTrue("一个仓库两种都有，只轻轻提一句", doubt("a.pth", card("RVC-and-GPT-SoVITS"))!!.quiet)
        assertTrue(doubt("a.pth", size = 627_905_309L)!!.note.contains("训练存档"))
    }

    @Test fun ordinaryRvcFilesRaiseNoDoubt() {
        for (path in listOf("Denia.pth", "FeiyuVoice-RVC-v1.pth", "qiqi_e200_s3000_v2.pth", "CN/Alice-ZH-v1.zip", "G大调.pth", "Gura.pth")) assertNull(path, doubt(path))
        assertNull("压缩包里可能有好几个，大一点正常", doubt("合集.zip", size = 900L * 1024 * 1024))
        assertEquals(emptyList<Doubt>(), doubts("sovits.index"))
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
