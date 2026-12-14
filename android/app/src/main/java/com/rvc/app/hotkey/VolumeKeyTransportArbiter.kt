/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.hotkey

/**
 * Single-owner transport arbitration. This object contains only state/policy; Android transports
 * must call the matching transitions when an asynchronous probe/bind completes.
 */
class VolumeKeyTransportArbiter {
    enum class State {
        IDLE, PROBING_ROOT, ACTIVE_ROOT, PROBING_SHIZUKU, ACTIVE_SHIZUKU,
        PROBING_ACCESSIBILITY, ACTIVE_ACCESSIBILITY, FAILED,
    }
    enum class Channel { ROOT, SHIZUKU, ACCESSIBILITY }
    enum class ProbeResult { AVAILABLE, TIMEOUT, PERMISSION_DENIED, UNAVAILABLE }
    data class KeyEvent(val code: Int, val value: Int)

    @Volatile private var current: State = State.IDLE
    @Volatile private var stopped: Boolean = true
    @Synchronized fun state(): State = current
    @Synchronized fun isEnabled(): Boolean = !stopped
    @Synchronized fun activeChannel(): Channel? = when (current) {
        State.ACTIVE_ROOT -> Channel.ROOT
        State.ACTIVE_SHIZUKU -> Channel.SHIZUKU
        State.ACTIVE_ACCESSIBILITY -> Channel.ACCESSIBILITY
        else -> null
    }

    @Synchronized fun begin(): State {
        activeChannel()?.let(::stopChannelBeforeSwitch)
        stopped = false
        current = State.PROBING_ROOT
        return current
    }
    @Synchronized fun rootReady(): Boolean = activate(State.PROBING_ROOT, State.ACTIVE_ROOT)
    @Synchronized fun rootFailed(): State? {
        if (current != State.PROBING_ROOT && current != State.ACTIVE_ROOT) return null
        current = State.PROBING_SHIZUKU
        return current
    }
    @Synchronized fun shizukuReady(): Boolean = activate(State.PROBING_SHIZUKU, State.ACTIVE_SHIZUKU)
    @Synchronized fun shizukuFailed(): State? {
        if (current != State.PROBING_SHIZUKU && current != State.ACTIVE_SHIZUKU) return null
        current = State.FAILED
        return current
    }
    @Synchronized fun accessibilityReady(enabledByUser: Boolean): Boolean {
        if (current != State.PROBING_ACCESSIBILITY || !enabledByUser || stopped) return false
        current = State.ACTIVE_ACCESSIBILITY
        return true
    }
    @Synchronized fun fail(): State {
        activeChannel()?.let(::stopChannelBeforeSwitch)
        stopped = true
        current = State.FAILED
        return current
    }
    @Synchronized fun stop() {
        activeChannel()?.let(::stopChannelBeforeSwitch)
        stopped = true
        current = State.IDLE
    }

    /** Events from any stale/non-current channel, other keys and kernel autorepeat are discarded. */
    @Synchronized fun accepts(channel: Channel, event: KeyEvent): Boolean =
        !stopped && activeChannel() == channel && event.code in VOLUME_CODES && event.value in setOf(0, 1)

    @Synchronized private fun activate(probing: State, active: State): Boolean {
        if (stopped || current != probing) return false
        activeChannel()?.let(::stopChannelBeforeSwitch)
        current = active
        return true
    }

    /** The platform controller performs the physical stop before invoking the next start transition. */
    private fun stopChannelBeforeSwitch(channel: Channel) {
        // The pure arbiter invalidates it synchronously; transport owners stop their process/service
        // before calling the next `begin`/activation transition.
        if (channel != activeChannel()) return
        current = when (channel) {
            Channel.ROOT -> State.PROBING_SHIZUKU
            Channel.SHIZUKU -> State.PROBING_ACCESSIBILITY
            Channel.ACCESSIBILITY -> State.IDLE
        }
    }

    companion object {
        const val KEY_VOLUME_DOWN = 114
        const val KEY_VOLUME_UP = 115
        const val VALUE_RELEASE = 0
        const val VALUE_PRESS = 1
        const val VALUE_REPEAT = 2
        private val VOLUME_CODES = setOf(KEY_VOLUME_DOWN, KEY_VOLUME_UP)
        const val SHIZUKU_PROBE_TIMEOUT_MS = 2_000L

        /** Deterministic priority policy used by production and JVM tests. */
        fun choose(rootUsable: Boolean, shizuku: ProbeResult, accessibilityEnabled: Boolean): Channel? = when {
            rootUsable -> Channel.ROOT
            shizuku == ProbeResult.AVAILABLE -> Channel.SHIZUKU
            else -> null
        }

        fun shouldFallbackFromShizuku(result: ProbeResult): Boolean = result != ProbeResult.AVAILABLE

        fun classifyShizukuFailure(message: String?, timedOut: Boolean = false): ProbeResult {
            if (timedOut) return ProbeResult.TIMEOUT
            val text = message.orEmpty().uppercase()
            return if ("EACCES" in text || "EPERM" in text || "PERMISSION DENIED" in text) {
                ProbeResult.PERMISSION_DENIED
            } else ProbeResult.UNAVAILABLE
        }
    }
}
