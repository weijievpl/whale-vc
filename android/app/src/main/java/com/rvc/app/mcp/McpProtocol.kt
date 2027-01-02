/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64

/**
 * MCP 的对话规矩（纯 JVM）：一个 POST 一个 JSON-RPC 2.0 请求，当场回一份 JSON，不留会话。
 * 两代写法都认：先 `initialize` 握手的（到 2025-11-25），和每个请求自己带着版本的（2026-07-28 起）。
 */
internal class McpProtocol(
    private val desk: McpDesk, private val grant: () -> McpGrant, private val pace: McpPace, private val log: McpLog, private val cut: () -> Unit = {},
) {
    private class Refuse(val status: Int, val code: Int, message: String, val data: Any? = null) : Exception(message)

    /** 手上有能收大东西的权限。没有的话，大的请求一个字节都不多收。 */
    fun takesMore(): Boolean = grant().scopes.let { McpScope.OFFLINE in it || McpScope.PROFILE_WRITE in it || McpScope.ROLES in it }

    fun answer(head: HttpHead, body: ByteArray): HttpAnswer {
        var id: Any? = null
        return try {
            val message = understood(body)
            id = message["id"]
            if ("id" in message && id !is String && id !is Long) {
                id = null
                throw Refuse(400, INVALID, "id 要写成文字或整数")
            }
            val method = message["method"] as? String ?: throw Refuse(400, INVALID, "要写 method")
            val params = message["params"]?.let { it as? Map<*, *> ?: throw Refuse(400, PARAMS, "params 要写成一组参数") } ?: NONE
            if ("id" !in message) return HttpAnswer(202) // 通知：收下就好，没有哪一种要做事
            val modern = modern(head, method, params)
            val result = route(method, params, modern)
            HttpAnswer.json(200, linkedMapOf("jsonrpc" to "2.0", "id" to id, "result" to if (modern) signed(result) else result))
        } catch (no: Refuse) {
            refused(no.status, no.code, no.message.orEmpty(), id, no.data)
        }
    }

    private fun understood(body: ByteArray): Map<*, *> {
        val read = try {
            val strict = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            McpJson.read(strict.decode(ByteBuffer.wrap(body)).toString())
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw Refuse(400, PARSE, "不是 UTF-8")
        } catch (_: com.rvc.app.StrictJson.Broken) {
            throw Refuse(400, PARSE, "JSON 读不懂")
        }
        val message = read as? Map<*, *> ?: throw Refuse(400, INVALID, "一次只收一个请求")
        if (message["jsonrpc"] != "2.0") throw Refuse(400, INVALID, "jsonrpc 要写 2.0")
        return message
    }

    /** 这个请求是不是新写法。新写法的请求头和正文要说同一件事，差一个字都不做。 */
    private fun modern(head: HttpHead, method: String, params: Map<*, *>): Boolean {
        if (method == "initialize") return false
        val meta = params["_meta"] as? Map<*, *> ?: NONE
        val inBody = meta.get(VERSION)
        val inHead = head.one("MCP-Protocol-Version")
        if (inBody == null && method != "server/discover" && (inHead == null || inHead in LEGACY)) return false
        if (inHead != null && inHead !in LEGACY && inHead != MODERN && (inBody == null || inBody == inHead)) throw unsupported(inHead)
        if (inBody !is String) throw Refuse(400, PARAMS, "_meta 里要写 $VERSION")
        if (inHead != inBody) throw Refuse(400, MISMATCH, "请求头 MCP-Protocol-Version 和正文对不上")
        if (inBody != MODERN) throw unsupported(inBody)
        if (meta.get(CAPABILITIES) !is Map<*, *>) throw Refuse(400, PARAMS, "_meta 里要写 $CAPABILITIES")
        if (head.one("Mcp-Method") != method) throw Refuse(400, MISMATCH, "请求头 Mcp-Method 和正文对不上")
        if (method == "tools/call" && plain(head.one("Mcp-Name")) != params["name"]) throw Refuse(400, MISMATCH, "请求头 Mcp-Name 和正文对不上")
        log.met((meta.get(CLIENT) as? Map<*, *>)?.get("name") as? String)
        return true
    }

    private fun unsupported(asked: String) = Refuse(400, UNSUPPORTED, "不支持这个协议版本", linkedMapOf("supported" to listOf(MODERN) + LEGACY, "requested" to asked.take(40)))

    /** 放不进请求头的名字是用 Base64 包着的。 */
    private fun plain(value: String?): String? {
        if (value == null || !value.startsWith(WRAP) || !value.endsWith(WRAP_END) || value.length < WRAP.length + WRAP_END.length) return value
        return runCatching { String(Base64.getDecoder().decode(value.substring(WRAP.length, value.length - WRAP_END.length)), Charsets.UTF_8) }.getOrNull()
    }

    private fun route(method: String, params: Map<*, *>, modern: Boolean): Map<String, Any?> = when {
        method == "initialize" -> hello(params)
        method == "ping" && !modern -> emptyMap()
        method == "server/discover" -> linkedMapOf("supportedVersions" to listOf(MODERN) + LEGACY, "capabilities" to ABLE, "instructions" to GUIDE) + FRESH
        method == "tools/list" -> {
            if (params["cursor"] != null) throw Refuse(if (modern) 400 else 200, PARAMS, "没有下一页")
            val granted = grant().scopes
            linkedMapOf<String, Any?>("tools" to McpTools.all.filter { it.seenWith(granted) }.map { it.card(granted) }) + if (modern) FRESH else emptyMap<String, Any?>()
        }
        method == "tools/call" -> call(params, modern)
        else -> throw Refuse(if (modern) 404 else 200, METHOD, "没有这个方法")
    }

    private fun hello(params: Map<*, *>): Map<String, Any?> {
        val asked = params["protocolVersion"] as? String ?: throw Refuse(200, PARAMS, "要写 protocolVersion")
        log.met((params["clientInfo"] as? Map<*, *>)?.get("name") as? String)
        return linkedMapOf("protocolVersion" to (asked.takeIf { it in LEGACY } ?: LEGACY.first()), "capabilities" to ABLE, "serverInfo" to self(), "instructions" to GUIDE)
    }

    private fun call(params: Map<*, *>, modern: Boolean): Map<String, Any?> {
        val status = if (modern) 400 else 200
        val name = params["name"] as? String
        val tool = McpTools.named(name) ?: throw Refuse(status, PARAMS, "没有「${name.orEmpty().take(40)}」这个工具")
        val given = params["arguments"]?.let { it as? Map<*, *> ?: throw Refuse(status, PARAMS, "arguments 要写成一组参数") } ?: NONE
        if (tool.name != McpTools.STOP && !pace.take()) throw Refuse(429, 429, "问得太快了，慢一点再来")
        val first = grant()
        log.met(null)
        return try {
            if (!tool.seenWith(first.scopes)) throw McpCall.denied(tool.scopes.first())
            val done = tool.run(McpCall(desk, McpArgs(given), first, cut, grant))
            log.add(done.say, McpOutcome.DONE)
            content(done.data, failed = false)
        } catch (no: McpNo) {
            if (no.code == McpNo.DENIED) log.add("想用「${tool.title}」，没有允许", McpOutcome.DENIED) else log.add("${tool.title}：${no.say}", McpOutcome.FAILED)
            content(mapOf("error" to linkedMapOf<String, Any?>("code" to no.code, "message" to no.say) + no.more), failed = true)
        } catch (_: RuntimeException) {
            // 原话里可能有路径，不给对方；只说出了错。
            log.add("${tool.title}：出了意外，没有做成", McpOutcome.FAILED)
            content(mapOf("error" to linkedMapOf("code" to McpNo.BROKE, "message" to "鲸变这边出了意外，没有做成")), failed = true)
        }
    }

    /**
     * 同一份东西给两遍：认得结构的读后一份，只认文字的读前一份。没做成时只给前一份：
     * 后一份要合工具自己写的表，有的客户端拿它去核对，对不上就把原因整个丢掉。
     */
    private fun content(data: Map<String, Any?>, failed: Boolean): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>("content" to listOf(linkedMapOf("type" to "text", "text" to McpJson.write(data))), "isError" to failed)
        if (!failed) out["structuredContent"] = data
        return out
    }

    private fun self() = linkedMapOf("name" to "whalevc", "title" to "鲸变 WhaleVC", "version" to desk.version)
    private fun signed(result: Map<String, Any?>): Map<String, Any?> = linkedMapOf<String, Any?>("resultType" to "complete") + result + mapOf("_meta" to mapOf(SERVER to self()))

    companion object {
        const val MODERN = "2026-07-28"
        val LEGACY = listOf("2025-11-25", "2025-06-18")
        const val PARSE = -32700
        const val INVALID = -32600
        const val METHOD = -32601
        const val PARAMS = -32602
        const val MISMATCH = -32020
        const val UNSUPPORTED = -32022
        private const val VERSION = "io.modelcontextprotocol/protocolVersion"
        private const val CLIENT = "io.modelcontextprotocol/clientInfo"
        private const val CAPABILITIES = "io.modelcontextprotocol/clientCapabilities"
        private const val SERVER = "io.modelcontextprotocol/serverInfo"
        private const val WRAP = "=?base64?"
        private const val WRAP_END = "?="
        private val NONE: Map<*, *> = emptyMap<Any?, Any?>()
        private val ABLE = mapOf("tools" to emptyMap<String, Any?>())

        /** 工具表跟着手机上的权限走，随时会变，不让对方留着旧的。 */
        private val FRESH = linkedMapOf<String, Any?>("ttlMs" to 0, "cacheScope" to "private")
        private const val GUIDE = "鲸变是手机上的实时变声器。先用 wv_status 看现在的样子，再用 wv_catalog 找音色；改一样听一样，每次只改写出来的参数。" +
            "你听不到声音，请问用户听着怎么样。要自己对比，就用 wv_clip 存一段干声，再用 wv_offline_convert 试，看指标、取结果，满意了才改到手机上。用户要停就用 wv_emergency_stop。没有允许的事，请用户在手机的 设置 → AI 连接 里打开。"

        fun refused(status: Int, code: Int, message: String, id: Any? = null, data: Any? = null, extra: List<Pair<String, String>> = emptyList()): HttpAnswer {
            val body = linkedMapOf<String, Any?>("jsonrpc" to "2.0")
            if (id != null) body["id"] = id
            body["error"] = linkedMapOf<String, Any?>("code" to code, "message" to message).apply { if (data != null) put("data", data) }
            return HttpAnswer.json(status, body, if (status == 429) extra + ("Retry-After" to "1") else extra)
        }
    }
}
