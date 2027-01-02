/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.io.File
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-237：电脑传模型包过来。什么都不信：名字、扩展名、开头几个字节、大小、传到一半的权限。 */
class McpInboxTest {
    @get:Rule val folder = TemporaryFolder()
    private val zip = byteArrayOf(0x50, 0x4B, 3, 4) + ByteArray(2_000) { it.toByte() }
    private val pickle = byteArrayOf(0x80.toByte(), 2, 0x7D, 0x71) + ByteArray(500)
    private var clock = 1_000_000L
    private var room = Long.MAX_VALUE
    private val home get() = File(folder.root, "box")
    private val inbox = McpInbox({ File(folder.root, "box") }, { clock }, space = { room })

    private val desk = FakeDesk()
    private val log = McpLog()
    private val key = McpKey.fresh()
    private val pace = McpPace(200, 200) { System.nanoTime() / 1_000_000 }

    @Volatile private var grant = McpGrant(open = true, epoch = "e1", scopes = setOf(McpScope.MODELS))
    private val server = McpServer(McpReach.LOCAL, key, McpProtocol(desk, { grant }, pace, log), McpFiles(desk, { grant }, pace, log), log)

    @Before fun open() {
        server.open(0)
    }

    @After fun shut() {
        server.close()
        desk.room.ops.drop("单测完了")
    }

    private fun put(name: String, bytes: ByteArray) = inbox.take(name, bytes.size.toLong()) { it.write(bytes) }
    private fun no(name: String, bytes: ByteArray = zip): McpNo = assertThrows(name, McpNo::class.java) { put(name, bytes) }
    private fun left() = home.list().orEmpty().toList()

