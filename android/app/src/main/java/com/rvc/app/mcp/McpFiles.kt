/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.net.URLDecoder

/**
 * 传录音、取结果的两个地址（纯 JVM）：`POST /mcp/clips?name=…` 正文就是 WAV，`GET /mcp/outputs/<outputId>` 拿回一份 WAV。
 * 从哪来、配对码这两关和 MCP 那个地址是同一道，过了才到这里。除了这两样，什么文件都不给、不收。
 */
internal class McpFiles(private val desk: McpDesk, private val grant: () -> McpGrant, private val pace: McpPace, private val log: McpLog) {
    fun knows(path: String): Boolean = path == CLIPS || path.startsWith(OUTPUTS)

    fun answer(head: HttpHead, from: HttpReader, goOn: () -> Unit): HttpAnswer {
        val sends = head.path == CLIPS
        val method = if (sends) "POST" else "GET"
        if (head.method != method) return refused(405, "这个地址只收 $method", listOf("Allow" to method))
        if (!pace.take()) return refused(429, "问得太快了，慢一点再来")
        val first = grant()
        log.met(null)
        if (!first.open) return refused(403, "手机上已经停下或者断开了")
        if (McpScope.OFFLINE !in first.scopes) {
            log.add(if (sends) "想传录音进来，没有允许" else "想取变声结果，没有允许", McpOutcome.DENIED)
            return refused(403, McpCall.denied(McpScope.OFFLINE).say)
        }
        return try {
            if (sends) take(head, from, first, goOn) else give(head.path.removePrefix(OUTPUTS))
        } catch (no: McpNo) {
            log.add("${if (sends) "传录音" else "取变声结果"}：${no.say}", McpOutcome.FAILED)
            refused(STATUS[no.code] ?: 500, no.say)
        }
    }

    private fun take(head: HttpHead, from: HttpReader, first: McpGrant, goOn: () -> Unit): HttpAnswer {
        if (head.one("Content-Type")?.substringBefore(';')?.trim()?.lowercase() !in TYPES) return refused(415, "正文要是 audio/wav")
        from.patient(UPLOAD_MS)
        val clip = desk.room.sandbox.take(name(head.target)) { out ->
            from.pour(head, McpSandbox.MOST_BYTES, out, goOn)
            val now = grant()
            if (!now.open || now.epoch != first.epoch) throw McpNo(McpNo.CLOSED, "手机上已经停下、断开或者改过权限了，这一段没有存")
        }
        log.add("存了一段录音「${clip.name}」", McpOutcome.DONE)
        return HttpAnswer.json(200, clip.face())
    }

    private fun give(id: String): HttpAnswer {
        val file = desk.room.sandbox.outputFile(id)
        log.add("取走了一份变声结果", McpOutcome.DONE)
        return HttpAnswer(200, type = "audio/wav", file = file)
    }

    private fun name(target: String): String? = target.substringAfter('?', "").split('&').firstOrNull { it.startsWith("name=") }
        ?.let { runCatching { URLDecoder.decode(it.removePrefix("name="), "UTF-8") }.getOrNull() }?.take(McpSandbox.MOST_NAME)

    companion object {
        const val CLIPS = "/mcp/clips"
        const val OUTPUTS = "/mcp/outputs/"
        private const val UPLOAD_MS = 60_000L
        private val TYPES = setOf("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave", "application/octet-stream")
        private val STATUS = mapOf(McpNo.ARGUMENT to 400, McpNo.MISSING to 404, McpNo.CANNOT to 409, McpNo.BUSY to 409, McpNo.CLOSED to 403, McpNo.AWAY to 503)

        private fun refused(status: Int, why: String, extra: List<Pair<String, String>> = emptyList()) = McpProtocol.refused(status, status, why, extra = extra)
    }
}
