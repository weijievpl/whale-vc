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
    private fun who(name: String, vararg around: String) = CharacterNames.find(name, around.toSet())?.let { "${it.chinese}/${it.work}" }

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

    @Test fun oneNameReadsTheSameHoweverItIsWritten() {
        for (name in listOf("Raiden Shogun", "raiden_shogun", "RaidenShogun", "shogun raiden", "RAIDEN-SHOGUN", "new raiden shogun mix")) assertEquals(name, "雷电将军/原神", who(name))
        assertEquals("天童爱丽丝/蔚蓝档案", who("TendouAlice"))
        assertEquals("名和姓倒过来", "中野梓/轻音少女", who("AzusaNakano"))
    }

    @Test fun commonNamesNeedToBeSeenWithTheirWork() {
        assertNull("谁都能叫 robin", who("robin"))
        assertEquals("知更鸟/崩坏：星穹铁道", who("robin", "崩坏：星穹铁道"))
        assertNull("原神的仓库里没有星铁的知更鸟", who("robin", "原神"))
        assertEquals("同一个名字，看出处分人", listOf("一之濑明日奈/蔚蓝档案", "亚丝娜/刀剑神域"), listOf(who("asuna", "蔚蓝档案"), who("asuna", "刀剑神域")))
        assertNull("两部都写着，分不清是哪一个", who("asuna", "蔚蓝档案", "刀剑神域"))
        assertNull("韩国歌手的名字里也有这两个字", who("huh yunjin"))
        assertNull("只写了崩坏，两部都有的角色说不准", who("bronya", "崩坏"))
        assertEquals("琪亚娜/崩坏3", who("kiana", "崩坏"))
        assertEquals("噶呜·古拉（鲨鲨）/Hololive 虚拟主播", who("gura", "虚拟主播"))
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
    }

    @Test fun nonsenseIsNobody() {
        for (text in listOf("", " ", "---", "a", "0123456789", "x".repeat(5_000), "a b ".repeat(2_000), "（）")) assertNull(who(text, "原神"))
    }
}