    private fun post(name: String?, body: ByteArray, type: String = "application/octet-stream"): Pair<Int, Map<*, *>> {
        val path = McpFiles.MODELS + name?.let { "?name=" + URLEncoder.encode(it, "UTF-8") }.orEmpty()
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

    @Test fun aPackIsKeptUnderANameOfOurOwn() {
        val one = put(" 御姐.pth ", zip)
        assertEquals("御姐.pth", one.name)
        assertArrayEquals(zip, one.file.readBytes())
        assertEquals("手机上的文件名和对方说的没有关系", "${one.id}.pth", one.file.name)
        assertEquals(mapOf("uploadId" to one.id, "name" to "御姐.pth", "bytes" to zip.size.toLong()), one.face())
        assertEquals("老写法的 .pth 不是压缩包，也认", pickle.size.toLong(), put("老的.PTH", pickle).bytes)
        assertEquals("zip", put("一包.zip", zip).file.extension)
    }

    @Test fun namesThatPointElsewhereAreTurnedAway() {
        for (bad in listOf("../a.pth", "a/b.pth", "a\\b.pth", "C:a.pth", "..pth", "a..b.pth", ".pth", ".隐藏.pth", " .zip", "a.pth\u0000.zip", "a\u202Ehtp.pth", "a.index", "a.exe", "a.pth.exe", "pth", "", "鲸".repeat(97) + ".pth")) {
            assertEquals(bad, McpNo.ARGUMENT, no(bad).code)
        }
        assertEquals("连文件夹都没建", emptyList<String>(), left())
    }

    /** 不是模型的，开头四个字节一到就停，不等后面几百兆。 */
    @Test fun whatIsNotAModelIsStoppedAtTheFirstBytes() {
        var asked = 0
        val no = assertThrows(McpNo::class.java) {
            inbox.take("网页.pth", null) { out ->
                for (b in "<!DOCTYPE html>".toByteArray()) { asked++; out.write(b.toInt()) }
            }
        }
        assertEquals(McpNo.ARGUMENT to 4, no.code to asked)
        assertEquals(McpNo.ARGUMENT, no("其实是裸的 pickle.zip", pickle).code)
        assertTrue("认得出是别家引擎的，直接说是什么", "GPT-SoVITS" in no("甲.pth", "08".toByteArray() + byteArrayOf(3, 4) + ByteArray(50)).say)
        for (short in listOf(ByteArray(0), byteArrayOf(0x50, 0x4B, 3))) assertEquals(McpNo.ARGUMENT, no("短.zip", short).code)
        assertEquals("一点都不留", emptyList<String>(), left())
    }

    @Test fun brokenOffHalfwayLeavesNothing() {
        assertThrows(HttpTrouble::class.java) { inbox.take("甲.pth", null) { it.write(zip); throw HttpTrouble(400, "没发完就断了") } }
        assertEquals(McpNo.CLOSED, assertThrows(McpNo::class.java) { inbox.take("甲.pth", null) { it.write(zip); throw McpNo(McpNo.CLOSED, "断开了") } }.code)
        assertEquals(emptyList<String>(), left())
    }

    @Test fun roomIsCheckedFirst() {
        room = 200L * 1024 * 1024
        assertEquals("没说多大的，按最大的算", McpNo.CANNOT, assertThrows(McpNo::class.java) { inbox.take("甲.pth", null) { it.write(zip) } }.code)
        assertEquals(McpNo.CANNOT, assertThrows(McpNo::class.java) { inbox.take("甲.pth", 100L * 1024 * 1024) { it.write(zip) } }.code)
        assertEquals("装得下的照收", zip.size.toLong(), put("甲.pth", zip).bytes)
    }

    @Test fun oldPacksMakeWayButNotTheOneBeingInstalled() {
        val first = put("一.pth", zip)
        inbox.hold(first.id)
        val (second, third, fourth) = listOf("二", "三", "四").map { put("$it.pth", zip) }
        assertEquals("正在装的那个不算在内，也不清", listOf(first, third, fourth), listOf(first, second, third, fourth).filter { it.file.isFile })
        assertEquals(McpNo.MISSING, assertThrows(McpNo::class.java) { inbox.find(second.id) }.code)
        clock += McpInbox.KEEP_MS + 1
        assertEquals("放久了的不作数", McpNo.MISSING, assertThrows(McpNo::class.java) { inbox.find(third.id) }.code)
        assertEquals(first, inbox.find(first.id))
        inbox.release(first.id, used = true)
        assertFalse("装上了，原来的包不用留", first.file.exists())
        inbox.tidy()
        assertEquals(emptyList<String>(), left())
    }

    @Test fun aPackThatFailedCanBeTriedAgain() {
        val one = put("一.pth", zip)
        inbox.hold(one.id)
        inbox.release(one.id, used = false)
        assertEquals(one, inbox.find(one.id))
        inbox.clear()
        assertEquals("连接断开，没装的都不留", emptyList<String>(), left())
    }

    @Test fun aPackBeingInstalledGoesOnceItIsLetGo() {
        val one = put("一.pth", zip)
        inbox.hold(one.id)
        inbox.clear()
        assertTrue("断开时正在装的先不动", one.file.isFile)
        inbox.release(one.id, used = false)
        assertEquals("停下来了，没装上也不留", emptyList<String>(), left())
        assertEquals(McpNo.MISSING, assertThrows(McpNo::class.java) { inbox.find(one.id) }.code)
        val two = put("二.pth", zip)
        inbox.hold(two.id)
        inbox.release(two.id, used = false)
        assertEquals("只管断开时的那一个", two, inbox.find(two.id))
    }

    @Test fun aPackThatArrivesAfterTheLineDroppedIsNotKept() {
        val no = assertThrows(McpNo::class.java) { inbox.take("甲.pth", null) { it.write(zip); inbox.clear() } }
        assertEquals(McpNo.CLOSED, no.code)
        assertEquals(emptyList<String>(), left())
        assertEquals("重新连上以后照收", zip.size.toLong(), put("甲.pth", zip).bytes)
    }

    /** 上次中途被杀掉留下的，重开时清掉；不知道编号，谁也问不到。 */
    @Test fun leftoversFromLastTimeAreSweptAway() {
        put("一.pth", zip)
        File(home, "u_旧的.part").writeBytes(zip)
        val again = McpInbox({ home }, { clock }, space = { room })
        again.tidy()
        assertEquals(emptyList<String>(), left())
    }

    @Test fun theAddressTakesAPack() {
        val (status, said) = post("御姐.pth", zip)
        assertEquals(said.toString(), 200, status)
        val id = said["uploadId"] as String
        assertArrayEquals(zip, desk.room.inbox.find(id).file.readBytes())
        assertEquals("收下了模型「御姐.pth」，还没有装", log.look.value.entries.first().say)
        assertEquals("收下不等于装上", 0, desk.phone.asked.size)
        assertEquals(400, post("../../御姐.pth", zip).first)
        assertEquals(400, post("御姐.pth", "MZ 不是模型".toByteArray()).first)
        assertEquals(400, post(null, zip).first)
        assertEquals(415, post("御姐.pth", zip, "text/html").first)
        assertEquals("HTTP/1.1 405", raw(listOf("GET ${McpFiles.MODELS}?name=a.pth HTTP/1.1")).take(12))
    }

    @Test fun tooBigIsSaidBeforeAnythingIsSent() {
        val said = raw(listOf("POST ${McpFiles.MODELS}?name=a.pth HTTP/1.1", "Content-Type: application/octet-stream", "Content-Length: ${McpInbox.MOST_BYTES + 1L}"))
        assertEquals("HTTP/1.1 413", said.take(12))
    }

    @Test fun noPackWithoutThePermission() {
        grant = grant.copy(scopes = McpScope.entries.toSet() - McpScope.MODELS)
        assertEquals(403, post("御姐.pth", zip).first)
        assertEquals(McpOutcome.DENIED, log.look.value.entries.first().outcome)
        assertNull(File(desk.home, "mcp_inbox").list()?.firstOrNull())
    }

    @Test fun aPermissionTakenBackHalfwayCounts() {
        val said = raw(listOf("POST ${McpFiles.MODELS}?name=a.pth HTTP/1.1", "Content-Type: application/zip", "Content-Length: ${zip.size}"), zip) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (log.look.value.client == null && System.nanoTime() < end) Thread.sleep(2)
            grant = grant.copy(epoch = "e2")
        }
        assertEquals("传到一半收回了权限", "HTTP/1.1 403", said.take(12))
        assertNull(File(desk.home, "mcp_inbox").list()?.firstOrNull())
    }

    /** 正在装一个的时候，不再往手机里塞几百兆。 */
    @Test fun noPackWhileOneIsBeingInstalled() {
        val op = desk.room.ops.start("甲") { op ->
            while (!op.cancel.get()) Thread.sleep(2)
            throw McpNo(McpNo.CLOSED, "停了")
        }
        assertEquals(409, post("御姐.pth", zip).first)
        op.stop("单测")
        assertEquals(OpState.CANCELLED, op.await(5_000).state)
        assertEquals(200, post("御姐.pth", zip).first)
    }
}
