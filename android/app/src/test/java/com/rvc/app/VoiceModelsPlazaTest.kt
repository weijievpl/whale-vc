/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.CommunitySource.HUGGINGFACE
import com.rvc.app.CommunitySource.MODELSCOPE
import com.rvc.app.CommunitySource.VOICE_MODELS
import com.rvc.app.ModelScopeCatalog.SortBy
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第三家接进来以后：问它哪几句、和 HuggingFace 重复的只摆一张、点开看到的就是那一个文件、存下来再读还认得。 */
class VoiceModelsPlazaTest {
    private val root = Files.createTempDirectory("voice-models").toFile()

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    private fun listed(id: String, title: String, url: String, who: String? = null, likes: Long? = null, dead: Boolean = false) = ModelScopeCatalog.ModelCard(
        "voice-models/$id", title, "voice-models", who, null, likes, null, emptyList(), null, VoiceModelsCatalog.page(id)!!,
        source = VOICE_MODELS, link = VoiceLink.read(url)!!, dead = dead,
    )

    private fun hosted(repo: String, vararg files: String, downloads: Int = 9) = HuggingFaceCatalog.parseRepo(
        JSONObject().put("id", repo).put("downloads", downloads).put("siblings", JSONArray(files.map { JSONObject().put("rfilename", it) })).toString(),
    )!!

    private fun plus(vararg batch: Pair<CommunitySource, List<ModelScopeCatalog.ModelCard>>, before: CommunityResults = CommunityResults(), sort: SortBy = SortBy.DOWNLOADS) =
        before.plus(batch.associate { (source, cards) -> CommunityLane(source, "x") to ModelScopeCatalog.SearchResult(cards, emptyList(), received = cards.size) }, sort)

    private val keqing = "https://huggingface.co/Dolyfin/Keqing/resolve/main/KeqingEN.zip"

    // ---- 问哪几句 ----

    @Test fun eachWordIsAskedTheWayThisSiteFindsIt() {
        fun asked(words: String, vararg sources: CommunitySource = arrayOf(VOICE_MODELS)) = CommunityTopic.lanes(words, sources.toList()).filter { it.source == VOICE_MODELS }.map { it.phrase }
        assertEquals("连着写和分开写各问一遍", listOf("hutao", "hu tao"), asked("胡桃"))
        assertEquals("几个词合在一句里它搜不到，先问是谁", listOf("hutao", "hu tao"), asked("原神 胡桃 日语"))
        assertEquals("genshin", asked("原神 女声").first())
        assertEquals("自己打的英文名字最说明问题", listOf("hatsune miku"), asked("hatsune miku 日语"))
        assertEquals("它只收 RVC，写了反而搜不到", listOf("hatsune miku"), asked("RVC hatsune miku"))
        assertEquals(listOf("RVC"), asked("rvc"))
        assertEquals("换不成英文的，不白问", emptyList<String>(), asked("隔壁老王", MODELSCOPE, HUGGINGFACE, VOICE_MODELS))
        assertEquals("只选了它一家，照样去问一声", listOf("隔壁老王"), asked("隔壁老王"))
        for (topic in CommunityTopic.entries) {
            val phrases = topic.asked(VOICE_MODELS)
            assertTrue("$topic 一家小网站，一次最多两句", phrases.size in 1..2 && phrases.all { words -> words.all { it.code < 128 } && ' ' !in words })
        }
        for (name in CharacterNames.asked.keys) assertTrue(name, asked(name).size in 1..2)
    }

    // ---- 一个文件只摆一张 ----

    @Test fun theSameFileOnTwoSitesIsShownOnce() {
        val original = hosted("dolyfin/keqing", "README.md", "KeqingEN.zip")
        val got = plus(VOICE_MODELS to listOf(listed("1", "Keqing EN", "$keqing?download=true"), listed("2", "Keqing blob", keqing.replace("resolve", "blob")), listed("3", "Lumine", keqing.replace("KeqingEN", "Lumine"))), HUGGINGFACE to listOf(original))
        assertEquals("留原主那张，上面有下载量", listOf("keqing", "Lumine"), got.cards.map { it.name })
        val whole = plus(VOICE_MODELS to listOf(listed("4", "Keqing repo", "https://huggingface.co/Dolyfin/Keqing/tree/main")), HUGGINGFACE to listOf(original))
        assertEquals("登记的是整个仓库，也是同一个", listOf(original), whole.cards)
    }

