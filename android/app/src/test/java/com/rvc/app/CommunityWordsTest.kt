/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.CommunitySource.HUGGINGFACE
import com.rvc.app.CommunitySource.MODELSCOPE
import com.rvc.app.CommunitySource.VOICE_MODELS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 中英对照：中文词换成英文去问 HuggingFace，英文仓库名反过来认出中文类别。 */
class CommunityWordsTest {

    private fun card(name: String, title: String? = null, vararg tags: String) = ModelScopeCatalog.ModelCard(
        "u/$name", name, "u", null, null, null, null, tags.toList(), null, "https://huggingface.co/u/x", displayName = title, source = HUGGINGFACE,
    )

    @Test fun aChineseWordIsAskedInEnglishWhereNamesAreEnglish() {
        assertEquals(listOf("rvc genshin"), CommunityWords.phrases("原神", HUGGINGFACE))
        assertEquals("魔搭上中英文名字都有，两种写法都问", listOf("RVC 原神", "rvc genshin"), CommunityWords.phrases(" 原神 ", MODELSCOPE))
        assertEquals("自己带没带 RVC 都一样", listOf("RVC 原神", "rvc genshin"), CommunityWords.phrases("rvc 原神", MODELSCOPE))
        assertEquals("打的是哪种叫法，就按哪种叫法问魔搭", "RVC 御姐", CommunityWords.phrases("御姐", MODELSCOPE)!!.first())
        assertEquals("打英文，也问一遍中文的", listOf("RVC 原神", "rvc genshin"), CommunityWords.phrases("Genshin", MODELSCOPE))
        assertEquals("自己打的那个英文词排在最前", "rvc woman", CommunityWords.phrases("woman", HUGGINGFACE)!!.first())
    }

    @Test fun severalWordsGoTogetherAndTheTitleAlsoAlone() {
        assertEquals(listOf("rvc genshin female", "rvc genshin"), CommunityWords.phrases("原神 女声", HUGGINGFACE))
        assertEquals(listOf("RVC 原神 女声", "rvc genshin female", "rvc genshin"), CommunityWords.phrases("原神女声", MODELSCOPE))
        assertEquals("夹在里面的英文名字原样留着", listOf("rvc genshin keqing", "rvc genshin"), CommunityWords.phrases("原神 Keqing", HUGGINGFACE))
        assertEquals("最长的先认：是星穹铁道，不是别的", "rvc star rail", CommunityWords.phrases("星穹铁道", HUGGINGFACE)!!.first())
    }

    /** T-194：全音域说的是高低音都稳，不拿唱歌去凑。三家都没有谁这么写（2026-12-29 实测过），所以再把 RVC 音色都问一遍。 */
    @Test fun fullRangeIsAskedOnItsOwnNotAsSinging() {
        assertEquals(listOf("RVC 全音域", "rvc full range", "rvc wide range", "RVC"), CommunityWords.phrases("全音域", MODELSCOPE))
        assertEquals("打的是宽音域，就问宽音域", "RVC 宽音域", CommunityWords.phrases("宽音域", MODELSCOPE)!!.first())
        assertEquals(listOf("rvc full range", "rvc wide range", "RVC"), CommunityWords.phrases("全音域", HUGGINGFACE))
        assertEquals("那家小网站一次只问两句", listOf("full range", "RVC"), CommunityWords.phrases("全音域", VOICE_MODELS))
        assertEquals("还写了别的字，就把别的字单独问一遍", listOf("rvc genshin full range", "rvc genshin"), CommunityWords.phrases("原神 全音域", HUGGINGFACE))
        assertEquals(listOf("rvc full range keqing", "rvc keqing"), CommunityWords.phrases("全音域 keqing", HUGGINGFACE))
        for (source in CommunitySource.entries) for (words in listOf("全音域", "宽音域", "full range", "全音域 女声")) {
            val asked = CommunityWords.phrases(words, source)!!
            assertTrue("$words 换成了 $asked", asked.none { line -> listOf("唱歌", "演唱", "sing", "vocal", "utau", "歌姬").any { it in line } })
        }
    }

