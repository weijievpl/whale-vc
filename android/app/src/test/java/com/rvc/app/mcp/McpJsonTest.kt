/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.StrictJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** T-234：对话用的 JSON。写出去的读得回来，别人写坏的整个不收。 */
class McpJsonTest {
    @Test fun whatIsWrittenReadsBackTheSame() {
        val value = linkedMapOf("文" to "引号\" 反斜杠\\ 换行\n 制表\t 控制\u0001 表情🐋", "整" to 42L, "小" to -0.25, "空" to null, "真" to true, "列" to listOf(1L, emptyMap<String, Any?>(), emptyList<Any?>()))
        assertEquals(value, McpJson.read(McpJson.write(value)))
    }

    @Test fun numbersLookLikeTheySound() {
        assertEquals("""{"a":0.35,"b":12,"c":-2,"d":null,"e":null}""", McpJson.write(linkedMapOf("a" to 0.35f, "b" to 12f, "c" to -2.0, "d" to Float.NaN, "e" to Double.POSITIVE_INFINITY)))
    }

    /** 落单的半个字直接转成 UTF-8 会变成问号。 */
    @Test fun halfACharacterSurvivesTheWire() {
        val half = "a\uD83Dz"
        val wire = McpJson.write(listOf(half)).toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8)
        assertEquals(listOf(half), McpJson.read(wire))
    }

    @Test fun anythingAfterTheValueIsRefused() {
        assertEquals(emptyMap<String, Any?>(), McpJson.read(" {} \r\n"))
        for (bad in listOf("{} {}", "{}x", "", "{'a':1}", "{\"a\":1,}", "[1", "nul", "[".repeat(200))) assertThrows(bad, StrictJson.Broken::class.java) { McpJson.read(bad) }
    }
}
