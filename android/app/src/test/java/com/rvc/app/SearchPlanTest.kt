/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-206：拆出来的条件向三家各问哪一句，哪些只留在手机里，和卡片怎么排。 */
class SearchPlanTest {
    private val all = CommunitySource.entries.toList()
    private fun order(text: String, raw: Boolean = false, edits: WishEdits = WishEdits()) = SearchOrder(SearchReader.shared.read(text, edits), raw)
    private fun first(text: String, raw: Boolean = false) = order(text, raw).plan(all).first.associate { it.source to it.phrase }
    private fun wider(text: String) = order(text).plan(all).wider.associate { it.source to it.phrase }
    private fun three(modelScope: String?, huggingFace: String?, voiceModels: String?) = listOfNotNull(
        modelScope?.let { CommunitySource.MODELSCOPE to it }, huggingFace?.let { CommunitySource.HUGGINGFACE to it }, voiceModels?.let { CommunitySource.VOICE_MODELS to it },
    ).toMap()

    /** 规格书 §6 那张表。 */
    @Test fun theFourInTheSpec() {
        assertEquals(three("RVC 御姐 温柔", "rvc female soft", "female"), first("温柔一点的御姐音，打游戏连麦用"))
        assertEquals(three("RVC 女声", "rvc female", null), wider("温柔一点的御姐音，打游戏连麦用"))
        assertEquals(three("RVC 胡桃", "rvc hu tao", "hutao"), first("胡桃"))
        assertEquals(three("RVC 女声 唱歌", "rvc female singing", "singer"), first("唱歌女声"))
        assertEquals(three("RVC 虚拟歌姬", "rvc vocaloid", "vocaloid"), first("虚拟歌姬"))
    }

    @Test fun threeAtFirstFiveAtMost() {
        val sentences = listOf(
            "温柔一点的御姐音，打游戏连麦用", "胡桃", "原神", "全音域", "温柔", "唱歌", "日语 元气 少女 唱歌", "洛天依唱歌", "噶呜·古拉", "御姐或者少女", "squidward singing", "someone new",
            "不要甜美", "播音腔", "中文", "机器人", "中性 高冷", "没人认得的几个字",
        )
        for (text in sentences) {
            val plan = order(text).plan(all)
            assertEquals("$text：每家最多一句", plan.first.size, plan.first.map { it.source }.distinct().size)
            assertTrue("$text：扩大时每家再一句，VoiceModels 不补", plan.wider.map { it.source }.let { it.size == it.distinct().size && CommunitySource.VOICE_MODELS !in it })
            assertTrue("$text：扩大的和头一句不重复", plan.wider.none { it in plan.first })
            assertEquals("$text：没问的要说出来", all.toSet(), (plan.first.map { it.source } + plan.skipped).toSet())
            assertTrue(text, (plan.first + plan.wider).none { it.phrase.isBlank() || it.phrase != it.phrase.trim() })
        }
        assertEquals("只选一家，就只问一家", listOf(CommunitySource.HUGGINGFACE), order("胡桃").plan(listOf(CommunitySource.HUGGINGFACE)).first.map { it.source })
    }

    @Test fun whatIsNotWantedNeverLeavesThePhone() {
        val lanes = order("不是唱歌，平时聊天，别太甜，不要机器人，要温柔的御姐").plan(all).let { it.first + it.wider }
        for (word in listOf("唱歌", "sing", "聊天", "通用对话", "talk", "甜", "sweet", "机器人", "robot", "不要", "别")) assertTrue("$word：$lanes", lanes.none { word in it.phrase })
        assertEquals("风格最多带一个", "RVC 御姐 温柔", first("温柔 高冷 甜美 御姐")[CommunitySource.MODELSCOPE])
        assertEquals("只说了不要什么：没词可问，就都看看，在手机里排", three("RVC", "rvc", null), first("不要甜美"))
        assertEquals("VoiceModels 没有对应的说法，不拿空词去凑", listOf(CommunitySource.VOICE_MODELS), order("全音域").plan(all).skipped)
    }

    @Test fun namesInOtherScripts() {
        assertEquals("名字中间带点的，魔搭上也写英文", "rvc gura", first("噶呜·古拉")[CommunitySource.MODELSCOPE])
        assertEquals("没认出来的英文原样带上", three("rvc someone new", "rvc someone new", "someone new"), first("someone new 温柔"))
        assertEquals("没认出来的中文不带，条件照用", "RVC 御姐", first("油腻的御姐")[CommunitySource.MODELSCOPE])
        assertEquals("网上没有「原创声线」这部作品，说了别的就问别的", "RVC 御姐", first("原创御姐")[CommunitySource.MODELSCOPE])
        assertEquals("一个条件都没有：照原话问", three("没人认得", "没人认得", null), first("没人认得"))
        assertEquals("按原词搜索，条件都不算", three("温柔的御姐", "温柔的御姐", null), first("温柔的御姐", raw = true))
    }

