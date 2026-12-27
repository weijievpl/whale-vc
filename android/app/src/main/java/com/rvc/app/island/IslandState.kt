/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import com.rvc.app.ui.design.WhaleTone
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class IslandTriggerSource { TOUCH, VOLUME_KEY }

enum class IslandTriggerMode(val storageValue: String) {
    TOUCH_ONLY("touch_only"),
    VOLUME_KEY_ONLY("volume_key_only"),
    HYBRID("hybrid");

    companion object {
        fun fromStorage(value: String?): IslandTriggerMode = entries.firstOrNull { it.storageValue == value } ?: HYBRID
    }
}

sealed interface IslandCommand {
    data object ToggleExpand : IslandCommand
    data class TriggerToggle(val source: IslandTriggerSource) : IslandCommand
    data object ToggleBypass : IslandCommand
    data object ToggleEngine : IslandCommand
    data object StopEngine : IslandCommand
    data class SetEarbackEnabled(val enabled: Boolean) : IslandCommand
    data class SelectVoice(val roleId: String) : IslandCommand
    data class SetExpanded(val expanded: Boolean) : IslandCommand
    data class SetFloating(val enabled: Boolean) : IslandCommand
    data class SetTriggerMode(val mode: IslandTriggerMode) : IslandCommand
    data class Move(val x: Int, val y: Int) : IslandCommand
    data object ResetPosition : IslandCommand
}

data class IslandSnapshot(
    val expanded: Boolean = false,
    val floating: Boolean = false,
    val engineRunning: Boolean = false,
    val bypass: Boolean = false,
    val voiceName: String = "待命",
    val voiceRoles: List<Pair<String, String>> = emptyList(),
    /** 持久运行态：唯一写者是 WhaleCommandCoordinator（由 EngineMode 投影）。 */
    val runtimeStatus: String = "鲸变已就绪",
    /** 状态点的颜色，和首页、底栏同一个结论（[com.rvc.app.MicCheck.lamp]）；写者同上。 */
    val lamp: WhaleTone = WhaleTone.NEUTRAL,
    /** 瞬态通知：经 [IslandStateBus.notify] 发出，带序号并自动过期。 */
    val notice: IslandNotice? = null,
    val latencyText: String = "",
    val triggerMode: IslandTriggerMode = IslandTriggerMode.HYBRID,
    val earbackEnabled: Boolean = true,
    /** 回到鲸变时自动收起（T-120），默认开启。 */
    val autoHideInApp: Boolean = IslandPresencePolicy.AUTO_HIDE_DEFAULT,
)

object IslandStateBus {
    private val _snapshot = MutableStateFlow(IslandSnapshot())
    val snapshot: StateFlow<IslandSnapshot> = _snapshot.asStateFlow()
    private val _commands = MutableSharedFlow<IslandCommand>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val commands: SharedFlow<IslandCommand> = _commands.asSharedFlow()
    @Volatile private var commandHandler: ((IslandCommand) -> Unit)? = null
    @Volatile private var commandSink: ((IslandCommand) -> Boolean)? = null
    private val pendingLock = Any()
    private val pending = ArrayDeque<IslandCommand>()
    private const val MAX_PENDING = 32
    fun setCommandHandler(handler: ((IslandCommand) -> Unit)?) { commandHandler = handler }
    fun setCommandSink(sink: ((IslandCommand) -> Boolean)?) {
        val replay = synchronized(pendingLock) {
            commandSink = sink
            if (sink == null) emptyList() else pending.toList().also { pending.clear() }
        }
        replay.forEach { sink?.invoke(it) }
    }
    fun route(command: IslandCommand): Boolean { val handler = commandHandler ?: return false; handler(command); return true }
    fun update(transform: (IslandSnapshot) -> IslandSnapshot) { _snapshot.update(transform) }
    private val noticeSeq = java.util.concurrent.atomic.AtomicLong(0L)

    /** 发一条会自动过期的瞬态通知，返回其序号；不会改动运行态。 */
    fun notify(
        text: String,
        ttlMs: Long = IslandNoticePolicy.DEFAULT_TTL_MS,
        nowUptimeMs: Long = android.os.SystemClock.uptimeMillis(),
    ): Long {
        val seq = noticeSeq.incrementAndGet()
        _snapshot.update { IslandNoticePolicy.post(it, seq, text, nowUptimeMs, ttlMs) }
        return seq
    }

    /** 只在该序号仍是当前通知时清除。 */
    fun clearNotice(seq: Long) { _snapshot.update { IslandNoticePolicy.clearIfCurrent(it, seq) } }
    fun command(command: IslandCommand): Boolean {
        val sink = commandSink
        if (sink != null) return runCatching { sink.invoke(command) }.getOrDefault(false)
        synchronized(pendingLock) {
            if (pending.size >= MAX_PENDING) pending.removeFirst()
            pending.addLast(command)
        }
        return true
    }
}
