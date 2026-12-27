/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ModelScopeCatalog.FileKind
import com.rvc.app.pthimport.VoiceNames
import kotlin.system.measureTimeMillis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 仓库里乱糟糟的文件名变成一条条音色：是谁、出自哪、什么参数、配没配好索引、在哪个文件夹。文件名照公开仓库里真有的写。 */
class RepoVoicesTest {
    private fun card(name: String, title: String? = null, vararg tags: String) =
        ModelScopeCatalog.ModelCard("u/$name", name, "u", null, null, null, null, tags.toList(), null, "https://modelscope.cn/models/u/$name", displayName = title)

    private fun file(path: String, mb: Long = 55, sound: Boolean = true): ModelHubNetwork.ModelScopeFile {
        val sha = if (sound) "a".repeat(64) else null
        return ModelHubNetwork.ModelScopeFile(ModelScopeCatalog.ModelFile(path, path.substringAfterLast('/'), mb shl 20, sha, FileKind.of(path)!!, "https://modelscope.cn/file"), sha)
    }

    private fun voices(vararg paths: String, repo: String = "voices", whole: Boolean = true) = RepoVoices.of(paths.map { file(it) }, whole, card(repo))
    private fun read(path: String, repo: String = "voices") = VoiceTitles(card(repo)).of(path).let { title -> (listOf(title.text) + title.tags.map { it.text }).joinToString(" | ") }

    // ---- 名字 ----

    @Test fun trainingNoiseBecomesTags() {
        assertEquals("神里绫华 · ayaka | 原神 | 日语 | v2 | 48k | 104ep", read("prezipped/v2/ayaka-jp 104 epochs 48k v2.zip", "rvc-genshin-impact"))
        assertEquals("驭空 · yukong | 崩坏：星穹铁道 | 日语", read("yukong-hsr-jp.pth", "Honkai-star-rail-jp-rvc"))
        assertEquals("噶呜·古拉（鲨鲨） · Gawr Gura | Hololive 虚拟主播 | 英语 | v1", read("Gawr_Gura_(Hololive_EN)_RVC_v1.zip"))
        assertEquals("芭芭拉 · barbara | 原神 | 英语 | v2 | 208ep", read("RVC_v2_Public_Models/genshin_barbara_en_e208_s2080.zip"))
        assertEquals("痞老板 · Plankton | 海绵宝宝 | v2 | 1Kep", read("Plankton_(SpongeBob)_(RVC_v2)_1K_Epochs_69K_Steps.zip"))
        assertEquals("贴在名字后面的语言", "申鹤 · Shenhe | 原神 | 日语", read("ShenheJP.zip", "RVC2_Shenhe_GenshinImpact"))
        assertEquals("两种语言都写上", "白露 · Bailu | 崩坏：星穹铁道 | 英语 | 日语", read("Bailu_EN_and_JP.zip", "hsr-voices"))
        assertEquals("网盘打包加的时间不是名字", "Boscha", read("Boscha Model-20230617T184223Z-001.zip"))
        assertEquals("名字很长也不截断在半个词上", "神里绫华 · Kamisato Ayaka | 原神 | 日语 | 300ep", read("Kamisato_Ayaka_(Genshin_Impact)_JP_300_epochs_(RVC).zip"))
    }

    @Test fun aNamelessFileBorrowsItsFolderOrRepo() {
        assertEquals("刻晴 · Keqing | 原神", read("model.pth", "Keqing"))
        assertEquals("训练存档也一样", "刻晴 · Keqing | 原神", read("weights/G_2333333.pth", "Keqing"))
        assertEquals("甘雨 | 原神", read("genshin/甘雨/model.pth", "RVC合集"))
        assertEquals("参数写在文件夹上的也算", "chiyuki4 | v2 | 40k", read("v2/kuwayama_40k/chiyuki4.pth"))
    }

