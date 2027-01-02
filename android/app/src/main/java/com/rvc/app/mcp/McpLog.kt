/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.ReportScrub
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal enum class McpOutcome { DONE, DENIED, FAILED }

/** 「最近操作」里的一条。一模一样的接连几次合成一条，[times] 是几次。 */
internal data class McpEntry(val at: Long, val say: String, val outcome: McpOutcome, val times: Int = 1)

internal data class McpSeen(
    /** 对方自己报的名字；null = 这次打开以后还没有人连上过。 */
    val client: String? = null,
    val lastAt: Long = 0L,
    /** 新的在前。 */
    val entries: List<McpEntry> = emptyList(),
    /** 拿着不对的配对码来敲门的次数。 */
    val turnedAway: Int = 0,
)

/** 对方最近做了什么（纯 JVM）。只在内存里，关掉应用就没了；写进来之前先擦一遍隐私。 */
internal class McpLog(private val clock: () -> Long = System::currentTimeMillis) {
    private val seen = MutableStateFlow(McpSeen())
    val look: StateFlow<McpSeen> = seen.asStateFlow()

    /** 换了一次连接：还是谁、敲过几次门从头算，做过的事留着给用户看。 */
    fun reopened() = seen.update { it.copy(client = null, lastAt = 0L, turnedAway = 0) }

    fun met(name: String?) {
        val now = clock()
        val said = name?.let { tidy(it) }
        seen.update { it.copy(client = said ?: it.client ?: UNNAMED, lastAt = now) }
    }

    fun turnedAway() = seen.update { it.copy(turnedAway = it.turnedAway + 1) }

    fun add(say: String, outcome: McpOutcome) {
        val now = clock()
        val line = ReportScrub.clean(say).take(MOST_CHARS)
        seen.update { was ->
            val last = was.entries.firstOrNull()
            val next = if (last != null && last.say == line && last.outcome == outcome) {
                listOf(last.copy(at = now, times = last.times + 1)) + was.entries.drop(1)
            } else listOf(McpEntry(now, line, outcome)) + was.entries.take(MOST - 1)
            was.copy(entries = next, lastAt = now)
        }
    }

    fun clear() = seen.update { it.copy(entries = emptyList()) }

    companion object {
        const val MOST = 50
        private const val MOST_CHARS = 120
        private const val MOST_NAME = 32
        const val UNNAMED = "没报名字的程序"

        /** 名字是对方随便写的：去掉换行和看不见的字，太长就截短。 */
        fun tidy(name: String, most: Int = MOST_NAME): String? = ReportScrub.clean(name).filter { it == ' ' || !it.isISOControl() && !it.isWhitespace() && Character.getType(it) != Character.FORMAT.toInt() && !it.isSurrogate() }
            .trim().take(most).ifEmpty { null }
    }
}