    @Test fun oneVoiceOfABigCollectionIsNotADuplicate() {
        val many = hosted("Dolyfin/Keqing", "KeqingEN.zip", "Lumine.zip")
        val got = plus(HUGGINGFACE to listOf(many), VOICE_MODELS to listOf(listed("1", "Keqing EN", keqing)))
        assertEquals("合集里翻半天，不如直接指着它的那一张", 2, got.cards.size)
        assertNull("好几个的说不出是哪个", many.sole)
        assertEquals("训练存档和工具包不算音色", "a/Keqing.pth", hosted("u/v", "a/Keqing.pth", "a/added_Keqing.index", "G_2333333.pth", "assets.zip").sole)
    }

    @Test fun cardsAlreadyOnScreenStayPut() {
        val first = plus(VOICE_MODELS to listOf(listed("1", "Keqing EN", keqing), listed("9", "Drive", "https://drive.google.com/file/d/1abc/view")))
        val then = plus(HUGGINGFACE to listOf(hosted("Dolyfin/Keqing", "KeqingEN.zip"), hosted("u/other", "o.zip")), before = first)
        assertEquals("晚到的那张不来顶替，也不再摆一张", listOf("Keqing EN", "Drive", "other"), then.cards.map { it.name })
        val again = plus(VOICE_MODELS to listOf(listed("7", "Drive again", "https://drive.google.com/file/d/1abc/view")), before = then)
        assertEquals("同一个网盘文件登记了两遍", 3, again.cards.size)
        assertEquals(again.cards.size, again.cards.map { it.key }.toSet().size)
    }

    /** 第二次问没给文件名的那回：同一个仓库的两张卡认法不一样，也不能摆成两张（列表拿仓库名当记号，重了会崩）。 */
    @Test fun aRepoWithAndWithoutItsFileNamesIsStillOneRepo() {
        val bare = HuggingFaceCatalog.parseRepo("""{"id":"Dolyfin/Keqing","downloads":9}""")!!
        val got = plus(HUGGINGFACE to listOf(bare), before = plus(HUGGINGFACE to listOf(hosted("Dolyfin/Keqing", "KeqingEN.zip"))))
        assertEquals(1, got.cards.size)
    }

    // ---- 摆在哪、写什么 ----

    @Test fun whatCannotBeDownloadedHereSaysSoAndGoesLast() {
        val outside = listed("1", "Drive voice", "https://drive.google.com/file/d/1abc/view", likes = 500)
        val dead = listed("2", "Gone voice", keqing.replace("EN", "Old"), dead = true)
        val good = listed("3", "Sensei (Blue Archive The Animation) (RVC V2) (OG Pretrain) (135 Epochs)", keqing)
        val got = plus(VOICE_MODELS to listOf(outside, dead, good), sort = SortBy.OVERALL)
        assertEquals("能下的排最前，收藏再多也一样", listOf(good, outside, dead), got.cards)
        fun tags(card: ModelScopeCatalog.ModelCard) = CommunityCardText.tags(card).map { it.text }
        assertTrue("外部网盘·打开原页" in tags(outside) && outside.usable)
        assertTrue("原来的链接失效了" in tags(dead) && "没有能导入的文件" !in tags(dead))
        assertFalse("失效的跟着「隐藏明显不兼容的仓库」一起藏", dead.usable)
        assertNull("写着拿什么底模训练的，不等于它是底模", CommunityRanking.aside(good))
        assertFalse("Blue Archive 是作品名，不是合集", "大合集" in tags(good) || "大合集" in CommunityRanking.badges(hosted("u/blue_archive_shiroko", "a.pth")))
        assertTrue("蔚蓝档案" in tags(good))
        assertEquals("https://voice-models.com/model/1", RepoLinks.pageOf(outside, "hf-mirror.com"))
    }

