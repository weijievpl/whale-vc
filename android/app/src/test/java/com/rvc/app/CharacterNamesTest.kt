/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 英文角色名对中文：认得准的才认，认不准的、对不上出处的宁可不说。 */
class CharacterNamesTest {
    private fun who(name: String, vararg around: String) = CharacterNames.find(name, CharacterNames.Scope(around.toSet()))?.let { "${it.chinese}/${it.work}" }

    @Test fun theNamesPlayersAskForAreAllThere() {
        val wanted = mapOf(
            "hutao" to "胡桃/原神", "ganyu" to "甘雨/原神", "ayaka" to "神里绫华/原神", "ayato" to "神里绫人/原神", "diluc" to "迪卢克/原神", "eula" to "优菈/原神",
            "fischl" to "菲谢尔/原神", "furina" to "芙宁娜/原神", "raiden" to "雷电将军/原神", "nahida" to "纳西妲/原神", "klee" to "可莉/原神",
            "Gawr Gura" to "噶呜·古拉（鲨鲨）/Hololive 虚拟主播", "miku" to "初音未来/虚拟歌手", "Hatsune Miku" to "初音未来/虚拟歌手",
            "rem" to "雷姆/从零开始的异世界生活", "Frieren" to "芙莉莲/葬送的芙莉莲",
        )
        assertEquals(wanted, wanted.mapValues { (name, _) -> who(name) })
        assertTrue("一共 ${CharacterNames.size} 个", CharacterNames.size > 600)
    }

    /** T-194 的 300 个，表里给的每一种英文写法，看到出处时都要认得出来。一行一个：中文名、出处、几种写法。 */
    @Test fun allThreeHundredNewNamesAreRecognised() {
        val lines = javaClass.getResourceAsStream("/t194_names.tsv")!!.bufferedReader().readLines().filter { it.isNotBlank() }
        assertEquals(300, lines.size)
        val missed = lines.flatMap { line ->
            val (chinese, work, written) = line.trim().split('\t')
            written.split(',').filter { who(it, work) != "$chinese/$work" }.map { "$it → ${who(it, work)}，应该是 $chinese/$work" }
        }
        assertEquals(emptyList<String>(), missed)
        assertTrue("原来的一个没少，一共 ${CharacterNames.size} 个", CharacterNames.size >= 1_354)
    }

    /** 表里不少写法就是平常的英文名或单词，没有出处时一个都不认。 */
    @Test fun newNamesAnybodyCouldHaveNeedTheirWork() {
        for (anyone in listOf(
            "alex", "annie", "alisa", "arnold", "alfred", "al", "ami", "aki", "akira", "ken", "cell", "iso", "vi", "queen", "sun", "moon", "kris", "trunks", "cassidy", "venture", "aurora",
            "rose", "jennie", "mina", "momo", "sana", "lia", "iu", "suga", "amanda", "adrian", "lily", "jay", "ado", "airy", "the prototype", "forest keeper", "flying dutchman", "madoka",
        )) assertNull("谁都能叫 $anyone", who(anyone))
        assertEquals(listOf("安妮/英雄联盟", "肯/街头霸王", "月亮/玩具熊", "金珍妮/K-pop"), listOf(who("annie", "英雄联盟"), who("ken", "街头霸王"), who("moon", "玩具熊"), who("jennie", "K-pop")))
        assertEquals("写着「动漫/游戏」这种大类的，别的作品里的角色照认", "胡桃/原神", who("hutao", "动漫/游戏"))
        assertNull("原神的仓库里没有英雄联盟的安妮", who("annie", "原神"))
    }

    /** 真人只在英文名旁边写上中文名，标明是真人；不帮着搜。 */
    @Test fun realPeopleAreLabelledButNotLookedUp() {
        assertEquals("泰勒·斯威夫特/真人声音", who("Taylor Swift"))
        assertEquals("田柾国/K-pop", who("Jungkook"))
        for (name in listOf("泰勒·斯威夫特", "泰勒斯威夫特", "田柾国", "李知恩", "碧昂丝")) {
            assertNull(name, CharacterNames.asked[name])
            for (source in CommunitySource.entries) assertNull("$name 原样去搜", CommunityWords.phrases(name, source))
        }
        assertEquals("虚构角色照旧", listOf("dio brando", "diobrando"), CharacterNames.asked["迪奥·布兰度"])
        assertEquals("男女主角都问", listOf("stelle", "caelus"), CharacterNames.asked["开拓者"])
    }

    @Test fun oneNameReadsTheSameHoweverItIsWritten() {
        for (name in listOf("Raiden Shogun", "raiden_shogun", "RaidenShogun", "shogun raiden", "RAIDEN-SHOGUN", "new raiden shogun mix")) assertEquals(name, "雷电将军/原神", who(name))
        assertEquals("天童爱丽丝/蔚蓝档案", who("TendouAlice"))
        assertEquals("名和姓倒过来", "中野梓/轻音少女", who("AzusaNakano"))
    }

