/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-206：一句口语拆成条件。不要什么、少一点什么、改口、或者，都要听得懂；没认出来的留着，不连累别的。 */
class SearchIntentTest {
    private val reader = SearchReader.shared
    private fun read(text: String, edits: WishEdits = WishEdits()) = reader.read(text, edits)
    private fun labels(text: String, edits: WishEdits = WishEdits()) = read(text, edits).wishes.joinToString(" ") { it.label }
    private fun left(text: String) = read(text).left.joinToString(" ") { it.text }
    private fun top(text: String) = SearchSuggest.rows(read(text), SearchNames.shared, emptyList()).firstOrNull()

    /**
     * 大肥鱼那 50 句，一句不少。四栏：原话、它标的答案、拆出来的条件、要人点头的猜测。
     * 它标的「游戏」「连麦」「说话」在这里是同一个用途；洛天依、初音未来的「虚拟歌姬」由出处（虚拟歌手）说明，不多加一个条件。
     */
    private val spoken: List<List<String>> by lazy {
        listOf(
            "温柔一点的御姐音，适合打游戏连麦|温柔;御姐;游戏;连麦|通用对话 御姐 温柔|",
            "低沉磁性播音腔男声|低沉;磁性;播音;男声|播音 男声 低沉 磁性|",
            "种离|钟离||钟离",
            "ht|胡桃||胡桃",
            "可爱萝莉音唱歌|可爱;萝莉;唱歌|唱歌 萝莉 可爱|",
            "像雷电将君那样高冷的|雷电将军;高冷|高冷|雷电将军",
            "温柔女声聊天|温柔;女声;说话|通用对话 女声 温柔|",
            "元气少女打游戏|元气;少女;游戏|通用对话 少女 元气|",
            "高冷御姐唱歌|高冷;御姐;唱歌|唱歌 御姐 高冷|",
            "磁性大叔音|磁性;大叔|大叔 磁性|",
            "甜美萝莉音|甜美;萝莉|萝莉 甜美|",
            "少年音唱歌|少年;唱歌|唱歌 少年|",
            "播音腔新闻男声|播音;男声|播音 男声|",
            "清冷少御|高冷;少御|少御 高冷|",
            "古风戏腔女声|古风;戏腔;女声|女声 古风 戏腔|",
            "全音域女声日常说话|全音域;女声;说话|通用对话 全音域 女声|",
            "全音域男声聊天|全音域;男声;说话|通用对话 全音域 男声|",
            "唱歌高音女声|唱歌;高音;女声|唱歌 女声 高音|",
            "虚拟歌姬初音未来|虚拟歌姬;初音未来|虚拟歌姬 初音未来|",
            "洛天依唱歌|虚拟歌姬;洛天依;唱歌|唱歌 洛天依|",
            "说唱男声|说唱;男声|男声 说唱|",
            "清唱女声|清唱;女声|女声 清唱|",
            "烟嗓大叔|烟嗓;大叔|大叔 烟嗓|",
            "空灵女声|空灵;女声|女声 空灵|",
            "慵懒少女音|慵懒;少女|少女 慵懒|",
            "甜美女声游戏连麦|甜美;女声;游戏;连麦|通用对话 女声 甜美|",
            "温柔男声旁白|温柔;男声;播音|播音 男声 温柔|",
            "低音炮大叔|低沉;大叔|大叔 低沉|",
            "元气少年唱歌|元气;少年;唱歌|唱歌 少年 元气|",
            "可爱萝莉音日常|可爱;萝莉;说话|通用对话 萝莉 可爱|",
            "高冷女声播音|高冷;女声;播音|播音 女声 高冷|",
            "磁性青年男声|磁性;青年;男声|青年 男声 磁性|",
            "中文温柔御姐|中文;温柔;御姐|御姐 温柔 中文|",
            "日语元气少女|日语;元气;少女|少女 元气 日语|",
            "英语磁性男声|英语;磁性;男声|男声 磁性 英语|",
            "韩语甜美少女|韩语;甜美;少女|少女 甜美 韩语|",
            "粤语大叔|粤语;大叔|大叔 粤语|",
            "古风女声唱歌|古风;女声;唱歌|唱歌 女声 古风|",
            "戏腔男声|戏腔;男声|男声 戏腔|",
            "高音女声|高音;女声|女声 高音|",
            "海豚音女声|高音;女声|女声 高音|",
            "rap男声|说唱;男声|男声 说唱|",
            "acapella女声|清唱;女声|女声 清唱|",
            "zhongli|钟离|钟离|",
            "leidianjiangjun|雷电将军||雷电将军",
            "miku|初音未来|初音未来|",
            "gura|噶呜·古拉|噶呜·古拉|",
            "bocchi|后藤一里|后藤一里|",
            "大祥老师唱歌|丰川祥子;唱歌|唱歌 丰川祥子|",
            "ht唱歌|胡桃;唱歌|唱歌|胡桃",
        ).map { it.split('|') }
    }

