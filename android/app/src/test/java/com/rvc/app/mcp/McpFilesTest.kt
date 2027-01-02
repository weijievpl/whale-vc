/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.PreviewSession
import java.io.File
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URI
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** T-235：传录音、取结果的两个地址，真的从端口连进来。 */
class McpFilesTest {
    private val desk = FakeDesk()
    private val log = McpLog()
    private val key = McpKey.fresh()
    private val pace = McpPace(200, 200) { System.nanoTime() / 1_000_000 }

    @Volatile private var grant = McpGrant(open = true, epoch = "e1", scopes = setOf(McpScope.OFFLINE))
    private val server = McpServer(McpReach.LOCAL, key, McpProtocol(desk, { grant }, pace, log), McpFiles(desk, { grant }, pace, log), log)
    private val hum = SoundKit.wav(SoundKit.hum(220.0, 1.0, 16_000), 16_000)

    @Before fun open() {
        PreviewSession.resetForTest()
        server.open(0)
    }

    @After fun shut() {
        server.close()
        PreviewSession.resetForTest()
    }

    private class Reply(val status: Int, val body: ByteArray, val type: String?) {
        val text get() = body.toString(Charsets.UTF_8)
        val json get() = McpJson.read(text) as Map<*, *>
    }

    private fun send(path: String, body: ByteArray?, type: String = "audio/wav", secret: String = key.secret): Reply {
        val to = URI("http://127.0.0.1:${server.port}$path").toURL().openConnection() as HttpURLConnection
        to.connectTimeout = 5_000
        to.readTimeout = 20_000
        to.setRequestProperty("Authorization", "Bearer $secret")
        if (body != null) {
            to.requestMethod = "POST"
            to.setRequestProperty("Content-Type", type)
            to.doOutput = true
            to.outputStream.use { it.write(body) }
        }
        val status = to.responseCode
        return Reply(status, (if (status < 400) to.inputStream else to.errorStream)?.use { it.readBytes() } ?: ByteArray(0), to.contentType)
    }

    private fun head(line: String, vararg more: String) = (listOf("$line HTTP/1.1", "Host: 127.0.0.1", "Authorization: Bearer ${key.secret}") + more).joinToString("\r\n", postfix = "\r\n\r\n").toByteArray()
    private fun raw(vararg parts: ByteArray, between: () -> Unit = {}): String = Socket("127.0.0.1", server.port).use { to ->
        to.soTimeout = 10_000
        parts.forEachIndexed { i, part ->
            if (i > 0) between()
            to.getOutputStream().write(part)
            to.getOutputStream().flush()
        }
        to.getInputStream().readBytes().toString(Charsets.UTF_8)
    }

    private fun tool(name: String, args: String) = send("/mcp", """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name","arguments":$args}}""".toByteArray(), "application/json")
    private fun kept() = desk.room.sandbox.clips()

    @Test fun aRecordingGoesInAndItsChangedVoiceComesOut() {
        val put = send("${McpFiles.CLIPS}?name=%E5%B9%B2%E5%A3%B0", hum)
        assertEquals(put.text, 200, put.status)
        assertEquals("干声", put.json["name"])
        val done = tool("wv_offline_convert", """{"clipId":"${put.json["clipId"]}"}""").json["result"] as Map<*, *>
        val said = done["structuredContent"] as Map<*, *>
        val got = send(said["download"] as String, null)
        assertEquals(200, got.status)
        assertEquals("audio/wav", got.type)
        assertArrayEquals(desk.room.sandbox.outputFile(said["outputId"] as String).readBytes(), got.body)
        assertEquals("RIFF", got.body.copyOf(4).toString(Charsets.US_ASCII))
        assertEquals(listOf("取走了一份变声结果", "用「小鲸」试变了一段", "存了一段录音「干声」"), log.look.value.entries.map { it.say })
    }

    /** 除了自己给过编号的结果，什么文件都拿不到。 */
    @Test fun noPathLeadsAnywhereElse() {
        File(desk.home, "secret.wav").writeBytes(hum)
        val clip = send(McpFiles.CLIPS, hum).json["clipId"] as String
        for (path in listOf("../clips/$clip", "../../secret", "%2e%2e%2f%2e%2e%2fsecret", "..%2f..%2fsecret", "", clip, "$clip.wav", "/etc/passwd", "o_0000000000000000")) {
            val said = raw(head("GET ${McpFiles.OUTPUTS}$path"))
            assertEquals(path, "HTTP/1.1 404 Not Found", said.substringBefore("\r\n"))
            assertFalse(path, "RIFF" in said || desk.home.path in said)
        }
        assertEquals("没有列目录这回事", 404, send("/mcp/outputs", null).status)
    }