    @Test fun virtualSingersHaveTheirOwnWords() {
        assertEquals(listOf("RVC 歌姬", "RVC 唱歌", "rvc vocaloid", "rvc utau", "rvc sing"), CommunityWords.phrases("歌姬", MODELSCOPE))
        assertEquals(listOf("rvc vocaloid", "rvc utau", "rvc sing"), CommunityWords.phrases("虚拟歌姬", HUGGINGFACE))
        assertEquals(listOf("vocaloid", "utau"), CommunityWords.phrases("虚拟歌姬", VOICE_MODELS))
        assertEquals("打名字的是在找这个角色", listOf("rvc miku"), CommunityWords.phrases("初音未来", HUGGINGFACE)!!.take(1))
        assertEquals("名字里带着歌姬两个字的角色，照角色去搜", "rvc iori utahime", CommunityWords.phrases("庵歌姬", HUGGINGFACE)!!.first())
        assertTrue("点「唱歌」也问得到虚拟歌姬", CommunityTopic.SINGING.asked(HUGGINGFACE).containsAll(listOf("rvc sing", "rvc vocal", "rvc utau")))
    }

    @Test fun whatIsBeingLookedForIsReadFromTheWords() {
        val full = CommunityWords.aim("全音域")
        assertEquals(CommunityAim.Scene.FULL_RANGE, full.scene)
        assertTrue(full.weights.getValue("全音域") > 0 && full.weights.getValue("唱歌") < 0 && full.weights.getValue("虚拟歌姬") < 0)
        val song = CommunityWords.aim("唱歌")
        assertTrue("搜唱歌，歌姬和歌手都往前", song.weights.getValue("唱歌") > 0 && song.weights.getValue("虚拟歌姬") > 0 && song.scene == CommunityAim.Scene.SINGING)
        val diva = CommunityWords.aim("RVC 歌姬").weights
        assertTrue(diva.getValue("虚拟歌姬") > diva.getValue("唱歌") && diva.getValue("全音域") < 0)
        assertEquals("夹着别的字也看得出来", full, CommunityWords.aim("原神 全音域"))
        val talk = CommunityWords.aim(" 通用对话 ")
        assertEquals("找平时聊天用的，和找全音域的排法一样", full.weights to CommunityAim.Scene.TALK, talk.weights to talk.scene)
        assertEquals(CommunityAim.Scene.DIVA, CommunityWords.aim("虚拟歌姬").scene)
        for (plain in listOf("原神", "女声", "刻晴", "keqing", "隔壁老王", "", "RVC")) assertEquals(plain, CommunityAim.NONE, CommunityWords.aim(plain))
    }

    @Test fun wordsFromEverydaySpeechAreAskedTheWayAuthorsWrite() {
        for (word in "萝莉 少女 萌妹 御姐 少年 正太 大叔 温柔 甜美 翻唱 戏腔 夹子音".split(' ')) {
            val here = CommunityWords.phrases(word, MODELSCOPE)!!
            assertEquals("RVC $word", here.first())
            assertTrue("$word 还要换个常见的说法再问：$here", here.count { it.startsWith("RVC ") } > 1)
            assertTrue(word, CommunityWords.phrases(word, HUGGINGFACE)!!.isNotEmpty())
        }
        assertEquals("夹在别的词里也认得", listOf("rvc genshin girl", "rvc genshin"), CommunityWords.phrases("原神 少女", HUGGINGFACE))
    }

