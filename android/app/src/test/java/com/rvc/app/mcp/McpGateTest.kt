/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.net.InetAddress
import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-234：谁能进来。配对码、来处、端口、问得多快，各是各的一关。 */
class McpGateTest {
    private fun ip(text: String) = InetAddress.getByName(text)

    @Test fun onlyTheWholeKeyOpens() {
        val key = McpKey.fresh()
        assertTrue(key.opens("Bearer ${key.secret}"))
        assertTrue("方案名不分大小写", key.opens("bearer ${key.secret}"))
        for (bad in listOf(null, "", "Bearer", "Bearer ", key.secret, "Basic ${key.secret}", "Bearer ${key.secret}x", "Bearer ${key.secret.dropLast(1)}", "Bearer ${key.secret.lowercase()}", "Bearer ${McpKey.fresh().secret}")) {
            assertFalse("不该放行：${bad?.take(12)}", key.opens(bad))
        }
    }

    @Test fun aKeyIsLongRandomAndNeverPrinted() {
        val many = List(200) { McpKey.fresh(SecureRandom()).secret }
        assertEquals("没有一个重样", 200, many.toSet().size)
        assertTrue("32 个随机字节", many.all { it.length == McpKey.PREFIX.length + 43 })
        val key = McpKey(many[0])
        assertFalse(key.secret in "$key" || key.secret.drop(4).take(8) in key.masked)
        assertEquals(key.secret, McpKey.restore(key.secret)?.secret)
        assertNull("存坏了的不当真", McpKey.restore(key.secret.dropLast(1)))
        assertNull(McpKey.restore(""))
    }

    @Test fun portsInUseElsewhereAreNeverOffered() {
        assertNull(McpPort.trouble(McpPort.DEFAULT))
        for (bad in listOf(null, 0, 80, 1_023, 45_157, 45_158, 65_536, -1)) assertNotNull("$bad", McpPort.trouble(bad))
        assertEquals("存着的端口不能用了就回到默认", McpPort.DEFAULT, McpPort.usable(45_157))
        assertEquals(50_000, McpPort.usable(50_000))
    }

    @Test fun thisPhoneOnlyMeansThisPhoneOnly() {
        assertTrue(McpDoor.lets(McpReach.LOCAL, ip("127.0.0.1"), null))
        assertTrue(McpDoor.lets(McpReach.LOCAL, ip("::1"), null))
        for (peer in listOf("192.168.1.5", "10.0.0.2", "8.8.8.8", "fe80::1")) assertFalse(peer, McpDoor.lets(McpReach.LOCAL, ip(peer), "wlan0"))
    }

    /** 运营商给手机的常是 10 开头的地址，光看地址会把整个小区的人当成自己人。 */
    @Test fun theLocalNetworkIsNotTheWorldAndNotTheCarrier() {
        for (peer in listOf("192.168.1.5", "10.0.0.2", "172.16.3.4", "169.254.1.1", "fe80::1", "fd00::5")) assertTrue(peer, McpDoor.lets(McpReach.LAN, ip(peer), "wlan0"))
        for (peer in listOf("8.8.8.8", "172.32.0.1", "100.64.0.1", "2001:db8::1")) assertFalse(peer, McpDoor.lets(McpReach.LAN, ip(peer), "wlan0"))
        for (card in listOf("rmnet_data0", "ccmni1", "v4-rmnet_data2", "clat4", null)) assertFalse("$card", McpDoor.lets(McpReach.LAN, ip("10.0.0.2"), card))
        assertTrue("自己连自己总是可以", McpDoor.lets(McpReach.LAN, ip("127.0.0.1"), null))
    }

    /** 别人的网页把自己的域名指到这台手机上：Host 里写的还是那个域名。 */
    @Test fun webPagesCannotReachIn() {
        for (host in listOf("127.0.0.1:45210", "localhost", "LOCALHOST:1", "192.168.1.5:45210", "[::1]:45210", "[fe80::1]:45210")) assertTrue(host, McpDoor.hostFine(host))
        for (host in listOf(null, "", "evil.example", "evil.example:45210", "127.0.0.1.evil.example", "localhost.evil.example", "256.1.1.1", "1.2.3", "127.0.0.1:x", "127.0.0.1:1:2", "[::1", "[evil]")) assertFalse("$host", McpDoor.hostFine(host))
        for (origin in listOf(null, "http://localhost:6274", "http://127.0.0.1", "https://[::1]:8080")) assertTrue("$origin", McpDoor.originFine(origin))
        for (origin in listOf("null", "https://evil.example", "http://localhost.evil.example", "file://", "http://192.168.1.5", "chrome-extension://abc", "http://127.0.0.1@evil.example", "%%")) assertFalse(origin, McpDoor.originFine(origin))
    }

    @Test fun askingTooFastHasToWait() {
        var now = 0L
        val pace = McpPace(burst = 3, perSecond = 2) { now }
        assertEquals(listOf(true, true, true, false), List(4) { pace.take() })
        now = 499
        assertFalse(pace.take())
        now = 501
        assertEquals(listOf(true, false), List(2) { pace.take() })
        now = 60_000
        assertEquals("歇得再久也只攒这么多", listOf(true, true, true, false), List(4) { pace.take() })
        now = 0
        assertFalse("时钟往回走也不白送", pace.take())
    }

    @Test fun whatCanHurtIsNotGivenAway() {
        assertEquals("开麦克风、收录音、动档案、下载音色、改音色的样子，都要用户自己打开", setOf(McpScope.ENGINE, McpScope.OFFLINE, McpScope.PROFILE_READ, McpScope.PROFILE_WRITE, McpScope.MODELS, McpScope.ROLES), McpScope.entries.toSet() - McpScope.FIRST)
        assertEquals("读写档案在手机上是一个开关", 11, McpScope.ROWS.size)
        assertEquals(setOf(McpScope.STATUS, McpScope.RACK), McpScope.of(listOf("rack.write", "status.read", "以后才有的")))
        assertEquals(listOf("status.read", "catalog.read", "voice.write", "rack.write", "recipe.read", "recipe.write", "engine.control", "offline.convert", "profile.read", "profile.write", "model.install", "role.manage"), McpScope.entries.map { it.key })
        assertNotEquals(McpReach.LAN, McpReach.of("读坏了"))
    }
}