    /** 按了停、端口还没关上的那一瞬：权限都还写着，也什么都不给、不收。 */
    @Test fun aDoorBeingClosedGivesNothing() {
        val id = desk.room.sandbox.keep(File(desk.room.sandbox.workDir(), "made.wav").apply { writeBytes(hum) })
        assertEquals(200, send("${McpFiles.OUTPUTS}$id", null).status)
        grant = grant.copy(open = false)
        assertEquals(403, send("${McpFiles.OUTPUTS}$id", null).status)
        assertEquals(403, send(McpFiles.CLIPS, hum).status)
        assertEquals(0, kept().size)
    }

    @Test fun theKeyAndThePermissionBothCount() {
        assertEquals(401, send(McpFiles.CLIPS, hum, secret = McpKey.fresh().secret).status)
        grant = grant.copy(scopes = McpScope.entries.toSet() - McpScope.OFFLINE)
        assertEquals(403, send(McpFiles.CLIPS, hum).status)
        assertEquals(403, send("${McpFiles.OUTPUTS}o_0000000000000000", null).status)
        assertEquals(McpOutcome.DENIED, log.look.value.entries[0].outcome)
        assertEquals(0, kept().size)
    }

    @Test fun onlyRecordingsOfAReasonableSizeComeIn() {
        assertEquals(415, send(McpFiles.CLIPS, hum, type = "text/html").status)
        assertEquals(405, send(McpFiles.CLIPS, null).status)
        assertEquals(405, send("${McpFiles.OUTPUTS}o_0000000000000000", hum).status)
        val odd = send(McpFiles.CLIPS, ByteArray(5_000) { 7 })
        assertEquals(400, odd.status)
        assertTrue("说得出为什么", "WAV" in odd.text)
        assertEquals("HTTP/1.1 413", raw(head("POST ${McpFiles.CLIPS}", "Content-Type: audio/wav", "Content-Length: ${McpSandbox.MOST_BYTES + 1}")).take(12))
        assertEquals(0, kept().size)
        assertEquals("半个文件也不留", 0, File(desk.home, "mcp_sandbox").walk().count { it.isFile })
    }

    /** 传到一半，用户在手机上收回了权限：收完也不留。 */
    @Test fun aPermissionTakenBackHalfwayCounts() {
        val said = raw(head("POST ${McpFiles.CLIPS}", "Content-Type: audio/wav", "Content-Length: ${hum.size}"), hum) {
            // 等它看过权限、开始收正文了，再改。
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (log.look.value.client == null && System.nanoTime() < end) Thread.sleep(2)
            grant = grant.copy(epoch = "e2")
        }
        assertEquals("HTTP/1.1 403", said.take(12))
        assertEquals(0, kept().size)
    }

    /** 大的 JSON 只有允许了才收；没允许的，多一个字节都不读。 */
    @Test fun bigRequestsNeedThePermissionFirst() {
        val big = SoundKit.wav(SoundKit.hum(220.0, 4.0, 48_000), 48_000)
        val args = """{"action":"upload","wavBase64":"${Base64.getEncoder().encodeToString(big)}"}"""
        assertTrue(args.length > McpServer.MOST_BODY)
        val fine = tool("wv_clip", args)
        assertEquals(200, fine.status)
        assertEquals(4.0, kept().single().seconds, 0.0)
        grant = grant.copy(scopes = McpScope.FIRST)
        val length = "Content-Length: ${McpServer.MOST_BODY + 1}"
        assertEquals("HTTP/1.1 413", raw(head("POST /mcp", "Content-Type: application/json", length)).take(12))
        grant = grant.copy(scopes = setOf(McpScope.PROFILE_WRITE))
        assertEquals("再大就谁都不收了", "HTTP/1.1 413", raw(head("POST /mcp", "Content-Type: application/json", "Content-Length: ${McpServer.MORE_BODY + 1}")).take(12))
    }

    @Test fun twoBigOnesTakeTurns() {
        val args = """{"action":"upload","wavBase64":"${Base64.getEncoder().encodeToString(SoundKit.wav(SoundKit.hum(220.0, 2.0, 48_000), 48_000))}"}"""
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
        val replies = List(3) { pool.submit<Int> { tool("wv_clip", args).status } }.map { it.get(20, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(listOf(200, 200, 200), replies)
        assertEquals(3, kept().size)
    }
}