    /** T-165 收来的说法。英文只管拿去问，人自己打的 cold、deep 不往回认。 */
    @Test fun moreEverydayWordsAndNicknames() {
        val wanted = mapOf(
            "气泡音" to "rvc vocal fry", "病娇" to "rvc yandere", "傲娇" to "rvc tsundere", "奶音" to "rvc baby", "烟嗓" to "rvc raspy", "播音腔" to "rvc news", "电台" to "rvc radio",
            "古风" to "rvc ancient", "清唱" to "rvc acapella", "说唱" to "rvc rap", "耳语" to "rvc asmr", "台湾腔" to "rvc taiwanese", "辣妹" to "rvc gyaru", "高冷" to "rvc cold",
            "椰羊" to "rvc ganyu", "公子" to "rvc childe", "雷电影" to "rvc raiden", "水神" to "rvc furina", "岩神" to "rvc zhongli", "阿帽" to "rvc scaramouche", "大祥老师" to "rvc sakiko",
        )
        assertEquals(wanted, wanted.mapValues { (said, _) -> CommunityWords.phrases(said, HUGGINGFACE)?.first() })
        assertEquals("魔搭上先问原话，再问常见的说法", listOf("RVC 播音腔", "RVC 播音", "RVC 解说", "rvc news", "rvc announcer"), CommunityWords.phrases("播音腔", MODELSCOPE))
        assertEquals(listOf("RVC 椰羊", "RVC 甘雨", "rvc ganyu"), CommunityWords.phrases("椰羊", MODELSCOPE))
        for (typed in listOf("cold steel", "deep voice", "radio", "news anchor", "baby shark")) assertNull(typed, CommunityWords.phrases(typed, MODELSCOPE))
        assertEquals("名字里有 radio 的卡片不挂「旁白」", emptyList<String>(), CommunityWords.labels(card("Radio-Demon-RVC")))
    }

    @Test fun nicknamesFindTheCharacter() {
        val wanted = mapOf("鲨鲨" to "gura", "草神" to "nahida", "雷神" to "raiden", "帝君" to "zhongli", "芙芙" to "furina", "流萤" to "firefly", "甘雨" to "ganyu", "初音" to "miku")
        assertEquals(wanted.mapValues { "rvc ${it.value}" }, wanted.mapValues { (said, _) -> CommunityWords.phrases(said, HUGGINGFACE)!!.first() })
        assertEquals("外号、正式的名字、英文各问一遍", listOf("RVC 草神", "RVC 纳西妲", "rvc nahida"), CommunityWords.phrases("草神", MODELSCOPE))
        assertEquals("先问是谁，再问出自哪里", listOf("rvc genshin hutao", "rvc hutao", "rvc genshin"), CommunityWords.phrases("原神 胡桃", HUGGINGFACE))
        assertEquals(listOf("RVC 雷神 日语", "rvc raiden japanese", "rvc raiden"), CommunityWords.phrases("雷神日语", MODELSCOPE))
        assertEquals("和作品同名的当作品", listOf("rvc sonic"), CommunityWords.phrases("索尼克", HUGGINGFACE))
    }

    @Test fun everyCharacterCanReallyBeSearched() {
        for (name in CharacterNames.asked.keys) for (source in CommunitySource.entries) {
            val phrases = CommunityWords.phrases(name, source)!!
            assertTrue("$name $phrases", phrases.size in 1..5 && phrases.all { ModelScopeCatalog.readInput(it) is ModelScopeCatalog.Input.Words })
            if (source != MODELSCOPE) assertTrue("$name $phrases", phrases.all { line -> line.all { it.code < 128 } })
        }
    }

    @Test fun wordsItDoesNotKnowAreLeftAlone() {
        for (words in listOf("隔壁老王", "女声优", "原神 老王", "hatsune miku", "RVC", "  ", "ハチワレ", "mangle", "空")) for (source in CommunitySource.entries) {
            assertNull(words, CommunityWords.phrases(words, source))
        }
        assertEquals("原样去搜", listOf(CommunityLane(HUGGINGFACE, "原神 老王")), CommunityTopic.lanes("原神 老王", listOf(HUGGINGFACE)))
        assertEquals(listOf("rvc minecraft"), CommunityTopic.lanes("我的世界", listOf(HUGGINGFACE)).map { it.phrase })
    }

