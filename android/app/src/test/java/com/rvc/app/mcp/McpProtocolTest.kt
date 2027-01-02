/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.mcp.McpProtocol.Companion.MODERN
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-234：MCP 的对话规矩，新旧两代都照官方写法走一遍。 */
class McpProtocolTest {
    private val desk = FakeDesk()
    private var grant = McpGrant(open = true, epoch = "e1", scopes = McpScope.FIRST)
    private val log = McpLog { 1_000L }
    private val rules = McpProtocol(desk, { grant }, McpPace(5, 1) { 0L }, log)

    private fun ask(body: String, vararg heads: Pair<String, String>): HttpAnswer = rules.answer(HttpHead("POST", "/mcp", heads.toList()), body.toByteArray(Charsets.UTF_8))
    private fun HttpAnswer.json() = McpJson.read(text) as Map<*, *>
    private fun HttpAnswer.result() = json()["result"] as Map<*, *>
    private fun HttpAnswer.error() = json()["error"] as Map<*, *>
    private fun HttpAnswer.code() = (error()["code"] as Long).toInt()

    private val meta = """"_meta":{"io.modelcontextprotocol/protocolVersion":"$MODERN","io.modelcontextprotocol/clientInfo":{"name":"新客户端","version":"1"},"io.modelcontextprotocol/clientCapabilities":{}}"""
    private fun modern(method: String, name: String? = null, params: String = "", version: String = MODERN): HttpAnswer {
        val heads = listOfNotNull("MCP-Protocol-Version" to version, "Mcp-Method" to method, name?.let { "Mcp-Name" to it })
        return ask("""{"jsonrpc":"2.0","id":"q","method":"$method","params":{$params${if (params.isEmpty()) "" else ","}$meta}}""", *heads.toTypedArray())
    }

    private fun tool(name: String, args: String = "{}") = ask("""{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"$name","arguments":$args}}""")

    @Test fun anOldClientShakesHandsFirst() {
        val hello = ask("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"旧客户端","version":"1"}}}""")
        assertEquals(200, hello.status)
        assertEquals(1L, hello.json()["id"])
        assertEquals("2025-06-18", hello.result()["protocolVersion"])
        assertEquals(mapOf("tools" to emptyMap<String, Any?>()), hello.result()["capabilities"])
        assertEquals("9.9.9", (hello.result()["serverInfo"] as Map<*, *>)["version"])
        assertEquals("旧客户端", log.look.value.client)
        val done = ask("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", "MCP-Protocol-Version" to "2025-06-18")
        assertEquals(202, done.status)
        assertEquals("通知没有回话", 0, done.body.size)
        assertEquals(emptyMap<String, Any?>(), ask("""{"jsonrpc":"2.0","id":"p","method":"ping"}""").result())
    }

    /** 不认识的版本，旧规矩是报自己最新的那个，由对方决定还谈不谈。 */
    @Test fun anUnknownOldVersionIsOfferedOurNewest() {
        for (asked in listOf("2024-11-05", "2025-03-26", "1.0")) {
            val hello = ask("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"$asked"}}""", "MCP-Protocol-Version" to asked)
            assertEquals(asked, "2025-11-25", hello.result()["protocolVersion"])
        }
    }

