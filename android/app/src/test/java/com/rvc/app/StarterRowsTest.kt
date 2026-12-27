/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app


import com.rvc.app.UniversalVoiceCatalog.UniversalVoiceEntry
import com.rvc.app.UniversalVoiceCatalog.UniversalVoiceFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「试机音色」抽屉的行：别人的音色叫什么编号都不能和界面自己的行撞名，撞了列表一打开就崩。 */
class StarterRowsTest {
    private fun entry(id: String, name: String = id) = UniversalVoiceEntry(
        id = id, name = name, pth = UniversalVoiceFile("https://example.com/$id.pth", "a".repeat(64), 1L),
        index = null, refF0Hz = null, recommendedPitch = 0, recommendedIndexRate = 0.3f, license = "MIT", licenseUrl = null, mirrors = emptyMap(),
        artifact = "pth", version = "v2", sampleRate = 40_000, f0 = 1, schema = 2,
    )

    /** 界面固定行的名字，和它们带着前缀的样子，都拿来当音色编号。 */
    private val awkward = StarterRow.Fixed.entries.flatMap { listOf(it.name.lowercase(), it.key, "voice:${it.name.lowercase()}") }

    /** 抽屉的四种样子：平常、搜了但搜不到、有提示、正在下载能取消；自己加了源的都带着说明行。 */
    private fun everyLook(voices: List<UniversalVoiceEntry>) = listOf("", "没有这个", voices.first().name).flatMap { query ->
        listOf(false, true).flatMap { said -> listOf(false, true).map { busy -> StarterRow.of(voices, query, said, cancellable = busy, custom = true) } }
    }

    @Test fun aVoiceMayBeCalledAnythingWithoutClashingWithTheSheetsOwnRows() {
        for (id in listOf("more", "source", "custom")) {
            assertEquals("这是个合法的音色编号，真的会遇到", id, ArchivePathSafety.validateModelId(id))
            // 走一遍真实的路：官方和自定义源合并以后再摆出来。
            val source = CatalogSources.Source("https://example.com/catalog.json")
            val begun = CatalogSources.beginRefresh(CatalogSources.View())
            val view = CatalogSources.applyRefresh(begun, begun.requestGen, listOf(entry("official")), listOf(source to listOf(entry(id))), listOf(source))!!
            assertTrue("合并以后它还在", view.entries.any { it.id == id })
            for (rows in everyLook(view.entries)) assertEquals("$id：${rows.map { it.key }}", rows.size, rows.map { it.key }.toSet().size)
        }
        for (rows in everyLook(awkward.map(::entry))) assertEquals(rows.size, rows.map { it.key }.toSet().size)
    }

    @Test fun theSheetReadsTopToBottom() {
        val two = listOf(entry("a", "女声"), entry("b", "男声"))
        fun keys(query: String = "", said: Boolean = false, busy: Boolean = false, custom: Boolean = false, voices: List<UniversalVoiceEntry> = two) =
            StarterRow.of(voices, query, said, busy, custom).map { it.key }
        assertEquals("平常只有两个音色和两行页脚", listOf("voice:a", "voice:b", "ui:more", "ui:source"), keys())
        assertEquals(listOf("ui:said", "voice:a", "ui:cancel", "ui:custom", "ui:more", "ui:source"), keys("女", said = true, busy = true, custom = true))
        assertEquals("搜不到要说一声", listOf("ui:none", "ui:more", "ui:source"), keys("没有这个"))
        assertEquals("两个源里有同一个编号，只摆一次", listOf("voice:a", "ui:more", "ui:source"), keys(voices = listOf(two[0], two[0].copy(name = "冒名"))))
        val many = (0..StarterVoices.SEARCH_FROM).map { entry("v$it") }
        assertTrue("音色多了才给搜索框", "ui:search" in keys(voices = many) && "ui:search" !in keys())
        assertTrue("搜到只剩一个，输入框也不能没了", "ui:search" in keys("v1", voices = many))
        assertFalse("ui:none" in keys("v1", voices = many))
    }
}
