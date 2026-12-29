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

    /** T-159 P2-2：分类、维护说明不是名字。model.pth 和训练存档往外借名时，和别的文件过同一道筛子。 */
    @Test fun aNamelessFileNeverTakesACategoryForItsName() {
        for (folder in listOf("绝区零", "中文", "新版", "新版合集", "女角色合集", "多角色", "三人合集", "原神女角色", "genshin", "JP", "Female Voices")) for (file in listOf("model.pth", "G_4567.pth")) {
            val title = VoiceTitles(card("mix")).of("$folder/$file").text
            assertEquals("$folder/$file 写仓库和原来的文件名", "mix · ${file.removeSuffix(".pth")}", title)
        }
        assertEquals("出处还是写在标签上", "mix · model | 绝区零", read("绝区零/model.pth", "mix"))
        assertEquals("分类外面还有名字，接着往外找", "苏曦 | 中文", read("苏曦/中文/model.pth", "mix"))
        for (file in listOf("model.pth", "G_4567.pth")) assertEquals("写着名字的照常借", "苏曦", VoiceTitles(card("mix")).of("苏曦/$file").text)
        assertEquals("仓库就是一个人的，不用带上文件名", "刻晴 · Keqing | 原神 | 日语", read("JP/model.pth", "Keqing"))
        assertEquals("训练工具起的文件夹名不算分类", "mix", read("weights/v2/model.pth", "mix").substringBefore(" |"))
    }

    @Test fun whatIsLeftAfterTheTailIsCheckedAgain() {
        fun named(path: String) = VoiceTitles(card("voices")).of(path).text
        for (folder in listOf("新版合集", "旧版角色", "多角色", "双人合集", "全部音色", "第二批模型", "最新版声音")) assertEquals(folder, "suxi", named("$folder/suxi_40k.pth"))
        assertEquals("名字后面跟着这些的，还是名字", "苏曦 · suxi", named("苏曦合集/suxi_40k.pth"))
        assertEquals("数字也能是名字", "七七 · qiqi", named("七七/qiqi.pth").substringBefore(" |"))
    }

    /** ling 和 linghua 只是开头一样。 */
    @Test fun sharingTheFirstLettersIsNotBeingTheSamePerson() {
        fun titles(vararg paths: String) = voices(*paths).all.map { it.title.text }
        assertEquals(listOf("ling", "linghua"), titles("小明/ling.pth", "小明/linghua.pth"))
        assertEquals("只有编号，看不出是不是同一个人", listOf("小明 · 1", "小明 · 11"), titles("小明/1.pth", "小明/11.pth"))
        assertEquals("情绪、编号、第几版、语言，说的还是同一个人", List(5) { "苏茜" }, titles("苏茜/suxi_e100.pth", "苏茜/suxi_sad.pth", "苏茜/suxi2.pth", "苏茜/suxiV3.pth", "苏茜/suxi_jp.pth").map { it.substringBefore(" ·") })
        assertEquals(listOf("云堇", "云堇开心", "云堇 新版"), titles("a/云堇.pth", "a/云堇开心.pth", "a/云堇_新版.pth"))
        assertTrue(VoiceTitles.samePerson(listOf("a/云堇.pth", "a/云堇开心.pth", "a/云堇_新版.pth")))
        assertFalse(VoiceTitles.samePerson(listOf("a/voice1.pth", "a/voice12.pth")))
    }

    /** 作者把版本号直接贴在名字后面。照 HuggingFace 上真有的写。 */
    @Test fun aVersionStuckToTheNameComesOff() {
        assertEquals("堂吉诃德 · donquixote | 边狱巴士 | 第3版 | 900ep", read("donquixotev3_e900_s17100.pth", "limbus-company-voices"))
        assertEquals("看不到出处的，不当成游戏里的那一位", "donquixote | 第3版 | 900ep", read("donquixotev3_e900_s17100.pth"))
        assertEquals("Gura Talk | v2", read("GuraTalkV2.zip"))
        assertEquals("看得到出处就认得出是谁", "噶呜·古拉（鲨鲨） · Gura Talk | Hololive 虚拟主播 | v2", read("GuraTalkV2.zip", "hololive-voices"))
        assertEquals("枫原万叶 · Kazuha | 原神 | 英语 | 日语", read("Kazuha_EN_and_JP.zip"))
        assertEquals("刻晴 · Keqing | 原神 | v2 | 300ep", read("Keqing-RVC2_e300.pth"))
        assertEquals("钟离 · Zhongli | 原神 | v2 | 750ep", read("Zhongli-RVC-V2_e750.pth"))
        assertEquals("作者的第几版和 RVC 第几代是两回事", "Miro Zbirka | v2 | 第3版 | 630ep", read("MiroZbirka_v3_630Epochs_RVC_v2.zip"))
        assertEquals(listOf("Eric Cartman | 第1.1版", "Miku | v2 | 第1版"), listOf(read("EricCartmanV1.1_RVC.zip"), read("Miku_v1_RVC_v2.zip")).map { it.removePrefix("初音未来 · ").replace(" | 虚拟歌手", "") })
        assertEquals("三个字母以内的不拆，拆了就不剩什么了", "tv2", read("tv2.pth"))
        val got = voices("a/GuraTalkV2.pth", "a/added_IVF1_Flat_nprobe_1_GuraTalkV2_v1.index").all.single()
        assertEquals("索引说得更清楚，听索引的", listOf("v1", "第2版"), got.title.tags.map { it.text })
    }

    @Test fun aNameThatIsAllNoiseIsKeptAsItIs() {
        assertEquals("jp | 日语", read("jp.zip", "x"))
        for (odd in listOf("___.pth", "().zip", "v2.pth", "e100.pth", "-.pth")) assertTrue(odd, VoiceTitles(card("库")).of(odd).text.isNotBlank())
    }

    // ---- T-164 P2-B：近处写着的出处说了算 ----

    private fun mixed(path: String, vararg tags: String) = VoiceTitles(card("mix", null, *tags)).of(path).let { title -> (listOf(title.text) + title.tags.map { it.text }).joinToString(" | ") }

    @Test fun theFolderBeatsWhatTheRepoIsTaggedWith() {
        assertEquals("DC 文件夹里的罗宾，不是星铁的知更鸟", "Robin | DC", mixed("DC Comics/Robin.zip", "hsr", "arknights"))
        assertEquals("文件夹写着星铁，那就是", "知更鸟 · Robin | 崩坏：星穹铁道", mixed("hsr/Robin.zip", "arknights", "genshin"))
        assertEquals("路径上没写，仓库里又提了好几部，说不准", "Robin", mixed("Robin.zip", "hsr", "arknights"))
        assertEquals("仓库只说了一部，那就是它", "知更鸟 · Robin | 崩坏：星穹铁道", mixed("Robin.zip", "hsr"))
        assertEquals("名字够特别的，提了几部都认得出", "刻晴 · keqing | 原神", mixed("keqing.zip", "genshin", "arknights"))
        assertEquals("文件夹只写了崩坏，是哪一部再看仓库", "卡芙卡 · kafka | 崩坏：星穹铁道 | 200ep", mixed("honkai/kafka_e200.pth", "hsr", "genshin"))
        assertEquals("文件夹只写了虚拟主播，也一样", "噶呜·古拉（鲨鲨） · Gura | Hololive 虚拟主播", mixed("vtuber/Gura.zip", "hololive", "genshin"))
        fun title(name: String, vararg tags: String) = VoiceTitles(card(name, null, *tags)).ofRepo().text
        assertEquals(listOf("Robin_DC_Comics", "知更鸟 · Robin", "Robin-RVC"), listOf(title("Robin_DC_Comics", "hsr"), title("Robin-RVC", "hsr"), title("Robin-RVC", "hsr", "arknights")))
    }

    // ---- 一串编号、连着写的名字、下载站的印子 ----

    @Test fun aBareCodeIsCalledUnnamedAndGoesDown() {
        val code = "1976517e-2071-4f3c-abe2-bedf914c8244"
        assertEquals("未命名压缩包 · 1976517e", read("$code.zip"))
        assertEquals("重复下载时加的 (1) 也认得", "未命名压缩包 · 1976517e", read("$code (1).zip"))
        assertEquals("出处照写", "未命名音色 · 1976517e | 原神", read("genshin/$code.pth"))
        assertEquals("编号写在文件夹上、里面叫 model.pth 的，也是没有名字", "未命名音色 · 1976517e", read("$code/model.pth"))
        assertEquals("外面的文件夹写着是谁，就跟着它叫", "刻晴 · Keqing | 原神", read("Keqing/$code.zip"))
        assertEquals("编号是文件夹，名字在里面", "高海千歌 · Chika Takami | LoveLive!", read("$code/ChikaTakami.pth"))
        assertEquals("不够长的不算编号", "deadbeef", read("deadbeef.zip"))
        val got = voices("$code.zip", "logs/G_100.pth", "e0674492-2071-4f3c-abe2-bedf914c8244.zip", "Keqing.zip", "Ganyu.zip")
        assertEquals("有名字的在前，没名字的往后，用不了的最后", listOf("Keqing.zip", "Ganyu.zip", "$code.zip", "e0674492-2071-4f3c-abe2-bedf914c8244.zip", "logs/G_100.pth"), got.all.map { it.key })
        assertEquals("还是能按原来的文件名搜到", listOf("$code.zip"), got.shown(null, "1976517e").map { it.key })
        assertEquals("整个仓库就这一个，跟着仓库叫", "刻晴 · Keqing", voices("$code.zip", repo = "RVC2_Keqing_GenshinImpact").all.single().title.text)
        assertTrue("两个就分不清是哪个了", voices("$code.zip", "e0674492-2071-4f3c-abe2-bedf914c8244.zip", repo = "RVC2_Keqing_GenshinImpact").all.all { it.title.unnamed })
    }

    @Test fun namesWrittenTogetherComeApart() {
        val wanted = mapOf(
            "AkaneSonozaki.zip" to "Akane Sonozaki", "ErikaRatUmi.pth" to "Erika Rat Umi", "SingingPersianTurtle.zip" to "Singing Persian Turtle", "SuMizumiya.zip" to "Su Mizumiya",
            "McKinnon.zip" to "McKinnon", "Kohaku-Danny-McKinnon.zip" to "Kohaku Danny McKinnon", "JHDeLaCruz/JHDeLaCruz.pth" to "JHDeLaCruz", "LeBronJames.zip" to "LeBron James",
            "YoRHa_2B.zip" to "YoRHa 2B", "iPhone.zip" to "iPhone", "KiaraTalk.pth" to "Kiara Talk",
        )
        assertEquals(wanted, wanted.mapValues { (path, _) -> read(path) })
        assertEquals("习惯写成一个词的不拆", "海绵宝宝 · SpongeBob | 海绵宝宝", read("SpongeBob.zip"))
    }

    /** T-172 P1-A：开头小写的驼峰，头一段里一个大写都没有。以前一碰到就抛错，整个列表都出不来。 */
    @Test fun aSmallFirstLetterIsJustAnotherSpelling() {
        fun small(name: String) = name.replaceFirstChar { it.lowercase() }
        for (name in listOf("ErikaRatUmi", "AkaneSonozaki", "SingingPersianTurtle", "KiaraTalk", "HuTao", "KamisatoAyaka")) {
            for (place in listOf("%s.pth", "%s.zip", "%s/model.pth", "a/%s/G_100.pth", "%s_e200_s900.pth", "%s/%s.pth")) {
                fun path(name: String) = place.replace("%s", name)
                assertEquals("${path(small(name))} 和大写开头的读法一样", read(path(name)).lowercase(), read(path(small(name))).lowercase())
            }
            assertEquals("文件叫 model.pth，名字从仓库借", read("model.pth", name).lowercase(), read("model.pth", small(name)).lowercase())
        }
        assertEquals("erika Rat Umi", read("erikaRatUmi.pth"))
        assertEquals("胡桃 · hu Tao | 原神", read("huTao.pth"))
        for (name in listOf("mcKinnon", "deLaCruz", "leBronJames", "bobMcKinnon", "iPhone", "xYzAbc", "éclairRose", "爱丽丝aliceBob", "aliceBOBSmith")) {
            assertEquals("只断开，不丢字", name, VoiceTitles(card("voices")).of("$name.pth").text.replace(" ", ""))
        }
        assertEquals("姓的写法和单个字母照旧连着", listOf("bob McKinnon", "alice DeLaCruz", "iPhone"), listOf("bobMcKinnon.pth", "aliceDeLaCruz.pth", "iPhone.pth").map { read(it) })
    }

    @Test fun oneSmallFirstLetterDoesNotSpoilTheWholeList() {
        val index = "added_IVF9_Flat_nprobe_1_erikaRatUmi_v2.index"
        val got = voices("logs/G_100.pth", "erikaRatUmi.pth", index, "Keqing.zip", "akaneSonozaki/model.pth", "kiaraTalk/kiaraTalk_e100.pth", "kiaraTalk/kiaraTalk_e200.pth")
        assertEquals(
            "别的音色照常列出来，用不了的训练存档还是最后",
            listOf("erikaRatUmi.pth", "Keqing.zip", "akaneSonozaki/model.pth", "kiaraTalk/kiaraTalk_e100.pth", "kiaraTalk/kiaraTalk_e200.pth", "logs/G_100.pth"), got.all.map { it.key },
        )
        assertEquals(listOf("erika Rat Umi", "刻晴 · Keqing", "akane Sonozaki", "kiara Talk", "kiara Talk"), got.all.dropLast(1).map { it.title.text })
        assertEquals("索引照样配上", index, got.all.first().index?.metadata?.path)
        assertEquals("按拆开的名字也搜得到", listOf("erikaRatUmi.pth"), got.shown(null, "rat umi").map { it.key })
    }

    @Test fun cardsWithASmallFirstLetterReadTheSame() {
        assertEquals("胡桃 · hu Tao", VoiceTitles(card("huTao_RVC")).ofRepo().text)
        assertTrue("原神" in CommunityCardText.tags(card("huTao_RVC")).map { it.text })
        assertEquals("认不出的原样写", "erikaRatUmi", VoiceTitles(card("erikaRatUmi")).ofRepo().text)
        fun headline(title: String) = card("1").copy(name = title, source = CommunitySource.VOICE_MODELS)
        assertEquals("胡桃 · huTao (Genshin Impact) [RVC V2]", VoiceTitles(headline("huTao (Genshin Impact) [RVC V2]")).ofRepo().text)
        assertTrue("原神" in CommunityCardText.tags(headline("huTao (Genshin Impact) [RVC V2]")).map { it.text })
        assertEquals("erikaRatUmi [RVC v2 300 Epochs]", VoiceTitles(headline("erikaRatUmi [RVC v2 300 Epochs]")).ofRepo().text)
    }

    @Test fun theDownloadSitesStampIsNotAName() {
        assertEquals("Alice | 200ep", read("Alice_weights.gg_e200.pth"))
        assertEquals("日向宁次 · Neji Hyuga | 火影忍者", read("Neji Hyuga - www.weights.gg.zip"))
        assertEquals("Wally Kikoriki", read("Wally (Kikoriki) - Weights Model.zip"))
        assertEquals("打包工具加在文件夹后面的编号也不算", "moist critical moistcritical", read("moist-critical-moistcritical-zip-6f1484f7/model.pth", "aivoices"))
    }

    /** T-166 从公开仓库里抄来的真文件名，挑了各种写法各几个。仓库名、路径都是原样。 */
    @Test fun realFileNamesReadWell() {
        val wanted = listOf(
            Triple("RVC_Model_Collection", "48k（新版）/原神/中文/玛薇卡/玛薇卡.pth", "玛薇卡 | 原神 | 中文 | 48k"),
            Triple("RVC_Model_Collection", "40k（旧版）/崩坏：星穹铁道（已更新2.4）/波提欧/botiou.pth", "波提欧 · botiou | 崩坏：星穹铁道 | 40k"),
            Triple("RVC_Model_Collection", "40k（旧版）/绝区零（已更新1.0）/猫又/maoyou.pth", "猫又 · maoyou | 绝区零 | 40k"),
            Triple("keqing-RVC2_e300", "model.pth", "刻晴 · keqing | 原神 | v2 | 300ep"),
            Triple("Yunyun_spanish_latino", "model.pth", "Yunyun spanish latino"),
            Triple("rvc-models-batch3-4", "hanni_nwjns_e650_s11050/hanni_nwjns_e650_s11050.pth", "hanni nwjns | 650ep"),
            Triple("rvc-models-batch3-2", "Jaiden_Animations__RVC_v2_-_280_Epochs_/jaidenanimations_e286.pth", "jaidenanimations | v2 | 286ep"),
            Triple("rvc-models-batch3-2", "FubukiRVCv2_e580_s5220/FubukiRVCv2_e580_s5220.pth", "Fubuki | v2 | 580ep"),
            Triple("aivoices-rvc-1", "lund-titan-lund-titan-zip-88903e6b/Lund_420e_12180s.pth", "Lund | 420ep"),
            Triple("aivoices-rvc-1", "moist-critical-moistcritical-zip-6f1484f7/MoistCritical_e360_s6840.pth", "Moist Critical | 360ep"),
            Triple("rvc-skm1-female-1", "0060/微澜.pth", "微澜"),
            Triple("VTuber-RVC", "Takanashi Kiara/KiaraTalk.pth", "小鸟游琪亚拉 · Kiara Talk | Hololive 虚拟主播"),
            Triple("VTuber-RVC", "Amane Kanata/kanata.pth", "天音彼方 · kanata | Hololive 虚拟主播"),
            Triple("VTuber-RVC", "RaoraV2.zip", "拉奥拉 · Raora | Hololive 虚拟主播 | v2"),
            Triple("Anime-RVC", "Nemu Tsukishiro (Sentimental Death Loop).zip", "Nemu Tsukishiro Sentimental Death Loop"),
            Triple("Anime-RVC", "Bailu_EN_and_JP.zip", "白露 · Bailu | 崩坏：星穹铁道 | 英语 | 日语"),
            Triple("RVC2_Yoimiya_GenshinImpact", "YoimiyaJP.pth", "宵宫 · Yoimiya | 原神 | 日语"),
            Triple("RVC2_Amber_GenshinImpact", "AmberJP.pth", "安柏 · Amber | 原神 | 日语"),
            Triple("RVC2_Hermio_Azurlane", "Hermio.zip", "Hermio"),
            Triple("Ranma-RVC-Models", "Kasumi-Tendo-Singing-Japanese.zip", "Kasumi Tendo Singing | 日语"),
            Triple("One-Piece-RVC-Models", "Monkey-D-Luffy-4Kids-Dub.zip", "路飞 · Monkey D Luffy 4Kids Dub | 航海王"),
            Triple("Mega-Man-Powered-Up-RVC-Models", "Dr-Wily.zip", "Dr Wily"),
            Triple("a2a", "Tomoyo-Daidouji-Singing-JapaneseV2.zip", "Tomoyo Daidouji Singing | 日语 | v2"),
            Triple("adG", "Cipher_RVC_v2_200epochs.zip", "Cipher | v2 | 200ep"),
            Triple("9Gx", "MinatoAqua.zip", "凑阿库娅 · Minato Aqua | Hololive 虚拟主播"),
            Triple("1mgcgV9KswS", "lumine-eng.zip", "荧 · lumine | 原神 | 英语"),
            Triple("1md8fNbem3U", "Albedo.zip", "Albedo"),
            Triple("9bB", "Female Whisper TTS Voice model.zip", "Female Whisper TTS Voice"),
        )
        assertEquals(wanted, wanted.map { (repo, path, _) -> Triple(repo, path, read(path, repo)) })
    }

    // ---- 运行环境 ----

    @Test fun toolsPackedWithTheVoicesAreLeftOut() {
        val got = voices("ai_runtime_cuda.zip", "models/onnx_output/ai_runtime_ollama.zip", "assets (rvc_lightwight).zip", "Alice.zip", "Alice.pth", "pretrained_v2.zip")
        assertEquals(listOf("Alice.zip", "Alice.pth"), got.all.map { it.key })
        assertEquals("少了几个说得出来", 4, got.runtimes)
    }

    /** 文件名是拼音，作者把中文名写在文件夹上。路径照 aihobbyist/RVC_Model_Collection 里真有的写。 */
    @Test fun aPinyinFileTakesTheChineseNameOfItsOwnFolder() {
        val zzz = "40k（旧版）/绝区零（已更新1.0）"
        assertEquals("苏茜 · suxi | 绝区零 | 40k", read("$zzz/苏茜/suxi.pth"))
        assertEquals("莎拉 · shala | 绝区零 | 40k", read("$zzz/莎拉/shala.pth"))
        assertEquals("莱卡恩 · laikaen | 绝区零 | 40k", read("$zzz/莱卡恩/laikaen.pth"))
        assertEquals("别的作品里也有个 ling，不能认成它", "铃 · ling | 绝区零 | 40k", read("$zzz/铃/ling.pth"))
        assertEquals("11号 · 11hao | 绝区零 | 40k", read("$zzz/「11号」/11hao.pth"))
        assertEquals("开拓者 女 · kaituozhe woman | 崩坏：星穹铁道 | 40k", read("40k（旧版）/崩坏：星穹铁道（已更新2.4）/开拓者(女)/kaituozhe(woman).pth"))
        assertEquals("压缩包也一样，半角括号也一样", "云堇 · yunjin | 原神 | 中文 | 48k", read("48k (新版)/原神/中文/云堇/yunjin.zip"))
        assertEquals("「模型」两个字不是名字", "苏茜 · suxi", read("苏茜的模型/suxi.pth"))
        assertEquals("对得上出处的，还是用全名", "神里绫华 · ayaka | 原神", read("genshin/绫华/ayaka.pth"))
        assertEquals("文件名本来就是中文", "云堇 | 原神 | 日语 | 48k", read("48k（新版）/原神/日语/云堇/云堇.pth"))
    }

    @Test fun aFolderThatNamesNobodyIsNotBorrowed() {
        for (folder in listOf("绝区零（已更新1.0）", "原神女角色", "40k（旧版）", "中文", "其他", "女声", "游戏角色合集", "推理模型", "第二批", "开心", "新建文件夹", "崩坏：星穹铁道（已更新2.4）", "蜡笔小新")) {
            assertEquals(folder, "suxi", VoiceTitles(card("voices")).of("$folder/suxi.pth").text)
        }
        assertEquals("一句话不是名字", "suxi", VoiceTitles(card("voices")).of("下载之前请先看一下这里的说明/suxi.pth").text)
        assertEquals("只看最里面那一层", "suxi", VoiceTitles(card("voices")).of("苏茜/weights/suxi.pth").text)
        assertEquals("和作品同名的角色还是角色", "海绵宝宝 · baobao", VoiceTitles(card("voices")).of("海绵宝宝/baobao.pth").text)
    }

    @Test fun aSharedFolderIsNobodysName() {
        val got = voices("小明/suxi.pth", "小明/shala.pth", "苏茜/suxi_e100.pth", "苏茜/suxi_e200_s900.pth", "苏茜/suxi_happy.pth")
        assertEquals(
            "几个人放在一起，文件夹上写的多半是作者；同一个人的几个轮次、几种情绪才算",
            listOf("suxi", "shala", "苏茜 · suxi", "苏茜 · suxi", "苏茜 · suxi happy"), got.all.map { it.title.text },
        )
    }

    /** 40k 是采样率，不是第几代：这个仓库 40k 的全是 v2。 */
    @Test fun theGenerationIsOnlyWhatSomebodyWroteDown() {
        fun tags(vararg paths: String) = voices(*paths).all.first().title.tags.map { it.text }
        val suxi = "40k（旧版）/绝区零（已更新1.0）/苏茜"
        assertEquals("索引上写着 v2", listOf("绝区零", "v2", "40k"), tags("$suxi/suxi.pth", "$suxi/added_IVF124_Flat_nprobe_1_suxi_v2.index"))
        assertEquals("索引上写着 v1 就是 v1", listOf("绝区零", "v1", "48k"), tags("48k/绝区零/苏茜/suxi.pth", "48k/绝区零/苏茜/added_IVF124_Flat_nprobe_1_suxi_v1.index"))
        for (path in listOf("$suxi/suxi.pth", "40k/suxi.pth", "suxi_40k.pth", "suxi_40k_e200.zip", "suxi_rvc_1.pth", "RVC 2号/suxi.pth")) {
            assertTrue("没写的不猜：$path", tags(path).none { it == "v1" || it == "v2" })
        }
        assertEquals("没配上的索引说的不算它的", listOf("40k"), tags("40k/suxi.pth", "40k/shala.pth", "40k/added_IVF1_Flat_nprobe_1_shala_v2.index"))
        assertEquals("文件名和索引说的不一样，听文件名的", listOf("v1"), tags("a/suxi_v1.pth", "a/added_IVF1_Flat_nprobe_1_suxi_v2.index"))
        assertEquals("索引和外面的文件夹说的不一样，听索引的", listOf("v2"), tags("v1/a/suxi.pth", "v1/a/added_IVF1_Flat_nprobe_1_suxi_v2.index"))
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
        assertNull("列表不全，散放在最外面的一对一也不能信", voices("A.pth", "added_IVF9.index", whole = false).all.single().index)
        assertNull("不在一个文件夹里", voices("models/weights/Nahida.pth", "models/logs/Nahida/added_IVF9.index").all.single().index)
        val unsound = RepoVoices.of(listOf(file("a.pth"), file("a.index", sound = false)), true, card("x"))
        assertNull("下不了的索引配上了，反而连音色都装不成", unsound.all.single().index)
        assertTrue("手动也选不到它", unsound.indexes.isEmpty())
    }

    @Test fun handPickedIndexesStartWithTheLikeliest() {
        val got = voices("models/weights/Nahida.pth", "models/logs/Venti/added_IVF9.index", "models/logs/Nahida/added_IVF7.index", "models/weights/other.index", "models/weights/Klee.pth")
        assertEquals(listOf("models/weights/other.index", "models/logs/Nahida/added_IVF7.index", "models/logs/Venti/added_IVF9.index"), got.indexesFor(got.all.first()).map { it.metadata.path })
        assertEquals(emptyList<Int>(), VoiceNames.ranked("a.pth", emptyList()))
    }

    /** 老板真机上看到的顺序：40k 的七七、48k 日语的云堇，排在自己旁边那个前面。 */
    @Test fun theIndexBesideTheVoiceComesFirst() {
        val own = "48k（新版）/原神/中文/云堇"
        val paths = listOf(
            "40k（旧版）/原神（已更新5.0）/七七/added_IVF9_Flat_nprobe_1_qiqi_v2.index",
            "40k（旧版）/原神（已更新5.0）/云堇/added_IVF9_Flat_nprobe_1_yunjin_v2.index",
            "48k（新版）/原神/中文/香菱/added_IVF9_Flat_nprobe_1_default_exp_name_v2.index",
            "48k（新版）/原神/日语/云堇/added_IVF9_Flat_nprobe_1_default_exp_name_v2.index",
            "$own/added_IVF3206_Flat_nprobe_1_default_exp_name_v2.index",
        )
        val got = voices("$own/云堇.pth", *paths.toTypedArray())
        assertEquals("自己旁边的 → 别处同一个人的，近的在前 → 其余的，也是近的在前", listOf(4, 3, 1, 2, 0).map(paths::get), got.indexesFor(got.all.single()).map { it.metadata.path })
        val pinyin = voices("40k/苏茜/suxi.pth", "40k/莎拉/added_1.index", "48k/苏茜/added_2.index")
        assertEquals("文件叫 suxi，别处叫「苏茜」的也认得出", "48k/苏茜/added_2.index", pinyin.indexesFor(pinyin.all.single()).first().metadata.path)
    }

    /** 几百个索引堆在一起时，「放在一起」说明不了什么，自己的不能被埋在下面。 */
    @Test fun aCrowdedFolderDoesNotBuryTheRightIndex() {
        val crowd = (1..40).map { "weights/added_IVF${it}_Flat_nprobe_1_Someone${'a' + it % 26}${it}x_v2.index" }
        val got = voices("weights/Nahida.pth", *crowd.toTypedArray(), "logs/Nahida/added_IVF7.index", "weights/Nahida_new.index")
        assertEquals(listOf("weights/Nahida_new.index", "logs/Nahida/added_IVF7.index"), got.indexesFor(got.all.single()).take(2).map { it.metadata.path })
        assertEquals("一个都不少", 42, got.indexesFor(got.all.single()).distinct().size)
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

    /** T-194 的 20 条：`(From_作品)`、落在末尾的 From、打错的 epoch。后一半是不能误伤的。 */
    @Test fun whereItIsFromIsNotPartOfTheName() {
        val wanted = mapOf(
            "Ai Hoshino From" to "星野爱 · Ai Hoshino | 我推的孩子",
            "Ai_Hoshino_(From_Oshi_no_Ko)_(RVC_v2)_300_Epoch" to "星野爱 · Ai Hoshino | 我推的孩子 | v2 | 300ep",
            "Bandit_Heeler_(From_Bluey)_(RVC)_500_Epoch" to "Bandit Heeler | Bluey | 500ep",
            "Kita_Ikuyo_(From_Bocchi_The_Rock)_(RVC_V2)_300_Epochs" to "喜多郁代 · Kita Ikuyo | 孤独摇滚！ | v2 | 300ep",
            "Kurt_Cobain_(From_Nirvana)_(RVC_v2)_150_Epochs" to "Kurt Cobain | Nirvana | v2 | 150ep",
            "(Forever_[Forevitao]_-_RVC_V2_-_250Epoth)" to "Forever Forevitao | v2 | 250ep",
            "250Epoth" to "250Epoch | 250ep",
            "Epoth" to "Epoch",
            "epohs" to "Epochs",
            "Tord_Larsson(tord_from_eddsworld)_2004-2008" to "Tord Larsson 2004 2008 | eddsworld",
            "Ai Hoshino From The" to "星野爱 · Ai Hoshino | 我推的孩子",
            "FromSoftware_RVC_v2" to "FromSoftware | v2",
            "Fromage_Fan_RVC_v2" to "Fromage Fan | v2",
            "Epoch_500_RVC_V2" to "Epoch 500 RVC V2 | v2 | 500ep",
            "Epoc_Model" to "Epoc",
            "250_Epoch" to "250 Epoch | 250ep",
            "From_The_Depths_RVC_V2" to "From The Depths | v2",
            "A_From_B_RVC_v2" to "A From B | v2",
            "Epothilone_Model" to "Epothilone",
            "RVC_V2_250_Epochs" to "RVC V2 250 Epochs | v2 | 250ep",
            "From" to "From",
        )
        for (end in listOf(".pth", ".zip", ".pth.zip")) assertEquals(end, wanted, wanted.mapValues { (name, _) -> read(name + end) })
    }

    @Test fun aNameThatIsTheSameInChineseIsWrittenOnce() {
        assertEquals("6LACK | 真人声音 | v2", read("6LACK_RVC_v2.zip"))
        assertEquals("herobrine | 我的世界", read("minecraft/herobrine.pth"))
        assertEquals("苦力怕 · creeper | 我的世界", read("minecraft/creeper.pth"))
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