    @Test fun allFiftySpokenSentencesAreUnderstood() {
        assertEquals(50, spoken.map { it[0] }.distinct().size)
        for ((said, _, wanted, guess) in spoken) {
            val read = read(said)
            assertEquals(said, wanted, read.wishes.joinToString(" ") { it.label })
            assertTrue(said, read.clash.isEmpty() && read.over.isEmpty() && !read.real)
            val top = top(said)
            assertEquals("$said：猜的只提示，不算进条件", guess, top?.title.takeIf { top?.why != null }.orEmpty())
            if (guess.isEmpty()) assertEquals("$said：每个字都有着落", "", left(said))
        }
    }

    @Test fun nothingTheFiftyAnswersAskForIsMissing() {
        val same = mapOf("游戏" to SearchWords.TALK, "连麦" to SearchWords.TALK, "说话" to SearchWords.TALK)
        for ((said, answers, _, guess) in spoken) {
            val got = read(said).wishes.flatMap { wish -> listOf(wish.value) + if ("虚拟歌手" in wish.works) listOf(SearchWords.DIVA) else emptyList() } + guess
            for (answer in answers.split(';')) assertTrue("$said 少了 $answer", (same[answer] ?: answer) in got)
        }
    }

    @Test fun everyWishKnowsWhichWordsItCameFrom() {
        for ((said) in spoken) for (wish in read(said).wishes) {
            assertEquals(said, wish.said, said.substring(wish.from, wish.to).lowercase())
            assertEquals("一字不差的才算原话", SearchWords.key(wish.said) == SearchWords.key(wish.value), wish.proof == Proof.SAID)
        }
        val wide = read("🎤ＨＵ　ＴＡＯ唱歌")
        assertEquals("全角和表情也对得回原文", listOf("唱歌", "ＨＵ　ＴＡＯ"), wide.wishes.map { wide.text.substring(it.from, it.to) })
    }

    @Test fun theSentenceInTheSpec() {
        val read = read("温柔一点的御姐音，打游戏连麦用")
        assertEquals("通用对话 御姐 温柔", read.wishes.joinToString(" ") { it.label })
        assertEquals("女声是猜的，不当成人说的", SearchWords.FEMALE, read.guessedGender)
        val yujie = read.wishes.single { it.field == WishField.VOICE }
        val without = read(read.text, WishEdits().without(yujie))
        assertEquals("通用对话 温柔", without.wishes.joinToString(" ") { it.label })
        assertNull("御姐去掉了，猜的女声也跟着没了", without.guessedGender)
        val said = read("御姐女声")
        assertEquals("自己说的女声还在", "女声", labels("御姐女声", WishEdits().without(said.wishes.first())))
    }