    @Test fun commonNamesNeedToBeSeenWithTheirWork() {
        for (anyone in listOf(
            "robin", "siege", "mountain", "thorns", "phantom", "gravel", "horn", "weedy", "rosa", "shining", "dusk", "dante", "faust", "vergil", "eris", "alice", "blade", "sparkle",
            "queen elizabeth", "prince of wales", "red hood", "tooth fairy", "takagi wataru", "hood", "panda", "trigger",
        )) assertNull("谁都能叫 $anyone", who(anyone))
        assertEquals("知更鸟/崩坏：星穹铁道", who("robin", "崩坏：星穹铁道"))
        assertNull("原神的仓库里没有星铁的知更鸟", who("robin", "原神"))
        assertEquals("同一个名字，看出处分人", listOf("一之濑明日奈/蔚蓝档案", "亚丝娜/刀剑神域"), listOf(who("asuna", "蔚蓝档案"), who("asuna", "刀剑神域")))
        assertNull("两部都写着，分不清是哪一个", who("asuna", "蔚蓝档案", "刀剑神域"))
        assertNull("韩国歌手的名字里也有这两个字", who("huh yunjin"))
        assertNull("只写了崩坏，两部都有的角色说不准", who("bronya", "崩坏"))
        assertEquals("琪亚娜/崩坏3", who("kiana", "崩坏"))
        assertEquals(listOf("推进之王/明日方舟", "浮士德/边狱巴士", "艾莉丝/无职转生"), listOf(who("siege", "明日方舟"), who("faust", "边狱巴士"), who("eris", "无职转生")))
        assertEquals("陈和橙都写作 chen", listOf("陈/明日方舟", "橙/东方Project"), listOf(who("chen", "明日方舟"), who("chen", "东方Project")))
        assertNull("雾岛在哪部里都有人叫", who("kirishima"))
        assertEquals("噶呜·古拉（鲨鲨）/Hololive 虚拟主播", who("gura", "虚拟主播"))
    }

    /** 生造出来的名字别处撞不上，不用看到出处。 */
    @Test fun madeUpNamesStandOnTheirOwn() {
        val sure = mapOf(
            "bailu" to "白露/崩坏：星穹铁道", "herta" to "黑塔/崩坏：星穹铁道", "huohuo" to "藿藿/崩坏：星穹铁道", "kazuha" to "枫原万叶/原神", "kokomi" to "珊瑚宫心海/原神",
            "shiroko" to "砂狼白子/蔚蓝档案", "pekora" to "兔田佩克拉/Hololive 虚拟主播", "Vertin" to "维尔汀/重返未来：1999", "eyjafjalla" to "艾雅法拉/明日方舟",
            "Hiodoshi Ao" to "火威青/Hololive 虚拟主播", "TM Opera O" to "好歌剧/赛马娘", "Vill-V" to "维尔薇/崩坏3",
        )
        assertEquals(sure, sure.mapValues { (name, _) -> who(name) })
        assertNull("K-pop 里也有一位 Kazuha，是真人", who("kazuha", *CharacterNames.works("LE SSERAFIM voices").toTypedArray()))
    }

    @Test fun famousBooksAndPeopleAreNotTakenForCharacters() {
        for (text in listOf("堂吉诃德 第一章", "十四行诗", "伊丽莎白", "俾斯麦", "冲田总司")) assertNull(text, who(text))
        assertEquals("连着写、分开写，都要看到出处", listOf(null, null, "堂吉诃德/边狱巴士", "堂吉诃德/边狱巴士"), listOf(who("donquixote"), who("don quixote"), who("donquixote", "边狱巴士"), who("don quixote", "边狱巴士")))
        assertNull("航海王里也有一家姓这个", who("Donquixote Doflamingo"))
        assertNull(who("donquixote", "航海王"))
    }

    /** T-164 P2-B：标了「容易撞名」的，换个写法、换一部作品都不能绕过去。 */
    @Test fun aNameMarkedAsCommonIsCommonHoweverItIsWritten() {
        assertTrue("查了 ${CharacterNames.doubtful.size} 个", CharacterNames.doubtful.size > 1_000)
        assertEquals(emptyList<String>(), CharacterNames.doubtful.filter { who(it) != null })
        for (name in listOf("Skadi", "skadi rvc", "Kaisa", "Kai'Sa", "KaiSa", "Don Quixote", "DonQuixote", "Quixote Don", "Tsunade", "Whitebeard", "布洛妮娅")) assertNull(name, who(name))
        assertEquals(
            listOf("斯卡蒂/明日方舟", "斯卡蒂/Fate", "卡莎/英雄联盟", "卡莎/英雄联盟", "纲手/火影忍者"),
            listOf(who("Skadi", "明日方舟"), who("skadi", "Fate"), who("Kai'Sa", "英雄联盟"), who("kaisa", "英雄联盟"), who("tsunade", "火影忍者")),
        )
    }

