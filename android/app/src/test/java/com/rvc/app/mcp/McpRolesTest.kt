/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.net.HttpURLConnection
import java.net.Socket
import java.net.URI
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** T-237：改音色的名字和头像。工具和上传地址各走一遍。 */
class McpRolesTest {
    private val desk = FakeDesk()
    private val phone = desk.phone
    private val log = McpLog()
    private val key = McpKey.fresh()
    private val pace = McpPace(200, 200) { System.nanoTime() / 1_000_000 }

    @Volatile private var grant = McpGrant(open = true, epoch = "e1", scopes = setOf(McpScope.ROLES))
    private val server = McpServer(McpReach.LOCAL, key, McpProtocol(desk, { grant }, pace, log), McpFiles(desk, { grant }, pace, log), log)
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(40) { it.toByte() }

    @Before fun open() {
        server.open(0)
    }

    @After fun shut() {
        server.close()
    }

    private fun call(args: String): Map<*, *> {
        val tool = checkNotNull(McpTools.named("wv_role_manage"))
        val done = tool.run(McpCall(desk, McpArgs(McpJson.read(args) as Map<*, *>), grant) { grant })
        val data = McpJson.read(McpJson.write(done.data)) as Map<*, *>
        assertEquals("回答和自己写的表对不上", emptyList<String>(), SchemaCheck.wrong(tool.card(grant.scopes)["outputSchema"] as Map<*, *>, data))
        return data
    }

    private fun refused(args: String): McpNo = assertThrows(McpNo::class.java) { call(args) }
    private fun base64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private fun post(path: String, body: ByteArray, type: String = "image/png"): Pair<Int, Map<*, *>> {
        val to = URI("http://127.0.0.1:${server.port}$path").toURL().openConnection() as HttpURLConnection
        to.connectTimeout = 5_000
        to.readTimeout = 20_000
        to.requestMethod = "POST"
        to.setRequestProperty("Authorization", "Bearer ${key.secret}")
        to.setRequestProperty("Content-Type", type)
        to.doOutput = true
        to.outputStream.use { it.write(body) }
        val status = to.responseCode
        val text = (if (status < 400) to.inputStream else to.errorStream).use { it.readBytes() }.toString(Charsets.UTF_8)
        return status to McpJson.read(text) as Map<*, *>
    }

    private fun raw(head: List<String>, body: ByteArray = ByteArray(0), between: () -> Unit = {}): String = Socket("127.0.0.1", server.port).use { to ->
        to.soTimeout = 10_000
        to.getOutputStream().write((head + listOf("Host: 127.0.0.1", "Authorization: Bearer ${key.secret}")).joinToString("\r\n", postfix = "\r\n\r\n").toByteArray())
        to.getOutputStream().flush()
        between()
        if (body.isNotEmpty()) to.getOutputStream().write(body)
        to.getOutputStream().flush()
        to.getInputStream().readBytes().toString(Charsets.UTF_8)
    }

    @Test fun aNameIsCheckedBeforeAnythingIsTouched() {
        assertEquals("全音域·御姐 2.0", McpRoles.name("  全音域·御姐 2.0  "))
        assertEquals("四十个字的正好可以", 40, McpRoles.name("鲸".repeat(40)).length)
        assertEquals("一个表情算一个字", "🐳".repeat(40), McpRoles.name("🐳".repeat(40)))
        assertEquals("👩\u200D🎤", McpRoles.name("👩\u200D🎤"))
        for (bad in listOf("", "   ", "鲸".repeat(41), "a/b", "a\\b", "../x", "两\n行", "a\u0000b", "a\u007Fb", "a\u202Eb", "a\u200Bb", "a\u2028b", "a\uD83D")) {
            assertEquals(bad, McpNo.ARGUMENT, assertThrows(bad, McpNo::class.java) { McpRoles.name(bad) }.code)
        }
    }

    @Test fun aVoiceGetsItsNewNameEverywhere() {
        val done = call("""{"action":"rename","roleId":"a","newName":" 全音域小鲸 "}""")
        assertEquals(mapOf("roleId" to "a", "name" to "全音域小鲸", "was" to "小鲸"), done)
        assertEquals("编号没变", listOf("a", "b"), phone.shelf().map { it.voice.id })
        assertEquals("全音域小鲸", phone.now().voice?.name)
        assertEquals("调音一点没动", FakePhone().tuning, phone.tuning)
        assertEquals(listOf("rename a"), phone.did)
    }

