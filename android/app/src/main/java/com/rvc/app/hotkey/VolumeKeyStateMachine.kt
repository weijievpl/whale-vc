/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.hotkey

/**
 * Pure volume-key gesture state machine.
 *
 * - Default [expandKey] is [Key.VOLUME_UP]: double-tap Volume Up within [doubleTapMs] toggles
 *   the Dynamic Island overlay while single taps pass through untouched.
 * - Long-press [Key.VOLUME_DOWN] for [longPressMs] toggles voice bypass ("instant original voice").
 * - Users may switch [expandKey] to [Key.VOLUME_DOWN] in settings without restarting transports.
 */
class VolumeKeyStateMachine(
    private val doubleTapMs: Long = 350,
    private val longPressMs: Long = 500,
    expandKey: Key = Key.VOLUME_UP,
) {
    enum class Key(val storageValue: String, val label: String) {
        VOLUME_UP("volume_up", "音量上键"),
        VOLUME_DOWN("volume_down", "音量下键");

        companion object {
            fun fromStorage(raw: String?): Key = when (raw) {
                VOLUME_DOWN.storageValue -> VOLUME_DOWN
                else -> VOLUME_UP
            }
        }
    }

    enum class Action { DOWN, UP }
    sealed interface Command {
        data object ToggleExpand : Command
        data object ToggleBypass : Command
    }

    data class Result(val consume: Boolean, val command: Command? = null)

    @Volatile
    private var configuredExpandKey: Key = expandKey

    private var bypassDownAt = Long.MIN_VALUE
    private var bypassLongTriggered = false
    private var bypassConsumeUp = false

    private var expandDownAt = Long.MIN_VALUE
    private var previousExpandTapAt = Long.MIN_VALUE
    private var expandConsumeUp = false

    @Synchronized
    fun setExpandKey(key: Key) {
        if (configuredExpandKey != key) {
            configuredExpandKey = key
            reset()
        }
    }

    @Synchronized
    fun expandKey(): Key = configuredExpandKey

    @Synchronized
    fun onEvent(key: Key, action: Action, eventTimeMs: Long): Result {
        val targetExpand = configuredExpandKey
        // Case 1: Dedicated Volume Up (expand) + Volume Down (long-press bypass)
        if (targetExpand == Key.VOLUME_UP) {
            return when (key) {
                Key.VOLUME_UP -> handleExpandOnly(action, eventTimeMs)
                Key.VOLUME_DOWN -> handleBypassOnly(action, eventTimeMs)
            }
        }
        // Case 2: Legacy shared Volume Down (double-tap expand + long-press bypass); Volume Up passes through
        if (key == Key.VOLUME_UP) return Result(false)
        return handleSharedVolumeDown(action, eventTimeMs)
    }

    private fun handleExpandOnly(action: Action, eventTimeMs: Long): Result = when (action) {
        Action.DOWN -> {
            if (expandDownAt != Long.MIN_VALUE) return Result(expandConsumeUp)
            expandDownAt = eventTimeMs
            expandConsumeUp = false
            if (previousExpandTapAt != Long.MIN_VALUE && eventTimeMs - previousExpandTapAt in 0..doubleTapMs) {
                previousExpandTapAt = Long.MIN_VALUE
                expandConsumeUp = true
                Result(true, Command.ToggleExpand)
            } else {
                Result(false)
            }
        }
        Action.UP -> {
            if (expandDownAt == Long.MIN_VALUE) return Result(false)
            val consume = expandConsumeUp
            expandDownAt = Long.MIN_VALUE
            expandConsumeUp = false
            if (!consume) previousExpandTapAt = eventTimeMs
            Result(consume)
        }
    }

    private fun handleBypassOnly(action: Action, eventTimeMs: Long): Result = when (action) {
        Action.DOWN -> {
            if (bypassDownAt != Long.MIN_VALUE) return Result(bypassLongTriggered || bypassConsumeUp)
            bypassDownAt = eventTimeMs
            bypassLongTriggered = false
            bypassConsumeUp = false
            Result(false)
        }
        Action.UP -> {
            if (bypassDownAt == Long.MIN_VALUE) return Result(false)
            val held = eventTimeMs - bypassDownAt
            val consume = bypassLongTriggered || held >= longPressMs || bypassConsumeUp
            bypassDownAt = Long.MIN_VALUE
            bypassLongTriggered = false
            bypassConsumeUp = false
            Result(consume)
        }
    }

    private fun handleSharedVolumeDown(action: Action, eventTimeMs: Long): Result = when (action) {
        Action.DOWN -> {
            if (bypassDownAt != Long.MIN_VALUE) return Result(bypassLongTriggered || bypassConsumeUp)
            bypassDownAt = eventTimeMs
            bypassLongTriggered = false
            bypassConsumeUp = false
            if (previousExpandTapAt != Long.MIN_VALUE && eventTimeMs - previousExpandTapAt in 0..doubleTapMs) {
                previousExpandTapAt = Long.MIN_VALUE
                bypassConsumeUp = true
                Result(true, Command.ToggleExpand)
            } else {
                Result(false)
            }
        }
        Action.UP -> {
            if (bypassDownAt == Long.MIN_VALUE) return Result(false)
            val held = eventTimeMs - bypassDownAt
            when {
                bypassLongTriggered || held >= longPressMs -> {
                    bypassDownAt = Long.MIN_VALUE
                    bypassLongTriggered = false
                    bypassConsumeUp = false
                    previousExpandTapAt = Long.MIN_VALUE
                    Result(true)
                }
                bypassConsumeUp -> {
                    bypassDownAt = Long.MIN_VALUE
                    bypassConsumeUp = false
                    Result(true)
                }
                else -> {
                    previousExpandTapAt = eventTimeMs
                    bypassDownAt = Long.MIN_VALUE
                    Result(false)
                }
            }
        }
    }

    @Synchronized
    fun onLongPress(nowMs: Long): Result {
        if (bypassDownAt == Long.MIN_VALUE || nowMs - bypassDownAt < longPressMs || bypassLongTriggered || bypassConsumeUp) {
            return Result(false)
        }
        bypassLongTriggered = true
        bypassConsumeUp = true
        previousExpandTapAt = Long.MIN_VALUE
        return Result(true, Command.ToggleBypass)
    }

    @Synchronized
    fun reset() {
        bypassDownAt = Long.MIN_VALUE
        bypassLongTriggered = false
        bypassConsumeUp = false
        expandDownAt = Long.MIN_VALUE
        previousExpandTapAt = Long.MIN_VALUE
        expandConsumeUp = false
    }

    @Synchronized
    fun isDown(): Boolean = bypassDownAt != Long.MIN_VALUE

    @Synchronized
    fun shouldScheduleLongPress(wasDown: Boolean, key: Key, action: Action, result: Result): Boolean =
        !wasDown && key == Key.VOLUME_DOWN && action == Action.DOWN && bypassDownAt != Long.MIN_VALUE && result.command == null
}
