/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.CommunityRanking.Aside
import com.rvc.app.ModelScopeCatalog.FileKind
import com.rvc.app.ModelScopeCatalog.SortBy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 搜索结果怎么摆：名字和标签都取自两家网站上真有的仓库。往后放的不藏，折起来的点得开，摆出来的不会自己消失。 */
class CommunityRankingTest {
    private fun card(repo: String, title: String? = null, vararg tags: String, source: CommunitySource = CommunitySource.MODELSCOPE) = ModelScopeCatalog.ModelCard(
        repo, repo.substringAfter('/'), repo.substringBefore('/'), null, null, null, null, tags.toList(), null, source.repoUrl(repo), displayName = title, source = source,
    )

    private fun CommunitySource.repoUrl(repo: String) = if (this == CommunitySource.HUGGINGFACE) "https://huggingface.co/$repo" else "https://modelscope.cn/models/$repo"

    // ---- 像不像音色 ----

    @Test fun backupsOfBaseModelsAndSoftwareGoLast() {
        for (card in listOf(
            card("NaClNeZn/RVC-Basic-Model", "RVC 基础模型"), card("weizuo/rvc-model", "rvc一键运行模型"), card("TTJX03/rvc-windows-packages"), card("zscode/rvc-packages"),
            card("a/rvc_pretrained_v2", null, "rvc"), card("a/RVC-WebUI"), card("a/b", "RVC 整合包 50 系显卡版"), card("a/rmvpe"), card("a/hubert_base"),
        )) assertEquals(card.repoId, Aside.SOFTWARE, CommunityRanking.aside(card))
    }

    @Test fun modelsOfOtherKindsGoLast() {
        for (card in listOf(
            card("notfakerv/RV-Cyber-Mini-1", null, "text-generation"), card("ai2apps/MLX-RVC-Serena-E70", null, "mlx", "voice-conversion"),
            card("rvchi-schwenn/beit-base-finetuned", null, "transformers", "beit", "image-classification"), card("moyun520/svc-models", "so-vits-svc 模型归档"),
            card("a/genshin_dress", "原神旗袍风格 LoRA"), card("a/keqing-gpt-sovits"), card("a/刻晴TTS"),
        )) assertEquals(card.repoId, Aside.OTHER, CommunityRanking.aside(card))
    }

    @Test fun lockedEmptyAndPaidReposGoLastToo() {
        assertEquals(Aside.SHUT, CommunityRanking.aside(card("a/b", "精选女声 RVC 加密音色库 #2")))
        assertEquals(Aside.SHUT, CommunityRanking.aside(card("a/rvc-ops").copy(inside = emptySet())))
        assertEquals("代码空壳", Aside.SHUT, CommunityRanking.aside(card("a/rvc").copy(bytes = 40_000)))
        assertEquals(Aside.SHUT, CommunityRanking.aside(card("a/rvc", source = CommunitySource.HUGGINGFACE).copy(needsAccount = true)))
        assertEquals(Aside.PAID, CommunityRanking.aside(card("a/b", "御姐音 RVC（付费）")))
        for (said in listOf("免费", "无需付费", "不收费", "非付费")) assertNull(said, CommunityRanking.aside(card("a/b", "御姐音 RVC $said")))
    }

    /** 名字里碰巧有这些字的真音色，一个都不能往后放。 */
    @Test fun realVoicesStayWhereTheyAre() {
        for (card in listOf(
            card("moyun520/aivoices-rvc-1"), card("aihobbyist/RVC_Model_Collection", "RVC模型合集"), card("Esmerubphire/FeiyuVoice-RVC", "肥鱼RVC声库v1", "rvc", "voice-conversion"),
            card("moyun520/rvc-models-batch2", "RVC 模型归档 第二批 (非 Weights.gg 合集)"), card("Chitsanfei0v0/rvc-emu-model"), card("a/Alice_rmvpe_e200"), card("a/Hubert-Farnsworth-RVC"),
            card("a/Alan-Watts"), card("a/genshin-voice-packages"), card("a/RVC-Basic-Male-Voice"), card("a/keqing-rvc-gpt-sovits"), card("a/Lora-Bukkit-RVC"),
            card("a/anon", null, "audio-to-audio", "text-generation", source = CommunitySource.HUGGINGFACE),
        )) assertNull(card.repoId, CommunityRanking.aside(card))
    }