    @Test fun notAndLessAreDifferent() {
        assertEquals("不要甜美 温柔", labels("不要甜美，要温柔"))
        assertEquals("少一点甜美", labels("别太甜"))
        assertEquals("少一点甜美", labels("不要太甜"))
        val read = read("不是唱歌，平时聊天，别太甜")
        assertEquals("不要唱歌 通用对话 少一点甜美", read.wishes.joinToString(" ") { it.label })
        assertEquals("排除的不算要", listOf(SearchWords.TALK), read.wanted(WishField.SCENE))
        assertEquals("不要甜美 不要可爱 低沉", labels("不要甜美和可爱，要低沉的"))
        assertEquals("萝莉 少一点甜美", labels("萝莉音但是不要太甜"))
        assertEquals("逗号后面不归它管", "唱歌 不要机器人", labels("不要机器人，唱歌"))
    }

    @Test fun aNotOnlyReachesTheNextThing() {
        assertEquals("「有没有」不是「没有」", "通用对话 唱歌 少女 可爱", labels("有没有适合直播唱歌的可爱少女音"))
        assertEquals("不要的是没认出来的那个，御姐还是要的", "御姐", labels("没有口音的御姐"))
        assertEquals("大叔", labels("不要太油腻的大叔"))
        assertEquals("女娲、别墅里的单个字不算", "", labels("女娲") + labels("别墅"))
    }

    @Test fun changingOnesMindOrAndMaybe() {
        assertEquals("御姐", labels("少女，还是要御姐"))
        assertEquals("男声", labels("女声改成男声"))
        val either = read("御姐或者少女都行")
        assertEquals("御姐 少女", either.wishes.joinToString(" ") { it.label })
        assertTrue("同一组", either.wishes.map { it.either }.distinct().single() != null && either.clash.isEmpty())
        val diva = read("全音域，歌姬也可以")
        assertEquals(listOf(SearchWords.FULL_RANGE) to emptyList<String>(), diva.wanted(WishField.RANGE) to diva.wanted(WishField.SCENE))
        assertEquals("歌姬是可有可无，不是要唱歌", "虚拟歌姬 也行", diva.wishes.single { it.field == WishField.SCENE }.label)
    }

    @Test fun twoThatCannotBothBeTrueWaitForAnAnswer() {
        val read = read("御姐 少年 温柔")
        assertEquals(mapOf(WishField.VOICE to listOf("御姐", "少年")), read.clash)
        assertEquals("定下来之前两个都不算，别的照算", "温柔", read.wishes.joinToString(" ") { it.label })
        assertNull(read.guessedGender)
        val settled = read(read.text, WishEdits().settling(WishField.VOICE, "少年", read.heard))
        assertTrue(settled.clash.isEmpty())
        assertEquals("少年 温柔", settled.wishes.joinToString(" ") { it.label })
        assertEquals("播音腔的大叔不矛盾", emptyMap<WishField, List<String>>(), read("大叔音，讲故事用").clash)
    }

    @Test fun peopleAndTheirWorks() {
        assertEquals("唱歌 胡桃 原神", labels("原神的胡桃唱歌"))
        assertEquals("名字里带歌姬的是角色，不是用途", "庵歌姬", labels("庵歌姬"))
        assertEquals("作品名不变成打游戏", "崩坏：星穹铁道", labels("星铁"))
        assertEquals("平常的词，提到作品才当角色", "" to "女士 原神", labels("找一位女士的声音") to labels("原神 女士"))
        val both = read("露西").wishes.single()
        assertEquals("两部作品里都有", setOf("绝区零", "重返未来：1999"), both.works)
        assertEquals(setOf("绝区零"), read("绝区零 露西").wishes.first().works)
        assertEquals("点过是哪一部的", setOf("重返未来：1999"), read("露西", WishEdits(from = mapOf("露西" to "重返未来：1999"))).wishes.single().works)
    }

    @Test fun unknownWordsDoNotSpoilTheRest() {
        val read = read("油腻温柔 foo-bar")
        assertEquals("温柔", read.wishes.single().value)
        assertEquals("中文的只留着，英文的点搜索时会带上", listOf("油腻" to false, "foo-bar" to true), read.left.map { it.text to it.latin })
        assertTrue(read("没人认得的几个字").plain)
    }