    @Test fun peopleWithoutANameAreNotOnePerson() {
        val nobody = (1..30).map { listed("n$it", "Voice $it", keqing.replace("EN", "$it")) }
        val prolific = (1..30).map { listed("p$it", "Song $it", keqing.replace("EN", "p$it"), who = "Jose5808") }
        val crowd = CommunityRanking.crowd(nobody + prolific, "RVC", emptySet(), done = false)
        assertEquals("没留名字的各算各的，留了名字的照样折起来", 30, crowd.cards.count { it.author == null })
        assertEquals("Jose5808", crowd.cards.first { it.author != null }.by)
        assertTrue(crowd.cards.count { it.author != null } < 10 && crowd.folds.size == 1)
        assertEquals("就是在找这个人的，不折", 60, CommunityRanking.crowd(nobody + prolific, "jose5808", emptySet(), done = false).cards.size)
    }

    @Test fun theHeadlineTellsWhoItIs() {
        fun title(text: String) = VoiceTitles(listed("1", text, keqing)).ofRepo().text.removeSuffix(text)
        assertEquals("刻晴 · ", title("Keqing - Genshin Impact JP [RVC V2 | 500 Epochs] (iroaK)"))
        assertEquals("作品写在前面的", "丹恒 · ", title("Genshin Impact: Dan Heng [EN VA: Nicholas Leung] (RVC V2; 16 Epochs)"))
        assertEquals("配音演员的名字不算", "迪希雅 · ", title("Dehya - Ayaka Fukuhara (Genshin Impact) (Japanese) [RVC v2]"))
        for (none in listOf("Girl Model", "[RVC v2] [300 Epochs]", "(((", "Takato - Brian Beacock (Digimon Tamers)")) assertEquals(none, "", title(none))
    }

    // ---- 点开 ----

    private val sha = "b".repeat(64)
    private fun tree(vararg paths: String) = HuggingFaceCatalog.readTree(
        paths.map { JSONObject().put("type", "file").put("path", it).put("size", 57_000_000).put("lfs", JSONObject().put("oid", sha).put("size", 57_000_000)) }, "Dolyfin", "Keqing",
    )