    @Test fun sinkingKeepsEveryoneAndTheirOrder() {
        val batch = listOf(card("a/RVC-WebUI"), card("a/one"), card("a/b", "RVC 加密"), card("a/two"), card("a/rmvpe"), card("a/three"))
        assertEquals(listOf("one", "two", "three", "RVC-WebUI", "b", "rmvpe"), CommunityRanking.sink(batch).map { it.name })
    }

    private val lane = CommunityLane(CommunitySource.MODELSCOPE, "RVC")
    private val other = CommunityLane(CommunitySource.HUGGINGFACE, "RVC")
    private fun page(vararg cards: ModelScopeCatalog.ModelCard) = ModelScopeCatalog.SearchResult(cards.toList(), emptyList(), received = cards.size, last = false, next = cards.first().key)

    @Test fun whateverTheSortNewCardsNeverPushInFrontOfOldOnes() {
        val base = card("weizuo/rvc-model", "rvc一键运行模型").copy(downloads = 14_005)
        for (sort in SortBy.entries) {
            val one = CommunityResults.of(listOf(lane)).plus(mapOf(lane to page(base, card("a/one").copy(downloads = 9))), sort)
            assertEquals("$sort", listOf("one", "rvc-model"), one.cards.map { it.name })
            val two = one.plus(mapOf(lane to page(card("a/two"), card("a/three"))), sort)
            assertEquals("$sort：第二页接在后面，第一页沉底的不跟着往下跑", listOf("one", "rvc-model"), two.cards.take(2).map { it.name })
            assertEquals(4, two.cards.size)
        }
    }

    @Test fun overallLooksAtMoreThanDownloads() {
        fun made(name: String) = card("a/$name-rvc").copy(downloads = 100, likes = 3)
        val good = made("好").copy(name = "好-RVC-48k", inside = setOf(FileKind.PTH, FileKind.INDEX), license = "mit")
        val plain = made("平")
        val loud = card("a/热门").copy(downloads = 130)
        assertTrue(CommunityRanking.score(good) > CommunityRanking.score(plain) && CommunityRanking.score(plain) > CommunityRanking.score(loud))
        assertTrue("差得远的，还是多人用的在前", CommunityRanking.score(card("a/x").copy(downloads = 50_000, likes = 200)) > CommunityRanking.score(good))
        val there = listOf(card("h/1", source = CommunitySource.HUGGINGFACE), card("h/2-rvc", source = CommunitySource.HUGGINGFACE))
        val batch = mapOf(lane to page(loud, plain, good), other to page(*there.toTypedArray()))
        fun order(sort: SortBy) = CommunityResults.of(listOf(lane, other)).plus(batch, sort).cards.map { it.name }
        assertEquals("各家自己比，再一家一个轮着来", listOf("好-RVC-48k", "2-rvc", "平-rvc", "1", "热门"), order(SortBy.OVERALL))
        assertEquals("按下载排就只看下载", listOf("热门", "平-rvc", "好-RVC-48k"), order(SortBy.DOWNLOADS).filter { it.length > 1 && it != "2-rvc" })
    }

    // ---- 搜的是哪一类 ----

    private val diva = card("h/LEON-VOCALOID-RVC", source = CommunitySource.HUGGINGFACE).copy(downloads = 900)
    private val singer = card("h/Jeff-Singing-RVC2", source = CommunitySource.HUGGINGFACE).copy(downloads = 500)
    private val everyday = card("h/walnut-rvc", source = CommunitySource.HUGGINGFACE).copy(downloads = 40)
    private val both = card("m/both-rvc", "全音域 唱歌").copy(downloads = 8)
    private val steady = card("m/steady-rvc", "御姐 全音域").copy(downloads = 3)

    private fun sorted(words: String, sort: SortBy): List<String> =
        CommunityResults.of(listOf(lane), CommunityWords.aim(words)).plus(mapOf(lane to page(diva, singer, everyday, both, steady)), sort).cards.map { it.name.substringBefore('-') }

    @Test fun fullRangeIsNoLongerBuriedUnderSingers() {
        assertEquals("写着的在前，日常音色居中，唱歌的在后；每一段里还是按下载", listOf("both", "steady", "walnut", "LEON", "Jeff"), sorted("全音域", SortBy.DOWNLOADS))
        assertEquals("综合：只写着全音域的，比又写着唱歌的更对路", listOf("steady", "both", "walnut", "LEON", "Jeff"), sorted("全音域", SortBy.OVERALL))
    }