    /** 每一个能搜的角色和作品，三家问得出来的词都像样。 */
    @Test fun everyNameHasSomethingToAsk() {
        for (person in CharacterNames.people) {
            val edits = WishEdits(picked = listOf(Wish(WishField.CHARACTER, person.name, proof = Proof.PICKED, works = setOf(person.work))))
            val plan = order("", edits = edits).plan(all)
            assertTrue("${person.name}：${plan.skipped}", CommunitySource.MODELSCOPE !in plan.skipped && CommunitySource.HUGGINGFACE !in plan.skipped)
            assertTrue(person.name, plan.first.filter { it.source != CommunitySource.MODELSCOPE }.none { CommunityTopic.chinese(it.phrase) })
        }
        for (title in CharacterNames.titles) {
            val plan = order("", edits = WishEdits(picked = listOf(Wish(WishField.WORK, title.label, proof = Proof.PICKED)))).plan(all)
            assertTrue(title.label, plan.first.any { it.source == CommunitySource.HUGGINGFACE })
            assertTrue(title.label, plan.first.filter { it.source != CommunitySource.MODELSCOPE }.none { CommunityTopic.chinese(it.phrase) })
        }
    }

    private fun card(name: String) = ModelScopeCatalog.ModelCard("u/$name", name, "u", null, 1, null, null, emptyList(), null, "https://modelscope.cn/models/u/$name")

    @Test fun cardsAreSortedByWhatWasAsked() {
        val talk = order("平时聊天用，不要唱歌，别太甜").aim
        assertEquals(CommunityAim.Scene.TALK, talk.scene)
        assertTrue("说了不要唱歌的，名字里写着唱歌就不摆", talk.refuses(card("某某唱歌模型")))
        assertFalse(talk.refuses(card("某某")))
        assertTrue("少一点只往后放", talk.of(card("甜美少女")) < talk.of(card("少女")) && !talk.refuses(card("甜美少女")))
        assertTrue("英文写的也认", talk.of(card("SweetGirl_v2")) < talk.of(card("Girl_v2")))
        val picky = order("不要甜美，不要胡桃，不要机器人").aim
        for (name in listOf("甜妹音 甜甜", "sweet-voice", "HuTao_v2", "胡桃", "Robot 40k")) assertTrue(name, picky.refuses(card(name)))
        for (name in listOf("甘雨", "Sweeten", "Robotnik")) assertFalse("按整个单词认：$name", picky.refuses(card(name)))
        assertNull("什么都没说，不替人排", order("温柔").aim.scene)
        assertEquals("按原词搜索，不要的也不算", emptySet<String>(), order("不要唱歌", raw = true).aim.without)
    }

    @Test fun differentConditionsAreDifferentSearches() {
        val whole = order("温柔的御姐")
        val without = order("温柔的御姐", edits = WishEdits().without(whole.intent.wishes.single { it.value == "御姐" }))
        assertNotEquals("去掉一个条件，不拿原来那份顶", whole.key, without.key)
        assertEquals("说法不同、条件一样，是同一份", whole.key, order("御姐，要温柔一点").key)
        assertNotEquals(whole.key, order("温柔的御姐", raw = true).key)
        assertNotEquals("不要和要，差得远", order("不要温柔").key, order("温柔").key)
        assertNotEquals(order("someone 温柔").key, order("somebody 温柔").key)
    }

    @Test fun theWordsUnderTheBox() {
        fun read(text: String) = SearchReader.shared.read(text)
        assertEquals("「软糯」算作温柔，多半是女声，女声往前排。", SearchText.because(read("软糯御姐")))
        assertNull("一字不差，没什么可解释", SearchText.because(read("温柔女声")))
        assertEquals("没认出「油腻」，这次不会用上。", SearchText.unused(read("油腻的御姐")))
        assertNull("英文会带上，不算没用上", SearchText.unused(read("someone 御姐")))
        assertNull(SearchText.stop(read("温柔"), raw = false))
        assertEquals("一次最多写 96 个字，删短一点再搜", SearchText.stop(read("温".repeat(97)), raw = false))
        val gone = read("温柔").let { SearchReader.shared.read("温柔", WishEdits().without(it.wishes.single())) }
        assertEquals("条件都去掉了，打几个字，或者在筛选里点一个", SearchText.stop(gone, raw = false))
    }
}
