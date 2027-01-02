/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.io.OutputStream
import java.net.URLDecoder
import java.util.concurrent.Semaphore

/**
 * 传东西、取结果的几个地址（纯 JVM）：`POST /mcp/clips?name=…` 正文就是 WAV，`GET /mcp/outputs/<outputId>` 拿回一份 WAV，
 * `POST /mcp/avatars?roleId=…` 正文就是一张图片，`POST /mcp/model_uploads?name=…` 正文就是一个 .pth 或 .zip。从哪来、配对码这两关和 MCP 那个地址是同一道，过了才到这里。除了这几样，什么文件都不给、不收。
 */
internal class McpFiles(private val desk: McpDesk, private val grant: () -> McpGrant, private val pace: McpPace, private val log: McpLog) {
    private enum class Way(val method: String, val scope: McpScope, val wish: String, val doing: String) {
        CLIP("POST", McpScope.OFFLINE, "想传录音进来", "传录音"),
        OUTPUT("GET", McpScope.OFFLINE, "想取变声结果", "取变声结果"),
        AVATAR("POST", McpScope.ROLES, "想换音色的头像", "换头像"),
        MODEL("POST", McpScope.MODELS, "想传模型进来", "传模型"),
    }

    /** 图片要整张拿在手里才能看，一次只收一张。 */
    private val picture = Semaphore(1)
    private val model = Semaphore(1)

    private fun way(path: String): Way? = when {
        path == CLIPS -> Way.CLIP
        path == AVATARS -> Way.AVATAR
        path == MODELS -> Way.MODEL
        path.startsWith(OUTPUTS) -> Way.OUTPUT
        else -> null
    }

    fun knows(path: String): Boolean = way(path) != null

    fun answer(head: HttpHead, from: HttpReader, goOn: () -> Unit): HttpAnswer {
        val way = way(head.path) ?: return refused(404, "没有这个地址")
        if (head.method != way.method) return refused(405, "这个地址只收 ${way.method}", listOf("Allow" to way.method))
        if (!pace.take()) return refused(429, "问得太快了，慢一点再来")
        val first = grant()
        log.met(null)
        if (!first.open) return refused(403, "手机上已经停下或者断开了")
        if (way.scope !in first.scopes) {
            log.add("${way.wish}，没有允许", McpOutcome.DENIED)
            return refused(403, McpCall.denied(way.scope).say)
        }
        return try {
            when (way) {
                Way.CLIP -> take(head, from, first, goOn)
                Way.OUTPUT -> give(head.path.removePrefix(OUTPUTS))
                Way.AVATAR -> dress(head, from, first, goOn)
                Way.MODEL -> store(head, from, first, goOn)
            }
        } catch (no: McpNo) {
            log.add("${way.doing}：${no.say}", McpOutcome.FAILED)
            refused(STATUS[no.code] ?: 500, no.say)
        }
    }

    private fun same(first: McpGrant) {
        val now = grant()
        if (!now.open || now.epoch != first.epoch) throw McpNo(McpNo.CLOSED, "手机上已经停下、断开或者改过权限了，这一份没有存")
    }

    private fun take(head: HttpHead, from: HttpReader, first: McpGrant, goOn: () -> Unit): HttpAnswer {
        if (type(head) !in TYPES) return refused(415, "正文要是 audio/wav")
        from.patient(UPLOAD_MS)
        val clip = desk.room.sandbox.take(name(head.target)) { out ->
            from.pour(head, McpSandbox.MOST_BYTES, out, goOn)
            same(first)
        }
        log.add("存了一段录音「${clip.name}」", McpOutcome.DONE)
        return HttpAnswer.json(200, clip.face())
    }

