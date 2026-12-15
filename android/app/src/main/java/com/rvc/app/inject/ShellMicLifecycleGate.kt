/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.inject

/**
 * Generation-tokenized lifecycle state machine for Shizuku shell microphone capture (PR-B2.1).
 *
 * Guarantees:
 * - A stale session's delayed STOP(oldToken) can NEVER stop a newer session's active shell mic.
 * - A STOP arriving while START(token) is mid-creation cancels that start before publication.
 * - A force STOP(0) from disarm/watchdog cancels any active or in-flight start generation.
 */
internal class ShellMicLifecycleGate {
    private val lock = Any()
    private var nextGen = 0L
    private var activeGen = 0L
    private var running = false

    /** Begin a new start generation; invalidates any previous active/in-flight generation. */
    fun beginStart(): Long = synchronized(lock) {
        running = false
        activeGen = 0L
        ++nextGen
    }

    /**
     * Publish the newly created AudioRecord only if [token] is still the latest generation and
     * was not cancelled while being constructed. Returns true iff publication succeeded.
     */
    fun publishIfCurrent(token: Long, serviceStillAlive: Boolean): Boolean = synchronized(lock) {
        if (!serviceStillAlive || token <= 0L || token != nextGen) {
            false
        } else {
            activeGen = token
            running = true
            true
        }
    }

    /** True iff [token] is the currently active generation allowed to pull PCM. */
    fun isActive(token: Long): Boolean = synchronized(lock) {
        running && token > 0L && token == activeGen
    }

    /** Current active generation token (0 when stopped). */
    fun currentActiveToken(): Long = synchronized(lock) {
        if (running) activeGen else 0L
    }

    /**
     * Request stop for [expectedToken]:
     * - expectedToken == 0L: unconditional force stop (disarm / watchdog); advances nextGen so
     *   any in-flight beginStart() will fail publishIfCurrent().
     * - expectedToken > 0L: stops ONLY if expectedToken matches the currently active or in-flight
     *   generation. Stale tokens are strict no-ops and return false.
     *
     * Returns true iff an active or in-flight generation was invalidated by this call.
     */
    fun requestStop(expectedToken: Long): Boolean = synchronized(lock) {
        if (expectedToken == 0L) {
            running = false
            activeGen = 0L
            nextGen++
            return@synchronized true
        }
        if (expectedToken == activeGen || expectedToken == nextGen) {
            running = false
            activeGen = 0L
            nextGen++
            return@synchronized true
        }
        false
    }

    /** Called by the capture reader thread's finally block when [token] exits; permanently retires [token]. */
    fun markReaderExited(token: Long) = synchronized(lock) {
        if (activeGen == token) {
            running = false
            activeGen = 0L
            if (nextGen == token) nextGen++
        }
    }

    companion object {
        const val SHELL_UID = 2000

        /**
         * Fail-closed UID guard: both the live process UID and the AudioRecord attribution UID
         * must equal shell UID 2000 (rejects root uid=0, system uid=1000, or any mismatch).
         *
         * a1fe6ef real-device A/B (Xiaomi 15 Pro, API 37): letting a uid=0 injector open the
         * shell mic via native_setup + AttributionSource(2000) made WeChat press-to-talk fail with
         * "语音被其他应用占用" and the injector drop to `unbound`; before that change WeChat only
         * silenced our capture. Root-backed Shizuku is now handled by launching the injector
         * through `su 2000` (see [InjectorLaunchPolicy]) so the process itself is uid 2000.
         */
        fun isAllowedShellCaptureUid(processUid: Int, attributionUid: Int): Boolean =
            processUid == SHELL_UID && attributionUid == SHELL_UID
    }
}