    @Test fun singingBringsVirtualSingersAndSingersForward() {
        for (sort in listOf(SortBy.DOWNLOADS, SortBy.OVERALL)) assertEquals("$sort", listOf("LEON", "Jeff", "both"), sorted("唱歌", sort).take(3))
        assertEquals(listOf("LEON", "Jeff", "both", "walnut", "steady"), sorted("虚拟歌姬", SortBy.OVERALL))
        assertEquals("别的词不动先后", listOf("LEON", "Jeff", "walnut", "both", "steady"), sorted("原神", SortBy.DOWNLOADS))
    }

    @Test fun aLaterPageIsSortedOnItsOwn() {
        val first = CommunityResults.of(listOf(lane), CommunityWords.aim("全音域")).plus(mapOf(lane to page(singer, everyday)), SortBy.DOWNLOADS)
        val second = first.plus(mapOf(lane to page(diva, steady)), SortBy.DOWNLOADS)
        assertEquals("第二页也照着排，但不往已经摆出来的前面挤", listOf("walnut-rvc", "Jeff-Singing-RVC2", "steady-rvc", "LEON-VOCALOID-RVC"), second.cards.map { it.name })
    }

    /** T-197：说的是什么在前、什么在后，不再说谁没有写什么。 */
    @Test fun theListSaysWhatComesFirst() = runBlocking {
        suspend fun search(words: String, vararg found: Pair<String, List<ModelScopeCatalog.ModelCard>>) =
            CommunityResults.of(words, listOf(CommunitySource.HUGGINGFACE)).next(SortBy.DOWNLOADS) { ask ->
                val cards = found.toMap()[ask.lane.phrase].orEmpty()
                ModelScopeCatalog.SearchResult(cards, emptyList(), received = cards.size, last = true)
            }
        val everydayFirst = "已优先展示通用对话音色，纯歌唱、虚拟歌姬音色已后置。"
        val talk = search("通用对话", "RVC" to listOf(diva, singer, both, everyday))
        assertEquals("宽着搜，只管唱歌的沉到底；又能唱又全音域的不算只管唱歌", listOf("both-rvc", "walnut-rvc", "LEON-VOCALOID-RVC", "Jeff-Singing-RVC2"), talk.cards.map { it.name })
        assertEquals(everydayFirst, CommunityCardText.scene(talk))
        val none = search("全音域", "RVC" to listOf(singer, everyday))
        assertEquals("不是一张空白页", listOf("walnut-rvc", "Jeff-Singing-RVC2"), none.cards.map { it.name })
        assertEquals("一个都没写着，就不冒充是全音域的", everydayFirst, CommunityCardText.scene(none))
        val some = search("全音域", "rvc full range" to listOf(steady), "RVC" to listOf(everyday))
        assertEquals(listOf("steady-rvc", "walnut-rvc") to "写着全音域的排在最前，纯歌唱、虚拟歌姬音色已后置。", some.cards.map { it.name } to CommunityCardText.scene(some))
        assertEquals("已优先展示唱歌翻唱音色。", CommunityCardText.scene(search("唱歌", "rvc sing" to listOf(everyday, singer))))
        assertEquals("已优先展示虚拟歌姬音色。", CommunityCardText.scene(search("虚拟歌姬", "rvc vocaloid" to listOf(diva), "rvc utau" to listOf(everyday))))
        assertNull("没有写着唱歌的，就不说优先摆了它", CommunityCardText.scene(search("唱歌", "rvc sing" to listOf(everyday))))
        assertNull("什么都没搜到时，说的是没搜到", CommunityCardText.scene(search("通用对话")))
        assertNull("别的词不说", CommunityCardText.scene(search("原神", "rvc genshin" to listOf(everyday))))
    }

    /** 顶上那句说的是眼前这些：藏起来的不算，几样一起打、并没有往后放的也不说。 */
    @Test fun theLineOnTopOnlySaysWhatIsTrueOfTheListBelow() {
        fun line(words: String, cards: List<ModelScopeCatalog.ModelCard>, shown: List<ModelScopeCatalog.ModelCard> = cards) =
            CommunityCardText.scene(CommunityResults(cards, aim = CommunityWords.aim(words)), shown)
        assertEquals("已优先展示虚拟歌姬音色。", line("虚拟歌姬", listOf(diva, everyday)))
        assertNull("写着歌姬的那个没列出来，就不说优先摆了它", line("虚拟歌姬", listOf(diva, everyday), shown = listOf(everyday)))
        assertNull("全都藏起来了", line("通用对话", listOf(diva), shown = emptyList()))
        assertNull("两样都要，唱歌的没有往后放", line("全音域 唱歌", listOf(steady, singer)))
        assertEquals("写着全音域的排在最前，纯歌唱、虚拟歌姬音色已后置。", line("全音域", listOf(steady, singer)))
    }