    @Test fun everyEntryCanReallyBeSearched() {
        val said = CommunityWords.TERMS.flatMap { it.zh }
        assertEquals("一个中文词只归一处", said.size, said.toSet().size)
        for (term in CommunityWords.TERMS) for (word in term.zh) for (source in CommunitySource.entries) {
            val phrases = CommunityWords.phrases(word, source)!!
            assertTrue("$word $phrases", phrases.size in 1..5 && phrases.filterNot { it == "RVC" }.all { it.startsWith("rvc ", ignoreCase = true) == (source != CommunitySource.VOICE_MODELS) && ModelScopeCatalog.readInput(it) is ModelScopeCatalog.Input.Words })
            if (source != MODELSCOPE) assertTrue("$word 换成的都是英文", phrases.all { line -> line.all { it.code < 128 } })
        }
    }

    @Test fun englishNamesGetChineseLabels() {
        fun labels(name: String, title: String? = null, vararg tags: String) = CommunityWords.labels(card(name, title, *tags))
        assertEquals(listOf("女声"), labels("RVC_US_Female_1"))
        assertEquals(listOf("蔚蓝档案"), labels("NoaBlueArchive2333333"))
        assertEquals("连着写的也拆得开", listOf("原神", "英语"), labels("EulaLawrence_EN_RVCGenshin"))
        assertEquals(listOf("鸣潮", "中文"), labels("nanpiao-rvc-v2", "鸣潮 男漂泊者 中配 RVC v2"))
        assertEquals("作者打的标签也算", listOf("动漫", "日语"), labels("tomori", null, "anime", "ja"))
    }

    @Test fun halfAWordIsNotTheWord() {
        fun labels(name: String) = CommunityWords.labels(card(name))
        assertFalse("female 里有 male", "男声" in labels("rvc-female-v2"))
        assertEquals(emptyList<String>(), labels("Mangle_rvc2"))
        assertEquals(emptyList<String>(), labels("Childish-Gambino-RVC"))
        assertEquals("说了等于没说的不当标签", emptyList<String>(), labels("rvc-game-character-music"))
        assertEquals("有 opera 的不一定是戏腔", emptyList<String>(), labels("Phantom-Of-The-Opera"))
        assertEquals("一类只写一遍；全音域和翻唱都写着的，两样都算", listOf("女声", "全音域", "唱歌"), CommunityWords.labels(card("x", "少女音 御姐音 女声 全音域翻唱")))
    }

    @Test fun fullRangeSingingAndVirtualSingersAreThreeLabels() {
        fun labels(name: String, title: String? = null, vararg tags: String) = CommunityWords.labels(card(name, title, *tags))
        assertEquals(listOf("女声", "全音域"), labels("Full-Range-Female-RVC"))
        assertEquals(listOf("全音域"), labels("x", "宽音域 RVC"))
        assertEquals("会唱歌不等于全音域", listOf("唱歌"), labels("Jeff-Singing-RVC2"))
        assertEquals(listOf("唱歌"), labels("Someone-AI-Cover-RVC"))
        for (diva in listOf("Hatsune-Miku-RVC", "Kasane-Teto-UTAU-RVC-v2", "luotianyi-rvc", "LEON_VOCALOID_RVC")) assertEquals(diva, listOf("虚拟歌姬"), labels(diva))
        assertEquals(listOf("虚拟歌姬"), labels("x", "洛天依 RVC"))
        assertEquals("两样都写着", listOf("唱歌", "虚拟歌姬"), labels("VOCALOID-Singing-RVC"))
        assertEquals("这是一个角色的名字", emptyList<String>(), labels("x", "庵歌姬 RVC"))
        assertEquals("高音质不是高音", listOf("女声"), labels("x", "高音质女声"))
        assertEquals("半个单词不算", emptyList<String>(), labels("Undercover-Cop-RVC"))
        val tags = CommunityCardText.tags(card("Hatsune-Miku-RVC")).map { it.text }
        assertTrue("$tags：已经写着出处了，不再写一遍差不多的", "虚拟歌手" in tags && "虚拟歌姬" !in tags)
    }
}
