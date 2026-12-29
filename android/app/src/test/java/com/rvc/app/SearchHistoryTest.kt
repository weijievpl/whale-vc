/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-206：搜过什么。最多二十条、三十天，能删能清能关；真人的名字、网址和没认出来的话一个字都不落盘。 */
class SearchHistoryTest {
    private val root = Files.createTempDirectory("past").toFile()
    private val file = File(root, "past.json")
    private var clock = 1_800_000_000_000L
    private val history = SearchHistory({ file }, now = { clock })
    private fun intent(text: String) = SearchReader.shared.read(text)
    private fun search(vararg texts: String) = texts.fold(history.read()) { kept, text -> clock += 1_000; history.remember(kept, intent(text)) }
    private fun words() = history.read().entries.map { it.words }

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    @Test fun theLatestIsFirstAndTheSameOneIsNotKeptTwice() {
        search("温柔的御姐", "胡桃", "御姐，温柔")
        assertEquals(listOf("御姐 温柔", "胡桃"), words())
    }

    @Test fun twentyAtMostAndThirtyDaysAtMost() {
        val voices = listOf("萝莉", "少女", "御姐", "少年", "大叔")
        val styles = listOf("温柔", "甜美", "可爱", "元气", "高冷")
        search(*voices.flatMap { voice -> styles.map { "$voice $it" } }.toTypedArray())
        assertEquals(SearchHistory.MOST, words().size)
        assertEquals("大叔 高冷", words().first())
        clock += SearchHistory.EXPIRE_MS - 5_000
        assertEquals("还剩最近五秒里搜的", 5, words().size)
        clock += SearchHistory.EXPIRE_MS
        assertEquals(emptyList<String>(), words())
        search("胡桃")
        clock -= 3_600_000
        assertEquals("手机时间往回拨过的，不留", emptyList<String>(), words())
    }

    @Test fun whatMustNotBeWrittenIsNotWritten() {
        search("胡桃")
        val before = file.readText()
        val person = SearchReader(real = object : RealNames {
            override fun realAt(text: String, at: Int): Int = if (text.startsWith("甲真人乙", at)) 4 else 0
            override fun isReal(latin: String, alone: Boolean): Boolean = false
        }).read("甲真人乙 温柔")
        history.remember(history.read(), person)
        for (text in listOf("https://huggingface.co/a/b", "token=abcdef", "没人认得的几个字", "", "温".repeat(97))) history.remember(history.read(), intent(text))
        assertEquals("文件一个字没变", before, file.readText())
        history.remember(history.read(), intent("油腻 温柔 secret-key-123"))
        assertEquals("夹着没认出来的，只记认得的", listOf("温柔", "胡桃"), words())
        assertFalse("secret" in file.readText() || "油腻" in file.readText())
    }

    @Test fun oneAllAndOff() {
        search("胡桃", "甘雨", "钟离")
        history.forget(history.read(), "甘雨")
        assertEquals(listOf("钟离", "胡桃"), words())
        history.clear(history.read())
        assertEquals(emptyList<String>(), words())
        search("胡桃")
        assertFalse(history.turn(history.read(), on = false).on)
        search("甘雨")
        assertTrue("关了：以前的清掉，新的不记", words().isEmpty() && !history.read().on)
        history.turn(history.read(), on = true)
        search("甘雨")
        assertEquals(listOf("甘雨"), words())
    }

    /** 文件被改过、写了一半，或者以后哪个词不许搜了：读得出几条算几条，不崩，也不把坏的摆出来。 */
    @Test fun aBrokenFileIsNotTrusted() {
        assertEquals(SearchHistory.Kept(), history.read())
        for (text in listOf("", "{", "[]", "{\"words\":3}", "{\"words\":[1,null,{\"w\":\"\"}]}")) {
            file.writeText(text)
            assertEquals(text, emptyList<String>(), words())
        }
        val at = clock - 1_000
        file.writeText("""{"on":true,"words":[{"w":"胡桃","at":$at},{"w":"https://example.com/x","at":$at},{"w":"埃米纳姆","at":$at},{"w":"没人认得","at":$at},{"w":"甘雨"},{"w":"胡桃","at":$at}]}""")
        assertEquals("网址、真人、认不得的和没写时间的都不要", listOf("胡桃"), words())
    }
}