    // ---- 小标签 ----

    @Test fun badgesComeOnlyFromWhatTheCardSays() {
        fun badges(repo: String, title: String? = null, vararg tags: String, bytes: Long? = null) = CommunityRanking.badges(card(repo, title, *tags).copy(bytes = bytes))
        assertEquals(listOf("大合集"), badges("aihobbyist/RVC_Model_Collection", "RVC模型合集"))
        assertEquals("名字没说，但有 100 GB", listOf("大合集"), badges("moyun520/aivoices-rvc-1", bytes = 101_661_082_191))
        assertEquals(listOf("48k"), badges("a/Keqing_48k"))
        assertEquals(listOf("48k"), badges("a/b", "刻晴 48kHz RVC"))
        assertEquals(listOf("大合集", "48k"), badges("a/genshin-archive", null, "48000"))
        for (none in listOf("a/tomori-rvc-40k", "a/G_48000k", "a/keqing-e148k", "a/collected-works", "a/v1.48")) assertEquals(none, emptyList<String>(), badges(none))
        assertEquals("一个音色带着训练存档，也有几个 GB", emptyList<String>(), badges("seed200/MYSIR_DFY_YU1", "铭言的大肥鱼鱼音模型V1", bytes = 4_344_248_144))
        assertEquals("不像音色的不贴好话", emptyList<String>(), badges("NaClNeZn/RVC-Basic-Model", "RVC 基础模型合集 48k", bytes = 33_000_000_000))
    }

    @Test fun theCardSaysWhyItIsDownThere() {
        fun tags(card: ModelScopeCatalog.ModelCard) = CommunityCardText.tags(card.copy(license = "mit")).map { it.text to it.hue }
        assertEquals("像是底模或软件" to CommunityHue.AMBER, tags(card("weizuo/rvc-model", "rvc一键运行模型")).first())
        assertEquals("不像 RVC 音色" to CommunityHue.AMBER, tags(card("moyun520/svc-models", "so-vits-svc 模型归档")).first())
        assertTrue("大合集" to CommunityHue.VIOLET in tags(card("aihobbyist/RVC_Model_Collection", "RVC模型合集")))
        val shut = tags(card("a/rvc-ops").copy(inside = emptySet())).filter { it.second == CommunityHue.AMBER }
        assertEquals("一句就够，不说两遍", 1, shut.size)
    }

    // ---- 一位作者连着一大串 ----

    private fun flood(author: String, count: Int) = (1..count).map { card("$author/m$it") }
    private fun names(crowd: CommunityRanking.Crowd) = crowd.cards.map { it.repoId }

    @Test fun oneAuthorShowsTwoAndFoldsTheRest() {
        val cards = flood("sail-rvc", 17) + flood("bob", 2) + flood("Sail-RVC", 1)
        val got = CommunityRanking.crowd(cards, "RVC", emptySet(), done = false)
        assertEquals(listOf("sail-rvc/m1", "sail-rvc/m2", "bob/m1", "bob/m2"), names(got))
        val fold = got.folds.values.single()
        assertEquals("大小写不同也是同一位", 16, fold.count)
        assertEquals("写在他摆出来的最后一张卡上", cards[1].key, got.folds.keys.single())
        assertEquals("这位作者还有 16 个", CommunityCardText.fold(fold))
        val open = CommunityRanking.crowd(cards, "RVC", setOf(fold.author), done = false)
        val box = open.folds.getValue(cards[1].key)
        assertEquals("收起这位作者的另外 16 个", CommunityCardText.fold(box))
        assertEquals("点开了，列表一张都不多：全在那张卡的框里", names(got), names(open))
        assertEquals("框里按原来的先后，没有别人的", (3..17).map { "sail-rvc/m$it" } + "Sail-RVC/m1", box.rest.map { it.repoId })
    }

