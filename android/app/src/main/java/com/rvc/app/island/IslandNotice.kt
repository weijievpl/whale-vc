/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

/**
 * 灵动岛瞬态通知（PR-D2a）。运行态 [IslandSnapshot.runtimeStatus] 只由 WhaleCommandCoordinator
 * 依据 EngineMode 写入；其他模块（悬浮窗服务、Root/Shizuku 音量键）只能发带序号、会过期的通知，
 * 不能再把运行态永久覆盖掉。
 */
data class IslandNotice(val seq: Long, val text: String, val expiresAtUptimeMs: Long)

object IslandNoticePolicy {
    const val DEFAULT_TTL_MS = 2_500L
    const val ERROR_TTL_MS = 6_000L

    fun post(snapshot: IslandSnapshot, seq: Long, text: String, nowUptimeMs: Long, ttlMs: Long): IslandSnapshot {
        val current = snapshot.notice
        // 序号单调：迟到的旧通知不能覆盖更新的通知。
        if (current != null && current.seq > seq) return snapshot
        val ttl = ttlMs.coerceIn(500L, 60_000L)
        return snapshot.copy(notice = IslandNotice(seq, text, nowUptimeMs + ttl))
    }

    /** compare-and-clear：只清除仍是自己那一条的通知，旧定时器清不掉新通知。 */
    fun clearIfCurrent(snapshot: IslandSnapshot, seq: Long): IslandSnapshot =
        if (snapshot.notice?.seq == seq) snapshot.copy(notice = null) else snapshot

    fun activeNotice(snapshot: IslandSnapshot, nowUptimeMs: Long): IslandNotice? =
        snapshot.notice?.takeIf { nowUptimeMs < it.expiresAtUptimeMs }

    /** 通知未过期时显示通知，否则回落到持久运行态。 */
    fun displayText(snapshot: IslandSnapshot, nowUptimeMs: Long): String =
        activeNotice(snapshot, nowUptimeMs)?.text ?: snapshot.runtimeStatus

    /** 距离过期还剩多久（已过期返回 0），供 UI 调度一次性清除。 */
    fun remainingMs(notice: IslandNotice, nowUptimeMs: Long): Long = (notice.expiresAtUptimeMs - nowUptimeMs).coerceAtLeast(0L)
}
