/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.ownvoice.Seal
import com.rvc.app.rack.MemoryPrefs
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-234：真的开一个端口，从外面连进来。只用本机回环地址。 */
class McpHostTest {
    @get:Rule val folder = TemporaryFolder()

    /** 钥匙在内存里：换一个实例就是换了一把，旧的打不开。 */
    private class TestSeal(private val key: Byte = 0x5A) : Seal {
        var broken = false
        override fun close(plain: ByteArray, label: ByteArray): Seal.Box {
            check(!broken) { "钥匙库坏了" }
            return Seal.Box(ByteArray(12) { 1 }, ByteArray(plain.size) { (plain[it].toInt() xor key.toInt()).toByte() } + key)
        }

        override fun open(box: Seal.Box, label: ByteArray): ByteArray {
            if (box.sealed.last() != key) throw AEADBadTagException()
            return ByteArray(box.sealed.size - 1) { (box.sealed[it].toInt() xor key.toInt()).toByte() }
        }

        override fun forget() = Unit
    }

    private val prefs = MemoryPrefs()
    private val seal = TestSeal()
    private val desk = FakeDesk()
    private var host = make()

    private fun make(with: Seal = seal) = McpHost(prefs, McpVault({ File(folder.root, "box") }, with), desk)

    /** 占住一个本来空着、又允许用的端口。 */
    private fun taken(): ServerSocket {
        while (true) {
            val door = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            if (McpPort.trouble(door.localPort) == null) return door
            door.close()
        }
    }

    /** 挑一个现在空着的端口。 */
    private fun free(): Int = taken().use { it.localPort }

    private fun opened(): McpHost = host.also {
        assertNull(it.port(free()))
        assertTrue(it.look.value.trouble, it.open())
    }

    private class Reply(val status: Int, val text: String, val heads: Map<String?, List<String>>)

    private fun send(body: String, key: String? = host.key().secret, path: String = "/mcp", method: String = "POST", type: String = "application/json", heads: Map<String, String> = emptyMap()): Reply {
        val to = URI("http://127.0.0.1:${host.look.value.port}$path").toURL().openConnection() as HttpURLConnection
        to.connectTimeout = 5_000
        to.readTimeout = 10_000
        to.requestMethod = method
        if (key != null) to.setRequestProperty("Authorization", "Bearer $key")
        to.setRequestProperty("Content-Type", type)
        to.setRequestProperty("Accept", "application/json, text/event-stream")
        heads.forEach { (name, value) -> to.setRequestProperty(name, value) }
        if (method == "POST") {
            to.doOutput = true
            to.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val status = to.responseCode
        val text = (if (status < 400) to.inputStream else to.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
        return Reply(status, text, to.headerFields)
    }

    /** 原样发一段字节过去，能改浏览器和系统库不让改的那几个头。 */
    private fun raw(text: String): String = Socket().use { to ->
        to.connect(InetSocketAddress("127.0.0.1", host.look.value.port), 5_000)
        to.soTimeout = 10_000
        to.getOutputStream().write(text.toByteArray(Charsets.UTF_8))
        to.getInputStream().readBytes().toString(Charsets.UTF_8)
    }

    private val ping = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""

    @After fun shut() = host.close()

    @Test fun itIsClosedUntilAskedAndAfterARestart() {
        assertFalse(host.look.value.on)
        opened()
        assertEquals(200, send(ping).status)
        val port = host.look.value.port
        host.close()
        assertFalse(host.look.value.on)
        assertThrows(java.net.ConnectException::class.java) { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 2_000) } }
        host = make()
        assertFalse("开着没有从不记下来", host.look.value.on)
        assertEquals("端口记得住", port, host.look.value.port)
    }