    @Test fun aModernClientNeedsNoHandshake() {
        val found = modern("server/discover")
        assertEquals(200, found.status)
        assertEquals("complete", found.result()["resultType"])
        assertEquals(listOf(MODERN, "2025-11-25", "2025-06-18"), found.result()["supportedVersions"])
        assertEquals("private", found.result()["cacheScope"])
        val self = (found.result()["_meta"] as Map<*, *>)["io.modelcontextprotocol/serverInfo"] as Map<*, *>
        assertEquals("whalevc", self["name"])
        assertEquals(0L, modern("tools/list").result()["ttlMs"])
        assertEquals("新客户端", log.look.value.client)
        assertEquals(false, modern("tools/call", "wv_status", """"name":"wv_status"""").result()["isError"])
        assertEquals("包着 Base64 的名字要先拆开再比", 200, modern("tools/call", "=?base64?d3Zfc3RhdHVz?=", """"name":"wv_status"""").status)
    }

    /** 请求头给中间的代理看，正文给这里看：两边说的不是一件事，就一件也不做。 */
    @Test fun headersAndBodyMustTellTheSameStory() {
        assertEquals(-32020, modern("tools/call", "wv_status", """"name":"wv_rack_apply","arguments":{"master":true}""").code())
        assertEquals(-32020, modern("tools/call", null, """"name":"wv_status"""").code())
        assertEquals(-32020, modern("tools/list", version = "2025-11-25").code())
        assertEquals(-32020, ask("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{$meta}}""", "MCP-Protocol-Version" to MODERN).code())
        assertEquals(-32020, ask("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{$meta}}""").code())
        assertEquals(400, modern("tools/call", null, """"name":"wv_status"""").status)
        assertEquals(emptyList<String>(), desk.phone.did)
    }

    @Test fun anUnknownVersionIsToldWhatWorks() {
        val no = ask("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""", "MCP-Protocol-Version" to "2099-01-01")
        assertEquals(400, no.status)
        assertEquals(-32022, no.code())
        assertEquals(mapOf("supported" to listOf(MODERN, "2025-11-25", "2025-06-18"), "requested" to "2099-01-01"), no.error()["data"])
        assertEquals("新写法的元数据没写全", -32602, ask("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""", "MCP-Protocol-Version" to MODERN).code())
    }

    @Test fun methodsWeDoNotHave() {
        assertEquals(200 to -32601, ask("""{"jsonrpc":"2.0","id":1,"method":"resources/list"}""").let { it.status to it.code() })
        assertEquals(404 to -32601, modern("resources/list").let { it.status to it.code() })
        assertEquals("新版没有 ping 了", 404 to -32601, modern("ping").let { it.status to it.code() })
        assertEquals(-32602, tool("wv_rm_rf").code())
        assertEquals(-32602, ask("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"cursor":"x"}}""").code())
    }

    @Test fun whatIsNotARequestIsRefused() {
        fun wrong(body: String): Int = ask(body).also { assertEquals(body, 400, it.status) }.code()
        assertEquals(-32700, wrong("{"))
        assertEquals(-32700, wrong(""))
        assertEquals("一次只收一个，不收一串", -32600, wrong("""[{"jsonrpc":"2.0","id":1,"method":"ping"}]"""))
        assertEquals(-32600, wrong("""{"id":1,"method":"ping"}"""))
        assertEquals(-32600, wrong("""{"jsonrpc":"2.0","id":null,"method":"ping"}"""))
        assertEquals(-32600, wrong("""{"jsonrpc":"2.0","id":1.5,"method":"ping"}"""))
        assertEquals("对方回的话不收", -32600, wrong("""{"jsonrpc":"2.0","id":1,"result":{}}"""))
        assertEquals(-32602, wrong("""{"jsonrpc":"2.0","id":1,"method":"ping","params":[1]}"""))
        val torn = rules.answer(HttpHead("POST", "/mcp", emptyList()), byteArrayOf('"'.code.toByte(), 0xC3.toByte(), '"'.code.toByte()))
        assertEquals("不是 UTF-8", -32700, torn.code())
        assertFalse("读不懂的请求没有编号可回", "id" in torn.json())
    }

    /** 没做成时把原因写给 AI 看，它才能换个做法；[structuredContent] 要合工具的表，就不放错误。 */
    @Test fun aRefusalIsAnAnswerNotACrash() {
        val denied = tool("wv_engine_control", """{"running":true}""")
        assertEquals(200, denied.status)
        assertEquals(true, denied.result()["isError"])
        assertNull(denied.result()["structuredContent"])
        val said = McpJson.read(((denied.result()["content"] as List<*>)[0] as Map<*, *>)["text"] as String) as Map<*, *>
        assertEquals(mapOf("code" to "permission_denied", "scope" to "engine.control"), (said["error"] as Map<*, *>).filterKeys { it != "message" })
        assertEquals(emptyList<String>(), desk.phone.did)
        assertEquals(McpOutcome.DENIED, log.look.value.entries[0].outcome)
        desk.before = { error("/data/user/0/秘密路径") }
        val broke = tool("wv_status")
        assertEquals(true, broke.result()["isError"])
        assertFalse("原话不给对方，也不进记录", "秘密路径" in broke.text || log.look.value.entries.any { "秘密路径" in it.say })
    }

    @Test fun theListOnlyShowsWhatIsAllowed() {
        fun names() = (ask("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""").result()["tools"] as List<*>).map { (it as Map<*, *>)["name"] }
        assertEquals("头一次打开时看不到开关变声的那个", 8, names().size)
        assertFalse("wv_engine_control" in names())
        grant = grant.copy(scopes = McpScope.entries.toSet())
        assertEquals(McpTools.all.map { it.name }, names())
        grant = grant.copy(scopes = emptySet())
        assertEquals(listOf(McpTools.STOP), names())
    }

    /** 把别的都限住了，急停也得过得去。 */
    @Test fun anEmergencyStopIsNeverToldToWait() {
        val asked = List(8) { tool("wv_status") }
        assertEquals(listOf(200, 200, 200, 200, 200, 429, 429, 429), asked.map { it.status })
        assertEquals("1", asked.last().extra.toMap()["Retry-After"])
        assertEquals(7L, asked.last().json()["id"])
        assertEquals(200, tool(McpTools.STOP).status)
        assertEquals(1, desk.halts)
    }

    @Test fun whatWasDoneIsWrittenDown() {
        tool("wv_tuning_set", """{"pitch":12}""")
        tool("wv_status")
        tool("wv_status")
        val seen = log.look.value
        assertEquals(listOf("看了状态", "音调 0 → +12"), seen.entries.map { it.say })
        assertEquals("一样的接连几次合成一条", 2, seen.entries[0].times)
        assertEquals("没握手就来的也认得出有人来过", McpLog.UNNAMED, seen.client)
    }

    @Test fun theAnswerCarriesTheSameThingTwice() {
        val result = tool("wv_status").result()
        val spoken = ((result["content"] as List<*>)[0] as Map<*, *>)["text"] as String
        assertTrue(result["structuredContent"] is Map<*, *>)
        assertEquals(result["structuredContent"], McpJson.read(spoken))
    }
}