    @Test fun aNameThatIsAllNoiseIsKeptAsItIs() {
        assertEquals("jp | 日语", read("jp.zip", "x"))
        assertEquals("e0674492-2071-4f3c-abe2-bedf914c8244", read("e0674492-2071-4f3c-abe2-bedf914c8244.zip"))
        for (odd in listOf("___.pth", "().zip", "v2.pth", "e100.pth", "-.pth")) assertTrue(odd, VoiceTitles(card("库")).of(odd).text.isNotBlank())
    }

    @Test fun onlyStrangersAreWorthLookingUp() {
        fun lookUp(path: String, repo: String = "voices") = VoiceTitles(card(repo)).of(path).lookUp
        assertEquals("带上出处好找", "evanescia 崩坏：星穹铁道", lookUp("evanescia-hsr-jp.pth", "Honkai-star-rail-jp-rvc"))
        assertEquals("caitlin", lookUp("caitlin_40k_ov2_e224_s3808.pth"))
        assertNull("认得的不用搜", lookUp("ayaka.pth"))
        assertNull("本来就是中文", lookUp("温柔学姐.pth"))
        assertNull("一串编号搜不出什么", lookUp("e0674492-2071-4f3c-abe2-bedf914c8244.zip"))
        assertEquals("https://cn.bing.com/search?q=evanescia%20%E5%8E%9F%E7%A5%9E", RepoLinks.searchFor("evanescia 原神"))
        assertEquals("名字里的怪符号混不进地址", "https://cn.bing.com/search?q=a%26b%3Dc%23d", RepoLinks.searchFor("a&b=c#d"))
    }

    @Test fun aRepoOfOneCharacterSaysSoInItsTitle() {
        fun title(name: String, title: String? = null) = VoiceTitles(card(name, title)).ofRepo()
        assertEquals("刻晴 · Keqing", title("RVC2_Keqing_GenshinImpact").text)
        assertEquals(listOf("原神"), title("RVC2_Keqing_GenshinImpact").tags.map { it.text })
        assertEquals("合集原样写", VoiceTitle("rvc-genshin-impact"), title("rvc-genshin-impact"))
        assertEquals("有中文名的不改", VoiceTitle("刻晴声库"), title("Keqing", "刻晴声库"))
        val tags = CommunityCardText.tags(card("RVC2_Keqing_GenshinImpact")).map { it.text }
        assertEquals("出处只写一遍", 1, tags.count { "原神" in it })
    }

    // ---- 合成一条 ----

    @Test fun aModelAndItsIndexAreOneEntry() {
        val got = voices("Keqing_e500_s13000.pth", "Keqing.index", "Ganyu.pth", "added_IVF1194_Flat_nprobe_8_Ganyu_v2.index", "pack.zip")
        assertEquals(listOf("Keqing_e500_s13000.pth" to "Keqing.index", "Ganyu.pth" to "added_IVF1194_Flat_nprobe_8_Ganyu_v2.index", "pack.zip" to null), got.all.map { it.key to it.index?.metadata?.path })
        assertEquals("索引一起算大小", listOf("110 MB · 含索引", "110 MB · 含索引", "55 MB · 压缩包"), got.all.map { it.size() })
        assertEquals("手动去掉了索引", "55 MB", got.all.first().size(index = null))
    }

    @Test fun pairingNeverGuesses() {
        assertNull("只有一个索引，但它是 Y 的", voices("X.pth", "Y.pth", "Y.index").all.first().index)
        assertNull("列表不全，一对一也不能信", voices("A.pth", "added_IVF9.index", whole = false).all.single().index)
        assertNull("不在一个文件夹里", voices("models/weights/Nahida.pth", "models/logs/Nahida/added_IVF9.index").all.single().index)
        val unsound = RepoVoices.of(listOf(file("a.pth"), file("a.index", sound = false)), true, card("x"))
        assertNull("下不了的索引配上了，反而连音色都装不成", unsound.all.single().index)
        assertTrue("手动也选不到它", unsound.indexes.isEmpty())
    }