    private fun browse(card: ModelScopeCatalog.ModelCard, answer: () -> ModelHubNetwork.ModelScopeFilesResult, use: suspend (RepoBrowser) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            val repos = RepoBrowser(scope, RepoFileShelf({ File(root, "files") }), fetch = { _, _ -> answer() }, disk = Dispatchers.Unconfined, sorting = Dispatchers.Unconfined)
            repos.open(card)
            withTimeout(10_000) { while (repos.view.value!!.loading) delay(1) }
            use(repos)
        } finally {
            scope.cancel()
        }
    }

    @Test fun openingShowsThatOneFileReadyToDownload() {
        val card = listed("1", "Keqing EN", "https://huggingface.co/Dolyfin/Keqing/blob/main/EN/KeqingEN.pth")
        browse(card, { tree("EN/KeqingEN.pth", "EN/added_KeqingEN_v2.index", "EN/Lumine.pth", "EN/added_Lumine_v2.index") }) { repos ->
            val view = repos.view.value!!
            assertEquals("旁边别人的不摆", listOf("EN/KeqingEN.pth"), view.voices.all.map { it.key })
            assertEquals("就一个，替他选好", "EN/KeqingEN.pth", view.picked?.key)
            assertEquals("EN/added_KeqingEN_v2.index", view.index?.metadata?.path)
            assertNull(view.note)
            assertTrue(repos.mayImport())
            val file = view.picked!!.main.metadata
            assertEquals("真去下的是 HuggingFace，官网不通时照样能换镜像", listOf(HUGGINGFACE, "https://huggingface.co/Dolyfin/Keqing/resolve/main/EN/KeqingEN.pth"), listOf(file.source, file.downloadUrl))
        }
        // 存进手机的那份，下次断着网也打得开。
        browse(card, { error("timeout") }) { repos -> assertEquals("EN/KeqingEN.pth", repos.view.value!!.picked?.key) }
    }

    /** 同一个文件夹里两个模型、一份没写名字的索引：只摆了一个，也不能就当它是独苗，把索引配给它。 */
    @Test fun hidingTheNeighboursDoesNotMisassignTheirIndex() {
        val card = listed("1", "Keqing EN", "https://huggingface.co/Dolyfin/Keqing/resolve/main/EN/KeqingEN.pth")
        browse(card, { tree("EN/KeqingEN.pth", "EN/Lumine.pth", "EN/added_IVF256_Flat_nprobe_1_default_exp_name_v2.index") }) { repos ->
            val view = repos.view.value!!
            assertNull(view.index)
            assertEquals("自己还能挑", 1, view.voices.indexes.size)
        }
    }

    @Test fun aLinkThatLeadsNowhereIsExplained() {
        fun note(url: String, answer: () -> ModelHubNetwork.ModelScopeFilesResult): String? {
            var said: String? = null
            root.deleteRecursively()
            browse(listed("1", "x", url), answer) { repos ->
                said = repos.view.value!!.note
                assertFalse(repos.mayImport())
            }
            return said
        }
        assertEquals("仓库没了", CommunityFit.GONE, note(keqing) { throw java.io.IOException("请求失败（HTTP 404）") })
        assertEquals("仓库还在，文件没了", CommunityFit.GONE, note(keqing) { tree("Lumine.zip") })
        assertEquals("里面是 RAR / 7z，鲸变打不开。请在电脑上解开，再导入里面的 .pth", note(keqing.replace(".zip", ".7z")) { tree("Lumine.zip") })
        assertEquals("链接指着的不是 .pth 或 .zip，鲸变导入不了", note(keqing.replace(".zip", ".mp3")) { tree("Lumine.zip") })
        assertEquals("对方平台出错不能说成文件没了", CommunityFit.BROKEN, note(keqing) { error("HuggingFace请求失败（HTTP 500）") })
        assertEquals("整个仓库的，照一般仓库说", "这里面没有能导入的 .pth 或 .zip", note("https://huggingface.co/Dolyfin/Keqing") { tree("README.md") })
    }

    // ---- 存下来 ----

    @Test fun starsRememberWhereTheFileIs() {
        val shelf = PlazaShelf({ File(root, "stars.json") }, { File(root, "lists") })
        val cards = listOf(
            listed("1", "Keqing EN", keqing, who = "Dolyfin", likes = 7), listed("2", "Drive", "https://drive.google.com/file/d/1abc/view?usp=sharing"),
            listed("3", "Gone", "https://huggingface.co/a/b/tree/main/c d", dead = true), hosted("Dolyfin/Keqing", "KeqingEN.zip"),
        )
        assertTrue(shelf.keepStars(cards))
        assertEquals(cards, PlazaShelf({ File(root, "stars.json") }, { File(root, "lists") }).stars())
        File(root, "stars.json").writeText(
            """{"cards":[{"src":"VOICE_MODELS","id":"voice-models/1","name":"改过的","url":"https://evil.example/","link":"javascript:alert(1)"},{"src":"VOICE_MODELS","id":"voice-models/a?b"},""" +
                """{"src":"HUGGINGFACE","id":"a/b","link":"https://huggingface.co/x/y"}]}""",
        )
        val (odd, plain) = PlazaShelf({ File(root, "stars.json") }, { File(root, "lists") }).stars()
        assertEquals("地址按编号重新写，不信存着的", "https://voice-models.com/model/1", odd.modelUrl)
        assertTrue("认不出的链接，当成只能看原页", odd.link == null && odd.outside)
        assertNull("别家的卡片没有这一项", plain.link)
    }
}