    /** 老板真机上看到的：点开以后那几张散在十几行以外，中间还夹着别人的。 */
    @Test fun openingAFoldNeverScattersOrRepeatsAnyone() {
        val authors = listOf("arky", "kaleb", "arky", "mia", "arky", "arky", "zed", "arky", "kaleb", "kaleb", "kaleb", "arky")
        val cards = List(CommunityRanking.WINDOW * 3) { i -> card("${authors[i % authors.size]}/m$i") }
        val shut = CommunityRanking.crowd(cards, "RVC", emptySet(), done = false)
        val everyone = shut.folds.values.map { it.author }.toSet()
        assertEquals("四位都有折着的", 4, everyone.size)
        for (open in listOf(emptySet(), setOf(everyone.first()), everyone)) {
            val got = CommunityRanking.crowd(cards, "RVC", open, done = false)
            assertEquals("开着关着，列表都是同样那几张", names(shut), names(got))
            assertEquals(open, got.folds.values.filter { it.open }.map { it.author }.toSet())
            val all = got.cards.map { it.key } + got.folds.values.flatMap { it.rest }.map { it.key }
            assertEquals("合起来一个不少", cards.map { it.key }.toSet(), all.toSet())
            assertEquals("也没有哪个出现两次", all.size, all.toSet().size)
            for ((anchor, fold) in got.folds) {
                val here = got.cards.first { it.key == anchor }
                assertTrue("框里全是这张卡的作者", fold.rest.all { CommunityRanking.authorOf(it) == CommunityRanking.authorOf(here) && CommunityRanking.authorOf(it) == fold.author })
            }
        }
    }

    @Test fun oneLineInTheBoxSaysWhatMatters() {
        val plain = card("u/Keqing_48k", "刻晴").copy(downloads = 12_300, license = "mit")
        assertEquals("名字和许可不重复写", CommunityCardText.tags(plain).dropLast(1).joinToString(" · ") { it.text }, CommunityCardText.brief(plain))
        assertTrue(CommunityCardText.brief(plain)!!.contains("1.2 万") && "mit" !in CommunityCardText.brief(plain)!!)
        val drive = plain.copy(repoId = "u/x", name = "x-rvc-v2", displayName = null, downloads = null, likes = null)
        assertNull("只剩「RVC v2」这种人人都有的，就不写这一行", CommunityCardText.brief(drive))
        assertTrue("用不了的先说", CommunityCardText.brief(plain.copy(inside = emptySet()))!!.startsWith("没有能导入的文件"))
        assertEquals("再看剩下的 6 个", CommunityCardText.foldMore(6))
        assertEquals("再看剩下的 ${CommunityRanking.BOX} 个", CommunityCardText.foldMore(CommunityRanking.BOX))
        assertEquals("再看 ${CommunityRanking.BOX} 个，还剩 37 个", CommunityCardText.foldMore(37))
    }

    @Test fun someoneLookingForThatAuthorSeesEverything() {
        val cards = flood("sail-rvc", 20)
        for (words in listOf("sail-rvc", "Sail", "sailrvc 女声")) assertEquals(words, 20, CommunityRanking.crowd(cards, words, emptySet(), done = false).cards.size)
        for (words in listOf("rvc", "女声", "sa", null)) assertEquals("$words", 2, CommunityRanking.crowd(cards, words, emptySet(), done = false).cards.size)
    }

    @Test fun aShortListIsNotFoldedOnceItIsAll() {
        val cards = flood("a", CommunityRanking.FEW)
        assertEquals(CommunityRanking.FEW, CommunityRanking.crowd(cards, "x", emptySet(), done = true).cards.size)
        assertEquals("后面还有的时候先折着", 2, CommunityRanking.crowd(cards, "x", emptySet(), done = false).cards.size)
        assertEquals(2, CommunityRanking.crowd(cards + card("a/more"), "x", emptySet(), done = true).cards.size)
    }

    /** 往下接着加载时，已经看见的卡片一张都不能少，也不能换位置。 */
    @Test fun whatIsOnScreenNeverDisappearsWhileLoadingMore() {
        val all = (0 until 260).map { i -> card("${listOf("sail-rvc", "sail-rvc", "sail-rvc", "bob", "amy", "u$i")[i * 7 % 6]}/m$i") }
        for (open in listOf(emptySet(), setOf(CommunityRanking.authorOf(all.first { it.namespace == "bob" })))) {
            var before = emptyList<String>()
            for (size in 1..all.size) {
                val now = names(CommunityRanking.crowd(all.take(size), "RVC", open, done = size == all.size))
                assertEquals("加载到第 $size 个", before, now.take(before.size))
                before = now
            }
            val last = CommunityRanking.crowd(all, "RVC", open, done = true)
            assertEquals("看得见的加上折着的，一个不少", all.size, last.cards.size + last.folds.values.sumOf { it.count })
            assertTrue("每一颗胶囊都写在看得见的卡片上", last.folds.keys.all { key -> last.cards.any { it.key == key } })
        }
    }
}