    @Test fun handPickedIndexesStartWithTheLikeliest() {
        val got = voices("models/weights/Nahida.pth", "models/logs/Venti/added_IVF9.index", "models/logs/Nahida/added_IVF7.index", "models/weights/other.index", "models/weights/Klee.pth")
        assertEquals(listOf("models/logs/Nahida/added_IVF7.index", "models/weights/other.index", "models/logs/Venti/added_IVF9.index"), got.indexesFor(got.all.first()).map { it.metadata.path })
        assertEquals(emptyList<Int>(), VoiceNames.ranked("a.pth", emptyList()))
    }

    @Test fun sameTitlesStayApartByTheirPaths() {
        val got = voices("a/model.pth", "b/model.pth", "a/Keqing.zip", "Keqing.zip", "Keqing_v2.zip")
        assertEquals(5, got.all.map { it.key }.toSet().size)
        assertEquals("训练存档用不了，排到最后", listOf("Keqing.pth", "logs/G_100.pth"), voices("logs/G_100.pth", "Keqing.pth").all.map { it.key })
    }

    // ---- 文件夹和搜索 ----

    @Test fun bigReposAreSplitByTheirTopFolders() {
        val paths = listOf("genshin", "hsr", "jp").flatMap { folder -> (1..3).map { "all/$folder/v$it/voice$it.pth" } } + "all/readme/one.pth" + "all/top.pth"
        val got = voices(*paths.toTypedArray())
        assertEquals("大家都在 all 里面，往里一层再分；只有一个的归到其他", listOf("原神" to 3, "崩坏：星穹铁道" to 3, "日语" to 3, "其他" to 2), got.folders.map { it.label to it.count })
        assertEquals(paths.size, got.folders.sumOf { got.shown(it, "").size })
        assertEquals(listOf("all/readme/one.pth", "all/top.pth"), got.shown(got.folders.last(), "").map { it.key })
        assertEquals("几条一眼看完的不分", emptyList<RepoFolder>(), voices("a/1.pth", "a/2.pth", "b/3.pth", "b/4.pth").folders)
        assertEquals("都在一个文件夹里，没得分", emptyList<RepoFolder>(), voices(*(1..20).map { "a/$it.pth" }.toTypedArray()).folders)
    }

    @Test fun searchReadsChineseNamesTagsAndPaths() {
        val got = voices("v2/ayaka-jp.zip", "v2/ganyu-cn.zip", "v1/ayaka-en.zip", repo = "rvc-genshin-impact")
        fun found(text: String) = got.shown(null, text).map { it.key }
        assertEquals("打中文找得到英文的", listOf("v2/ayaka-jp.zip", "v1/ayaka-en.zip"), found("神里"))
        assertEquals("几个词都要有", listOf("v2/ayaka-jp.zip"), found(" 绫华  日语 "))
        assertEquals(listOf("v2/ganyu-cn.zip"), found("GANYU"))
        assertEquals("原来的路径也能搜", listOf("v1/ayaka-en.zip"), found("v1/"))
        assertEquals(3, found("  ").size)
        assertEquals(emptyList<String>(), found("没有这个"))
    }

    /** 六千个文件的仓库真有。两两去比名字的写法在这里要跑几分钟。 */
    @Test fun thousandsOfFilesAreSortedInOneGo() {
        val paths = (1..3_000).flatMap { listOf("pack${it % 40}/Voice${it}_e${100 + it % 400}_s2000.pth", "pack${it % 40}/added_IVF${it}_Flat_nprobe_1_Voice${it}_v2.index") }
        val files = paths.map { file(it) }
        lateinit var got: RepoVoices
        val spent = measureTimeMillis { got = RepoVoices.of(files, true, card("big")) }
        assertEquals(3_000, got.all.size)
        assertTrue("每个都配上了自己的索引", got.all.all { "_Voice${it.key.substringAfter("Voice").substringBefore('_')}_" in it.index!!.metadata.path })
        assertFalse("用了 $spent ms", spent > 20_000)
        assertEquals("胶囊不会多到划不完", 24, got.folders.count { it.folder != null })
        assertEquals(3_000, got.folders.sumOf { it.count })
    }
}