    @Test fun whatMakesNoSenseIsLeftAlone() {
        for (bad in listOf(
            """{"action":"rename","roleId":"a"}""", """{"action":"rename","newName":"甲"}""", """{"action":"delete","roleId":"a"}""",
            """{"action":"rename","roleId":"a","newName":"a/b"}""", """{"action":"set_avatar","roleId":"a"}""",
            """{"action":"set_avatar","roleId":"a","newName":"甲"}""", """{"action":"rename","roleId":"a","newName":"甲","imageBase64":"AAAA"}""",
            """{"action":"set_avatar","roleId":"a","imageBase64":"不是"}""", """{"action":"set_avatar","roleId":"a","path":"/sdcard/a.png"}""",
        )) assertEquals(bad, McpNo.ARGUMENT, refused(bad).code)
        assertEquals(McpNo.MISSING, refused("""{"action":"rename","roleId":"没有","newName":"甲"}""").code)
        phone.makeoverRefusal = "不在鲸变自己的目录里"
        assertEquals(McpNo.CANNOT, refused("""{"action":"rename","roleId":"a","newName":"甲"}""").code)
        assertEquals("动不了就说动不了，不说成本来就没有头像", McpNo.CANNOT, refused("""{"action":"clear_avatar","roleId":"a"}""").code)
        assertEquals(emptyList<String>(), phone.did)
    }

    @Test fun aPictureGoesOnAndComesOff() {
        val on = call("""{"action":"set_avatar","roleId":"b","imageBase64":"${base64(png)}"}""")
        assertEquals(mapOf("roleId" to "b", "name" to "平声", "customAvatar" to true), on)
        assertArrayEquals("一个字节都没变地交给手机去裁", png, phone.faces["b"])
        assertEquals(false, call("""{"action":"clear_avatar","roleId":"b"}""")["customAvatar"])
        assertNull(phone.faces["b"])
        assertEquals("再去一次也不算错", false, call("""{"action":"clear_avatar","roleId":"b"}""")["customAvatar"])
    }

    /** 改了后缀的网页、脚本、动图，都不交给系统去解。 */
    @Test fun onlyRealPicturesReachThePhone() {
        val odd = listOf("<svg onload=x>".toByteArray(), "GIF89a......".toByteArray(), ByteArray(64), "RIFF....WAVEfmt ".toByteArray(), png.copyOf(4), ByteArray(0))
        for (bytes in odd) {
            assertEquals(McpNo.ARGUMENT, refused("""{"action":"set_avatar","roleId":"a","imageBase64":"${base64(bytes)}"}""").code)
            assertEquals(400, post("${McpFiles.AVATARS}?roleId=a", bytes).first)
        }
        assertEquals(emptyList<String>(), phone.did)
    }

    @Test fun aBigPictureHasItsOwnAddress() {
        val big = png + ByteArray(4 * 1024 * 1024)
        val (status, said) = post("${McpFiles.AVATARS}?roleId=a", big)
        assertEquals(said.toString(), 200, status)
        assertEquals(mapOf("roleId" to "a", "name" to "小鲸", "customAvatar" to true), said)
        assertArrayEquals(big, phone.faces["a"])
        assertEquals("给「小鲸」换了头像", log.look.value.entries.first().say)
        assertEquals("塞在参数里的只收 3 MB", McpNo.ARGUMENT, refused("""{"action":"set_avatar","roleId":"a","imageBase64":"${base64(png + ByteArray(3 * 1024 * 1024 - 48 + 1))}"}""").code)
        assertEquals("HTTP/1.1 413", raw(listOf("POST ${McpFiles.AVATARS}?roleId=a HTTP/1.1", "Content-Type: image/png", "Content-Length: ${McpRoles.MOST_PICTURE + 1}")).take(12))
    }

    @Test fun theAddressSaysWhatItWants() {
        assertEquals(415, post("${McpFiles.AVATARS}?roleId=a", png, "image/gif").first)
        assertEquals(400, post(McpFiles.AVATARS, png).first)
        assertEquals(404, post("${McpFiles.AVATARS}?roleId=..%2F..%2Fa", png).first)
        assertEquals("HTTP/1.1 405", raw(listOf("GET ${McpFiles.AVATARS}?roleId=a HTTP/1.1")).take(12))
        assertEquals(0, phone.faces.size)
    }

    @Test fun nothingWithoutItsOwnPermission() {
        assertFalse("默认不给", McpScope.ROLES in McpScope.FIRST)
        grant = grant.copy(scopes = McpScope.entries.toSet() - McpScope.ROLES)
        assertFalse(checkNotNull(McpTools.named("wv_role_manage")).seenWith(grant.scopes))
        assertEquals(McpNo.DENIED, refused("""{"action":"rename","roleId":"a","newName":"甲"}""").code)
        assertEquals(403, post("${McpFiles.AVATARS}?roleId=a", png).first)
        assertEquals(McpOutcome.DENIED, log.look.value.entries.first().outcome)
        grant = grant.copy(scopes = setOf(McpScope.ROLES))
        assertEquals("反过来，改名字的权限也碰不到录音", 403, post(McpFiles.CLIPS, png, "audio/wav").first)
        assertEquals(emptyList<String>(), phone.did)
    }

    @Test fun aPermissionTakenBackHalfwayCounts() {
        val said = raw(listOf("POST ${McpFiles.AVATARS}?roleId=a HTTP/1.1", "Content-Type: image/png", "Content-Length: ${png.size}"), png) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (log.look.value.client == null && System.nanoTime() < end) Thread.sleep(2)
            grant = grant.copy(epoch = "e2")
        }
        assertEquals("HTTP/1.1 403", said.take(12))
        assertTrue(phone.faces.isEmpty())
    }
}