    @Test fun removedOnesStayRemovedUntilTheirWordsChange() {
        val first = read("温柔的御姐")
        val edits = WishEdits().without(first.wishes.single { it.value == "御姐" })
        assertEquals("温柔", labels("温柔的御姐", edits))
        assertEquals("后面接着打，也不冒出来", "唱歌 温柔", labels("温柔的御姐唱歌", edits.kept(read("温柔的御姐唱歌").heard)))
        val gone = edits.kept(read("温柔的").heard)
        assertTrue("那几个字删了，记录也作废", gone.dropped.isEmpty())
        assertEquals("重新打的，算新的", "御姐 温柔", labels("温柔的御姐", gone))
        assertEquals("换个说法也算新的", "御姐 温柔", labels("温柔的姐姐", edits.kept(read("温柔的姐姐").heard)))
    }

    @Test fun pickedByHandWins() {
        val now = read("温柔的御姐")
        val young = WishEdits().toggled(WishField.VOICE, "少女", now)
        assertEquals("少女 温柔", labels("温柔的御姐", young))
        val off = young.toggled(WishField.VOICE, "少女", read("温柔的御姐", young))
        assertEquals("去掉自己挑的，换下来的那个也不再冒出来", "温柔", labels("温柔的御姐", off))
        val more = WishEdits().toggled(WishField.STYLE, "甜美", now)
        assertEquals("风格可以几个", "御姐 温柔 甜美", labels("温柔的御姐", more))
        assertEquals("一个字没打也能挑", "女声", labels("", WishEdits().toggled(WishField.GENDER, SearchWords.FEMALE, read(""))))
        assertEquals("再点一下原话里的，就是去掉", "御姐", labels("温柔的御姐", WishEdits().toggled(WishField.STYLE, "温柔", now)))
    }

    @Test fun tooMuchIsSaidNotCrammed() {
        val read = read("温柔 甜美 可爱 元气 高冷 慵懒 唱歌")
        assertEquals("唱歌 温柔 甜美 可爱 元气", read.wishes.joinToString(" ") { it.label })
        assertEquals(listOf("高冷", "慵懒"), read.over)
        val long = read("温".repeat(97))
        assertTrue(long.tooLong && long.wishes.isEmpty())
        assertFalse(read("温".repeat(96)).tooLong)
    }

    /** 重写成认得的词再读一遍，还是那些条件：历史里记的就是它。 */
    @Test fun rewrittenWordsReadTheSame() {
        val more = listOf("不是唱歌，平时聊天，别太甜", "全音域，歌姬也可以", "御姐或者少女都行", "绝区零 露西", "胡桃或者甘雨", "不要甜美和可爱，要低沉的")
        for (said in spoken.map { it[0] } + more) {
            val words = read(said).words
            assertEquals(said, words, read(words).words)
            assertEquals(said, labels(said), labels(words))
        }
    }

    /** 乱打一通也不能崩，位置也不能越界。 */
    @Test fun anythingCanBeTyped() {
        val pieces = SearchWords.ALL.flatMap { it.chinese.take(2) + it.english.take(1) } + SearchWords.NOT + SearchWords.LESS + SearchWords.OR + SearchWords.INSTEAD + SearchWords.ALSO_FINE +
            listOf("，", " ", "·", "🎤", "\uD83C", "Ａ", "ﬁ", "İ", "ß", "①", "\n", "'", "hu", "tao", "ht", "女娲", "阿", "2b", "、", "…")
        val random = java.util.Random(206)
        repeat(4_000) {
            val text = (0..random.nextInt(9)).joinToString("") { pieces[random.nextInt(pieces.size)] }
            val read = read(text)
            for (wish in read.heard) assertTrue(text, wish.from in 0..wish.to && wish.to <= text.length)
            for (left in read.left) assertEquals(text, left.text, text.substring(left.from, left.to))
            SearchSuggest.rows(read, SearchNames.shared, emptyList()).forEach { assertTrue(text, it.mark == null || it.mark!!.last < it.title.length) }
        }
    }
}
