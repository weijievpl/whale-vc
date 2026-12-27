/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.CommunitySource.HUGGINGFACE
import com.rvc.app.CommunitySource.MODELSCOPE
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

    @Test fun wordsItDoesNotKnowAreLeftAlone() {
        for (words in listOf("派蒙", "女声优", "原神 派蒙", "hatsune miku", "RVC", "  ", "ハチワレ", "mangle")) for (source in CommunitySource.entries) {
            assertNull(words, CommunityWords.phrases(words, source))
        }
        assertEquals("原样去搜", listOf(CommunityLane(HUGGINGFACE, "原神 派蒙")), CommunityTopic.lanes("原神 派蒙", listOf(HUGGINGFACE)))
        assertEquals(listOf("rvc minecraft"), CommunityTopic.lanes("我的世界", listOf(HUGGINGFACE)).map { it.phrase })
    }

    @Test fun everyEntryCanReallyBeSearched() {
        val said = CommunityWords.TERMS.flatMap { it.zh }
        assertEquals("一个中文词只归一处", said.size, said.toSet().size)
        for (term in CommunityWords.TERMS) for (word in term.zh) for (source in CommunitySource.entries) {
            val phrases = CommunityWords.phrases(word, source)!!
            assertTrue("$word $phrases", phrases.size in 1..4 && phrases.all { it.startsWith("rvc ", ignoreCase = true) && ModelScopeCatalog.readInput(it) is ModelScopeCatalog.Input.Words })
            if (source == HUGGINGFACE) assertTrue("$word 换成的都是英文", phrases.all { line -> line.all { it.code < 128 } })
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
    }
}
