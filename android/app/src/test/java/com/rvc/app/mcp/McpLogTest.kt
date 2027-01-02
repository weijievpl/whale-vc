/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** T-234：「最近操作」。对方写什么名字、报什么话，都不能弄乱这一页，也不能把秘密留在上面。 */
class McpLogTest {
    private var now = 0L
    private val log = McpLog { ++now }

    @Test fun onlyTheLastFiftyAreKept() {
        repeat(80) { log.add("第 $it 件", McpOutcome.DONE) }
        val kept = log.look.value.entries
        assertEquals(McpLog.MOST, kept.size)
        assertEquals("第 79 件", kept.first().say)
        assertEquals("第 30 件", kept.last().say)
        log.clear()
        assertEquals(0, log.look.value.entries.size)
    }

    @Test fun theSameThingFailingAndWorkingAreTwoLines() {
        for (how in listOf(McpOutcome.DONE, McpOutcome.DONE, McpOutcome.FAILED, McpOutcome.DONE)) log.add("换音色", how)
        assertEquals(listOf(1, 1, 2), log.look.value.entries.map { it.times })
    }

    @Test fun namesAreTidiedAndSecretsNeverLand() {
        assertEquals("a b", McpLog.tidy(" a\n b\u202E\u0007 "))
        assertEquals(32, McpLog.tidy("长".repeat(500))?.length)
        assertNull(McpLog.tidy("\n\t"))
        val key = McpKey.fresh()
        log.met("客户端 ${key.secret}")
        log.add("导出 ${key.secret}", McpOutcome.DONE)
        log.add("Authorization: Bearer ${key.secret}", McpOutcome.FAILED)
        assertFalse(key.secret in log.look.value.toString())
    }

    @Test fun aNewConnectionForgetsWhoButNotWhat() {
        log.met("甲")
        log.add("换音色", McpOutcome.DONE)
        log.turnedAway()
        assertEquals("换了一次请求没报名字，还是刚才那个", "甲", log.also { it.met(null) }.look.value.client)
        log.reopened()
        val seen = log.look.value
        assertNull(seen.client)
        assertEquals(0, seen.turnedAway)
        assertEquals(1, seen.entries.size)
    }
}