    @Test fun aWholeConversationOverTheWire() {
        opened()
        val hello = send("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"单测","version":"1"}}}""")
        assertEquals(200, hello.status)
        assertEquals(listOf("application/json"), hello.heads["Content-Type"])
        assertEquals(202, send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""").status)
        assertTrue("wv_rack_apply" in send("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""").text)
        val moved = send("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"wv_tuning_set","arguments":{"pitch":9}}}""")
        assertEquals(200, moved.status)
        assertEquals(9, desk.phone.tuning.pitch)
        assertEquals("单测", host.log.look.value.client)
    }

    @Test fun withoutTheRightKeyNothingIsSaid() {
        opened()
        for (key in listOf(null, "", "nope", McpKey.fresh().secret)) {
            val no = send("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""", key)
            assertEquals(401, no.status)
            assertTrue(no.heads["WWW-Authenticate"].orEmpty().single().startsWith("Bearer"))
            assertFalse("wv_" in no.text)
        }
        assertEquals("连有没有这个地址也不说", 401, send(ping, null, path = "/admin").status)
        assertEquals(5, host.log.look.value.turnedAway)
        assertNull(host.log.look.value.client)
    }

    @Test fun everythingButAPlainPostIsTurnedAway() {
        opened()
        assertEquals(404, send(ping, path = "/").status)
        val get = send("", method = "GET")
        assertEquals(405, get.status)
        assertEquals(listOf("POST"), get.heads["Allow"])
        assertEquals(405, send("", method = "DELETE").status)
        assertEquals(415, send(ping, type = "text/plain").status)
        assertEquals(415, send(ping, heads = mapOf("Content-Encoding" to "gzip")).status)
        assertEquals(406, send(ping, heads = mapOf("Accept" to "text/html")).status)
        assertEquals(413, send("x".repeat(McpServer.MOST_BODY + 1)).status)
        assertEquals(200, send("""{"jsonrpc":"2.0","id":1,"method":"ping","params":{"x":"${"鲸".repeat(20_000)}"}}""").status)
    }

    /** 有对的配对码也不行：网页发来的请求，不是用户自己的助手。 */
    @Test fun aWebPageIsTurnedAwayEvenWithTheKey() {
        opened()
        fun post(extra: String, name: String = "127.0.0.1") = raw("POST /mcp HTTP/1.1\r\nHost: $name\r\n${extra}Authorization: Bearer ${host.key().secret}\r\nContent-Type: application/json\r\nContent-Length: ${ping.length}\r\n\r\n$ping").substringBefore("\r\n")
        assertEquals("HTTP/1.1 200 OK", post(""))
        assertEquals("HTTP/1.1 200 OK", post("Origin: http://localhost:5173\r\n"))
        assertEquals("HTTP/1.1 403 Forbidden", post("Origin: https://evil.example\r\n"))
        assertEquals("HTTP/1.1 403 Forbidden", post("", name = "evil.example"))
        assertEquals("HTTP/1.1 400 Bad Request", raw("你好\r\n\r\n").substringBefore("\r\n"))
    }

    @Test fun aNewKeyEndsTheOldOne() {
        opened()
        val old = host.key().secret
        host.renew()
        assertNotEquals(old, host.key().secret)
        assertEquals(401, send(ping, old).status)
        assertEquals(200, send(ping).status)
        assertTrue(host.look.value.on)
    }

    /** 换配对码是关了门在同一个端口马上再开：旧门要真的放手，新门才开得起来。 */
    @Test fun theSamePortOpensAgainAtOnceEveryTime() {
        opened()
        val port = host.look.value.port
        repeat(60) { n ->
            host.renew()
            assertNull("第 ${n + 1} 次", host.look.value.trouble)
            assertTrue(host.look.value.on)
        }
        assertEquals(port, host.look.value.port)
        assertEquals(200, send(ping).status)
    }

    @Test fun theKeyOutlivesTheAppButNotItsLock() {
        val first = host.key().secret
        assertFalse("从不明文写盘", File(folder.root, "box").walk().filter { it.isFile }.any { first in it.readText(Charsets.ISO_8859_1) })
        assertEquals(first, make().key().secret)
        assertNotEquals("钥匙没了就换新的", first, make(TestSeal(0x33)).key().secret)
    }

    @Test fun aKeyThatCannotBeKeptStillWorksToday() {
        val first = host.key().secret
        assertTrue(host.look.value.kept)
        seal.broken = true
        host.renew()
        assertFalse(host.look.value.kept)
        assertNotEquals(first, host.key().secret)
        seal.broken = false
        assertNotEquals("作废了的那把不会再活过来", first, make().key().secret)
    }

    @Test fun aTakenPortIsReportedNotStolen() {
        taken().use { other ->
            assertNull(host.port(other.localPort))
            assertFalse(host.open())
            assertFalse(host.look.value.on)
            assertNotNull(host.look.value.trouble)
        }
        opened()
        assertNull(host.look.value.trouble)
    }

    @Test fun changingThePortMovesTheDoor() {
        opened()
        val before = host.look.value.port
        assertNotNull(host.port(45_158))
        assertEquals("不能用的端口不改", before, host.look.value.port)
        assertNull(host.port(free()))
        assertEquals(200, send(ping).status)
        assertThrows(java.net.ConnectException::class.java) { Socket().use { it.connect(InetSocketAddress("127.0.0.1", before), 2_000) } }
    }

    @Test fun takingAPermissionBackCountsAtOnce() {
        opened()
        val move = """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"wv_tuning_set","arguments":{"pitch":9}}}"""
        // 这一件已经在排队了，用户这时收回权限。
        desk.before = { desk.before = {}; host.allow(McpScope.VOICE, false) }
        assertTrue(""""code\":\"disconnected""" in send(move).text)
        assertTrue("permission_denied" in send(move).text)
        assertEquals(0, desk.phone.tuning.pitch)
        assertFalse("关掉再开也记得", McpScope.VOICE in make().look.value.scopes)
        McpScope.entries.forEach { host.allow(it, false) }
        assertEquals("一样都不给也记得住，不会变回默认", emptySet<McpScope>(), make().look.value.scopes)
    }

    /** 「开始变声」还在排队，这时急停来了：停了就是停了，排着的那件不能又把它打开。之后再叫的照做。 */
    @Test fun aStartWaitingInLineDiesWithTheStop() {
        opened()
        host.allow(McpScope.ENGINE, true)
        fun tool(name: String, args: String) = send("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"$name","arguments":$args}}""").text
        desk.before = { desk.before = {}; assertTrue("silent" in tool(McpTools.STOP, "{}")) }
        assertTrue("disconnected" in tool("wv_engine_control", """{"running":true}"""))
        assertFalse(desk.phone.live)
        assertFalse("start" in desk.phone.did)
        assertFalse("disconnected" in tool("wv_engine_control", """{"running":true}"""))
        assertTrue(desk.phone.live)
    }

    /** 关了的门永远是关着的：旧门里的请求哪怕这时才轮到，也用不上新门的权限。 */
    @Test fun aClosedDoorNeverOpensAgain() {
        var n = 0
        val old = McpPass(McpScope.entries.toSet()) { "e${n++}" }
        val rules = McpProtocol(desk, old::grant, McpPace(9, 1) { 0L }, McpLog(), old::cut)
        fun ask() = rules.answer(HttpHead("POST", "/mcp", emptyList()), """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"wv_tuning_set","arguments":{"pitch":9}}}""".toByteArray()).text
        assertFalse("disconnected" in ask())
        old.shut()
        old.cut()
        old.allow(McpScope.entries.toSet())
        desk.phone.did.clear()
        assertTrue("disconnected" in ask())
        assertEquals(emptyList<String>(), desk.phone.did)
    }

    /** 收了个开头就不收了、也不走：到点挂断，把位置让出来。 */
    @Test fun whoeverStopsListeningIsHungUpOn() {
        repeat(20_000) { desk.phone.shelf += PhoneShelfItem(PhoneVoice("v$it", "音色", pitched = true, indexed = true), 40_000, null, null, null) }
        val key = McpKey.fresh()
        val log = McpLog()
        val all = McpGrant(open = true, epoch = "e1", scopes = McpScope.entries.toSet())
        val server = McpServer(McpReach.LOCAL, key, McpProtocol(desk, { all }, McpPace(9, 1) { 0L }, log), McpFiles(desk, { all }, McpPace(9, 1) { 0L }, log), log, sendMs = 300)
        server.open(0)
        try {
            Socket().use { to ->
                to.receiveBufferSize = 4_096
                to.connect(InetSocketAddress("127.0.0.1", server.port), 5_000)
                to.soTimeout = 20_000
                val ask = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"wv_catalog"}}"""
                to.getOutputStream().write("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer ${key.secret}\r\nContent-Type: application/json\r\nContent-Length: ${ask.length}\r\n\r\n$ask".toByteArray())
                val got = ByteArrayOutputStream()
                got.write(to.getInputStream().read())
                Thread.sleep(1_500)
                try {
                    to.getInputStream().copyTo(got)
                } catch (_: IOException) {
                    // 被挂断时，有的系统报断开，有的只是没有下文。
                }
                val (head, body) = got.toString("ISO-8859-1").split("\r\n\r\n", limit = 2)
                val promised = head.substringAfter("Content-Length: ").substringBefore("\r\n").toInt()
                assertTrue("说好 $promised，收到 ${body.length}", body.length < promised)
            }
        } finally {
            server.close()
        }
    }

    @Test fun oneSwitchOnThePhoneTurnsBothHalves() {
        host.allow(McpScope.PROFILE_READ, true)
        assertEquals(McpScope.FIRST + McpScope.PROFILE_READ + McpScope.PROFILE_WRITE, make().look.value.scopes)
        host.allow(McpScope.PROFILE_WRITE, false)
        assertEquals(McpScope.FIRST, make().look.value.scopes)
    }

    /** 关门、收回权限，正在跑的试变声都要停，不在背后继续占着引擎。 */
    @Test fun closingStopsATrialThatIsStillRunning() {
        for (end in listOf<() -> Unit>({ host.close() }, { host.allow(McpScope.OFFLINE, false) })) {
            opened()
            val job = desk.room.bench.start("单测") { job ->
                while (!job.cancel.get()) Thread.sleep(2)
                throw McpStudio.stopped()
            }
            end()
            assertEquals(McpNo.CLOSED, (job.await(5_000)?.exceptionOrNull() as McpNo).code)
        }
    }

    /** 占着连接不说话的再多，也只占这么多；后来的当场说忙。 */
    @Test fun idleConnectionsCannotPileUp() {
        opened()
        val idle = List(McpServer.MOST_AT_ONCE) { Socket("127.0.0.1", host.look.value.port) }
        try {
            // 前面几条要先被接进来。
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var said = ""
            while ("503" !in said && System.nanoTime() < until) {
                said = Socket("127.0.0.1", host.look.value.port).use { late ->
                    late.soTimeout = 300
                    try {
                        late.getInputStream().readBytes().toString(Charsets.UTF_8)
                    } catch (_: SocketTimeoutException) {
                        ""
                    }
                }
            }
            assertTrue(said, said.startsWith("HTTP/1.1 503 "))
        } finally {
            idle.forEach { it.close() }
        }
    }

    @Test fun closingCutsOffWhoeverIsStillTalking() {
        opened()
        val inside = CountDownLatch(1)
        val go = CountDownLatch(1)
        desk.before = { inside.countDown(); go.await(5, TimeUnit.SECONDS) }
        val other = Executors.newSingleThreadExecutor()
        val reply = other.submit<Boolean> { runCatching { send("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"wv_rack_apply","arguments":{"master":true}}}""") }.isFailure }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        host.close()
        go.countDown()
        assertTrue("连接断了", reply.get(5, TimeUnit.SECONDS))
        // 等那一件真的轮完，再看它做了没有。
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (host.log.look.value.entries.isEmpty() && System.nanoTime() < until) Thread.sleep(10)
        assertEquals(McpOutcome.FAILED, host.log.look.value.entries.single().outcome)
        assertEquals("轮到它时已经关了，不做", emptyList<String>(), desk.phone.did)
        other.shutdown()
    }

    @Test fun manyAtOnceAllGetTheirOwnAnswer() {
        opened()
        val pool = Executors.newFixedThreadPool(4)
        val replies = (1..18).map { n -> pool.submit<Pair<Int, String>> { n to send("""{"jsonrpc":"2.0","id":$n,"method":"ping"}""").text } }.map { it.get(20, TimeUnit.SECONDS) }
        pool.shutdown()
        replies.forEach { (n, text) -> assertEquals("""{"jsonrpc":"2.0","id":$n,"result":{}}""", text) }
    }

    @Test fun theConfigWorksAsPasted() {
        opened()
        val card = McpJson.read(McpCard.config("127.0.0.1", host.look.value.port, host.key())) as Map<*, *>
        val mine = (card["mcpServers"] as Map<*, *>)["whalevc"] as Map<*, *>
        assertEquals("http://127.0.0.1:${host.look.value.port}/mcp", mine["url"])
        assertEquals(200, send(ping, null, heads = mapOf("Authorization" to (mine["headers"] as Map<*, *>)["Authorization"] as String)).status)
    }

    /** 主线程太忙、没轮到的，说过「没做」就真的不做。 */
    @Test fun aTurnGivenUpNeverHappensLater() {
        val queue = ArrayList<Runnable>()
        var done = 0
        val no = assertThrows(McpNo::class.java) { McpTurn(waitMs = 20) { queue.add(it) }.take { done++ } }
        assertEquals(McpNo.BUSY, no.code)
        queue.single().run()
        assertEquals(0, done)
        assertEquals(3, McpTurn { it.run(); true }.take { 3 })
        assertEquals("里面抛的原样到外面", McpNo.MISSING, assertThrows(McpNo::class.java) { McpTurn { it.run(); true }.take { throw McpNo(McpNo.MISSING, "没有") } }.code)
        assertEquals(McpNo.AWAY, assertThrows(McpNo::class.java) { McpTurn { false }.take { 1 } }.code)
    }
}