    @Test fun whatIsWrittenNearbyDecidesTheWork() {
        fun seen(near: Set<String>, vararg around: String) = CharacterNames.scope(near, around.toSet()).let { it.works to it.firm }
        assertEquals("近处写着的说了算", setOf("DC") to true, seen(setOf("DC"), "崩坏：星穹铁道", "明日方舟"))
        assertEquals("近处没写，仓库只提了一部", setOf("原神") to true, seen(emptySet(), "原神"))
        assertEquals("仓库提了两部，不知道是哪一部", setOf("原神", "明日方舟") to false, seen(emptySet(), "原神", "明日方舟"))
        assertEquals("大类和里面的一部，说的是同一回事", setOf("虚拟主播", "Hololive 虚拟主播") to true, seen(emptySet(), "虚拟主播", "Hololive 虚拟主播"))
        assertEquals("近处只写了大类，再看仓库说的是里面哪一部", setOf("崩坏", "崩坏：星穹铁道") to true, seen(setOf("崩坏"), "崩坏：星穹铁道", "原神"))
        val loose = CharacterNames.scope(emptySet(), setOf("崩坏：星穹铁道", "明日方舟"))
        assertNull("说不准是哪一部时，容易撞名的不认", CharacterNames.find("robin", loose))
        assertEquals("不会撞名的照认", "黑塔", CharacterNames.find("herta", loose)?.chinese)
    }

    /** 收进来的每一个，看到出处时都要认得出来：同一部作品里两个人不能抢同一个写法。 */
    @Test fun everyWritingLeadsSomewhere() {
        val lost = CharacterNames.asked.filterValues { it.isEmpty() || it.size > 2 || it.any { word -> word.isBlank() || '?' in word } }
        assertEquals(emptyMap<String, List<String>>(), lost)
        for ((name, work) in listOf("斯卡蒂" to "明日方舟", "斯卡蒂" to "Fate", "大和" to "航海王", "大和" to "碧蓝航线", "白露" to "崩坏：星穹铁道", "夜" to "电锯人")) {
            assertEquals("$name/$work", who(name, work))
        }
    }

    @Test fun chineseNamesKnowHowToBeAsked() {
        val asked = CharacterNames.asked
        assertEquals("连着写和分开写都要问", listOf("hutao", "hu tao"), asked["胡桃"])
        assertEquals("名字单写够准，就不连姓一起搜", listOf(listOf("raiden"), listOf("ayaka"), listOf("yuuka")), listOf(asked["雷电将军"], asked["神里绫华"], asked["早濑优香"]))
        assertEquals("ame 太短，搜什么都沾边", listOf("amelia"), asked["阿米莉亚·华生"])
        assertEquals("中间那一点打不打都行", asked["哈利·波特"], asked["哈利波特"])
        assertEquals("后面括号里的外号不算名字", listOf("gura"), asked["噶呜·古拉"])
        assertEquals("两部里都有的，两种都问", listOf("evelyn", "evelynn"), asked["伊芙琳"])
        assertNull("一个字的谁都会打", asked["空"])
    }

    @Test fun aSingleWordInsideALongerNameIsNotEnough() {
        assertNull(who("miku fan cover"))
        assertEquals("看到出处就够了", "初音未来/虚拟歌手", who("miku fan cover", "虚拟歌手"))
        assertNull("写着别的作品，单独一个词就不作数", who("keqing", "宝可梦"))
        assertNull("一个文件里两个人，不挑一个说", who("Keqing and Ganyu", "原神"))
        assertNull("说的是游戏，不是角色", who("MarioKart64"))
        assertNull(who("sonic cd voice", "索尼克"))
        assertEquals("索尼克/索尼克", who("sonic", "索尼克"))
    }

    @Test fun chineseNamesAreRecognisedToo() {
        assertEquals("神里绫华/原神", who("神里绫华"))
        assertEquals("胡桃/原神", who("胡桃", "原神"))
        for (anyone in listOf("女士", "天使", "爱丽丝", "小蝶", "白雪公主", "胡桃")) assertNull("$anyone 谁都能叫", who(anyone))
    }

    @Test fun worksAreFoundInsideNamesAndFolders() {
        assertEquals(setOf("原神"), CharacterNames.works("RVC2_Keqing_GenshinImpact"))
        assertEquals(setOf("崩坏：星穹铁道"), CharacterNames.works("Honkai-star-rail-jp-rvc"))
        assertEquals("只写了 honkai，看不出是哪一部", setOf("崩坏"), CharacterNames.works("honkai voices"))
        assertEquals(setOf("原神", "鸣潮"), CharacterNames.works("原神鸣潮合集"))
        assertEquals(emptySet<String>(), CharacterNames.works("persona_marvelous sonics"))
        assertEquals(listOf("ayaka"), CharacterNames.withoutWorks(listOf("genshin", "impact", "ayaka")))
        assertEquals("去完什么都不剩就不去", listOf("sonic"), CharacterNames.withoutWorks(listOf("sonic")))
        assertTrue(CharacterNames.onlyWorks(listOf("genshin", "impact")) && !CharacterNames.onlyWorks(listOf("genshin", "ayaka")))
    }

    @Test fun nonsenseIsNobody() {
        for (text in listOf("", " ", "---", "a", "0123456789", "x".repeat(5_000), "a b ".repeat(2_000), "（）")) assertNull(who(text, "原神"))
    }
}
