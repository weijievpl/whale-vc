/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-197：导入成功卡底下的搜索词：只照写着的来，认不出来就不给，搜过的、作者的名字不重复给。 */
class ImportHintsTest {
    private fun words(name: String, vararg tags: String, skip: List<String> = emptyList()) = ImportHints.words(name, tags.toList(), ImportAbout(skip = skip))

    @Test fun theWorkComesFirstThenVoiceWithStyle() {
        assertEquals(listOf("原神", "少女 古风", "少女 元气", "原神 唱歌"), words("某某", "原神", "少女", "古风", "元气"))
        assertEquals("名字认得出是谁，作品就不用另外写", listOf("原神", "原神 唱歌"), words("神里绫华"))
        assertEquals("谁都能叫的名字，写了出处才算", listOf(emptyList(), listOf("原神", "原神 唱歌")), listOf(words("胡桃"), words("胡桃", "原神")))
    }

    @Test fun withoutAVoiceOneStyleStandsAlone() {
        assertEquals(listOf("古风"), words("某某", "古风", "元气"))
        assertEquals("拼过两个，第三个单独给", listOf("少女 古风", "少女 元气", "慵懒"), words("某某", "少女", "古风", "元气", "慵懒"))
        assertEquals("男女都写着，不猜是哪个", listOf("古风"), words("某某", "女声", "男声", "古风"))
    }

    @Test fun nothingRecognisedGivesNothing() {
        assertEquals(emptyList<String>(), words("model_final_v3"))
        assertEquals("用途和语种不算风格，也不硬凑全音域", emptyList<String>(), words("某某", "全音域", "唱歌", "翻唱", "日语", "高音质"))
    }

    @Test fun realPeopleAreNeverSuggested() {
        for (name in listOf("Taylor Swift", "Jungkook")) assertEquals(name, emptyList<String>(), words(name))
    }

    @Test fun whatWasJustSearchedAndTheAuthorAreLeftOut() {
        assertEquals(listOf("少女 古风", "原神 唱歌"), words("某某", "原神", "少女", "古风", skip = listOf("原 神", "作者")))
        assertEquals("空格、大小写不同也算同一个", listOf("原神", "原神 唱歌"), words("某某", "原神", "少女", "古风", skip = listOf("少女古风")))
        assertFalse(words("原神", "原神").contains("原神"))
    }

    @Test fun theRepositoryHelpsWhenTheNameSaysNothing() {
        val about = ImportAbout(said = listOf("Hu Tao RVC", "genshin impact", "古风"), skip = emptyList())
        val got = ImportHints.words("v2_e200", emptyList(), about)
        assertTrue(got.toString(), got.first() == "原神" && "古风" in got)
        assertTrue(ImportHints.words("某某", listOf("原神", "少女", "古风", "元气", "慵懒"), about).size <= ImportHints.MOST)
    }

    /** 给出去的每一个词，点了搜索都真的搜得动：换得成对方看得懂的写法。 */
    @Test fun everySuggestionIsSomethingTheSearchUnderstands() {
        for (word in words("神里绫华") + words("某某", "少女", "古风", "元气", "慵懒")) assertTrue(word, CommunityWords.phrases(word, CommunitySource.HUGGINGFACE)!!.isNotEmpty())
    }

    /** 词表里没有的作品给英文名，搜的时候也不会被换成更宽的「虚拟主播」。 */
    @Test fun aWorkKeepsItsOwnNameWhenSearched() {
        assertEquals(listOf("hololive", "hololive 唱歌"), words("Gawr Gura"))
        assertEquals("rvc hololive", CommunityWords.phrases("hololive", CommunitySource.HUGGINGFACE)!!.first())
        assertEquals("rvc hololive sing", CommunityWords.phrases("hololive 唱歌", CommunitySource.HUGGINGFACE)!!.first())
        assertEquals("那一家搜 hololive 就已经包括后面还写着别的", "hololive", CommunityWords.phrases("hololive 唱歌", CommunitySource.VOICE_MODELS)!!.first())
        assertTrue(CommunityWords.isTitle("原神") && !CommunityWords.isTitle("Hololive 虚拟主播") && !CommunityWords.isTitle("原神 女声") && !CommunityWords.isTitle(""))
    }
}