    private fun dress(head: HttpHead, from: HttpReader, first: McpGrant, goOn: () -> Unit): HttpAnswer {
        if (type(head) !in PICTURES) return refused(415, "正文要是 image/png、image/jpeg 或 image/webp")
        val id = said(head.target, "roleId", MOST_SAID) ?: throw McpNo(McpNo.ARGUMENT, "地址后面要写 roleId")
        val role = desk.onMain { it.role(id) } ?: throw McpRoles.missing()
        if (!picture.tryAcquire()) throw McpNo(McpNo.BUSY, "前一张还没传完，过一会儿再来")
        return try {
            from.patient(UPLOAD_MS)
            val bytes = from.body(head, McpRoles.MOST_PICTURE, goOn)
            same(first)
            val done = McpRoles.dress(desk, role, bytes)
            log.add("给「${role.voice.name}」换了头像", McpOutcome.DONE)
            HttpAnswer.json(200, done)
        } finally {
            picture.release()
        }
    }

    /** 几百兆要传几分钟：边收边写，每收一段就看一眼还让不让传。正在变声、正在装的时候不收，免得抢着写盘。 */
    private fun store(head: HttpHead, from: HttpReader, first: McpGrant, goOn: () -> Unit): HttpAnswer {
        if (type(head) !in PACKS) return refused(415, "正文要是 application/octet-stream 或 application/zip")
        val name = McpInbox.checked(said(head.target, "name", MOST_SAID) ?: throw McpNo(McpNo.ARGUMENT, "地址后面要写 name，比如 御姐.pth"))
        desk.room.ops.busy()?.let { throw it }
        desk.aside { it.busy() }?.let { throw it.refuse() }
        if (!model.tryAcquire()) throw McpNo(McpNo.BUSY, "前一个还没传完，过一会儿再来")
        return try {
            from.patient(MODEL_MS)
            val got = desk.room.inbox.take(name, head.one("Content-Length")?.toLongOrNull()) { out ->
                from.pour(head, McpInbox.MOST_BYTES, Glancing(out) { same(first) }, goOn)
                same(first)
            }
            log.add("收下了模型「${got.name}」，还没有装", McpOutcome.DONE)
            HttpAnswer.json(200, got.face())
        } finally {
            model.release()
        }
    }

    /** 每写过 [EVERY] 个字节就看一眼。 */
    private class Glancing(private val out: OutputStream, private val look: () -> Unit) : OutputStream() {
        private var since = 0
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            since += len
            if (since >= EVERY) {
                since = 0
                look()
            }
        }
    }

    private fun give(id: String): HttpAnswer {
        val file = desk.room.sandbox.outputFile(id)
        log.add("取走了一份变声结果", McpOutcome.DONE)
        return HttpAnswer(200, type = "audio/wav", file = file)
    }

    private fun type(head: HttpHead): String? = head.one("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
    private fun name(target: String): String? = said(target, "name", Int.MAX_VALUE)?.take(McpSandbox.MOST_NAME)

    /** 地址后面写的那一项；没写、写得读不懂、太长都是 null。 */
    private fun said(target: String, what: String, most: Int): String? = target.substringAfter('?', "").split('&').firstOrNull { it.startsWith("$what=") }
        ?.let { runCatching { URLDecoder.decode(it.removePrefix("$what="), "UTF-8") }.getOrNull() }?.takeIf { it.isNotEmpty() && it.length <= most }

    companion object {
        const val CLIPS = "/mcp/clips"
        const val OUTPUTS = "/mcp/outputs/"
        const val AVATARS = "/mcp/avatars"
        const val MODELS = "/mcp/model_uploads"
        private const val MOST_SAID = 200
        private const val MODEL_MS = 15 * 60_000L
        private const val EVERY = 1024 * 1024
        private val PACKS = setOf("application/octet-stream", "application/zip", "application/x-zip-compressed")
        private const val UPLOAD_MS = 60_000L
        private val TYPES = setOf("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave", "application/octet-stream")
        private val PICTURES = setOf("image/png", "image/jpeg", "image/webp", "application/octet-stream")
        private val STATUS = mapOf(McpNo.ARGUMENT to 400, McpNo.MISSING to 404, McpNo.CANNOT to 409, McpNo.BUSY to 409, McpNo.CLOSED to 403, McpNo.AWAY to 503)

        private fun refused(status: Int, why: String, extra: List<Pair<String, String>> = emptyList()) = McpProtocol.refused(status, status, why, extra = extra)
    }
}
