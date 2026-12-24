package com.rvc.app

/**
 * PR-D3B: owner generation for **process-wide** audio resources used by one preview session
 * (the singleton native `EchidnaRack` and `AudioMixBus` DPDF state).
 *
 * A capture child can outlive its parent's bounded join and finish after a newer session has
 * already set those globals up. Its delayed close must then become a no-op instead of releasing
 * the newer session's rack / DPDF state. The release runs while holding the monitor, so a newer
 * session's [claim] (issued before it creates the globals) can never interleave with an
 * in-flight release.
 */
internal class SessionResourceOwner {
    private var owner = 0

    /** The newest session takes over the globals. Must be called before it (re)creates them. */
    @Synchronized fun claim(sid: Int) {
        if (sid != 0) owner = sid
    }

    /** Runs [release] once, only if [sid] still owns the globals (compare-and-clear). */
    @Synchronized fun releaseIfOwner(sid: Int, release: () -> Unit): Boolean {
        if (sid == 0 || owner != sid) return false
        owner = 0
        runCatching(release)
        return true
    }

    @Synchronized fun currentOwner(): Int = owner
}

/**
 * T-133：开始变声到引擎就绪要几秒，这段时间里拖的滑杆没有引擎可送。旧版直接丢掉：界面是新值，听到的是旧值，直到下次再动滑杆。
 * 这里只记最后一份，引擎发布之后补送。「送」与「补送」在同一把短锁里，补送的旧值不会盖掉同一时刻刚拖出来的新值。
 */
internal class LatestUntilReady<T : Any> {
    private var held: T? = null

    /** [deliver] 返回 null = 还没有接收方，先记着；其他返回值就是送达结果。 */
    @Synchronized fun offer(value: T, deliver: (T) -> Boolean?): Boolean {
        val accepted = deliver(value)
        held = if (accepted == null) value else null
        return accepted == true
    }

    /** 接收方已经发布：补送记着的那一份（没有就什么都不做）。 */
    @Synchronized fun flush(deliver: (T) -> Boolean?) {
        held?.let(deliver)
        held = null
    }

    @Synchronized fun clear() {
        held = null
    }
}

/** Snapshot of one input device, so route selection stays JVM-testable. */
internal data class InputCandidate(val id: Int, val type: Int, val isSource: Boolean)

/**
 * PR-D3B: controlled capture rebuild after the input route is lost
 * (Bluetooth / wired headset / USB mic removed, or `AudioRecord.read` returned `ERROR_DEAD_OBJECT`).
 *
 * Thread-safety: device callbacks arrive on the main looper while the capture thread polls,
 * so every transition is synchronized. Output-side `ACTION_AUDIO_BECOMING_NOISY` muting is a
 * separate concern ([LocalAudioOutputMonitor]) and deliberately not handled here.
 */
internal class InputRouteRecoveryPolicy(
    private val debounceMs: Long = DEBOUNCE_MS,
    private val maxConsecutiveFailures: Int = MAX_CONSECUTIVE_FAILURES,
    private val maxRebuildsPerWindow: Int = MAX_REBUILDS_PER_WINDOW,
    private val windowMs: Long = WINDOW_MS,
    private val backoffMs: Long = BACKOFF_MS,
) {
    enum class Decision {
        /** Nothing due: keep reading (or keep waiting if no recorder is available). */
        NONE,
        /** Tear down the local recorder and open a new one on [pickRecoveryInput]'s route. */
        REBUILD,
        /** Recovery keeps failing: escalate to the normal fatal capture path. */
        FATAL,
    }

    private var pending = false
    private var dueAtMs = 0L
    private var consecutiveFailures = 0
    private val recentRebuilds = ArrayDeque<Long>()

    /**
     * Device-removal callback. Only reacts when a removed **source** is the device the recorder is
     * routed to or the user's preferred input; repeated callbacks inside [debounceMs] coalesce
     * into a single rebuild.
     */
    @Synchronized fun onInputDevicesRemoved(removed: Collection<InputCandidate>, watchedIds: Collection<Int>, nowMs: Long): Boolean {
        val hit = removed.any { it.isSource && it.id in watchedIds }
        if (!hit) return false
        if (!pending) {
            pending = true
            dueAtMs = nowMs + debounceMs
        }
        return true
    }

    /**
     * `ERROR_DEAD_OBJECT`: the current recorder is unusable, rebuild without waiting for the
     * device-removal debounce. A backoff after a failed rebuild is never shortened.
     */
    @Synchronized fun onRecorderLost(nowMs: Long) {
        if (!pending) {
            pending = true
            dueAtMs = nowMs
        } else if (consecutiveFailures == 0) {
            dueAtMs = minOf(dueAtMs, nowMs)
        }
    }

    @Synchronized fun poll(nowMs: Long): Decision {
        if (!pending || nowMs < dueAtMs) return Decision.NONE
        if (consecutiveFailures >= maxConsecutiveFailures) return Decision.FATAL
        while (recentRebuilds.isNotEmpty() && nowMs - recentRebuilds.first() >= windowMs) recentRebuilds.removeFirst()
        if (recentRebuilds.size >= maxRebuildsPerWindow) return Decision.FATAL
        pending = false
        recentRebuilds.addLast(nowMs)
        return Decision.REBUILD
    }

    @Synchronized fun onRebuildSucceeded() {
        consecutiveFailures = 0
    }

    /** A failed rebuild re-arms itself with linear backoff; [poll] turns it FATAL after the limit. */
    @Synchronized fun onRebuildFailed(nowMs: Long) {
        consecutiveFailures++
        pending = true
        dueAtMs = nowMs + backoffMs * consecutiveFailures
    }

    @Synchronized fun isPending(): Boolean = pending

    companion object {
        const val DEBOUNCE_MS = 250L
        const val MAX_CONSECUTIVE_FAILURES = 3
        const val MAX_REBUILDS_PER_WINDOW = 5
        const val WINDOW_MS = 60_000L
        const val BACKOFF_MS = 200L
        /** `AudioDeviceInfo.TYPE_BUILTIN_MIC`, inlined so the policy needs no Android classes. */
        const val TYPE_BUILTIN_MIC = 15

        /**
         * Route for the rebuilt recorder: the user's preferred input if it is still present,
         * otherwise the built-in mic; `null` = let the platform pick its default route.
         */
        fun pickRecoveryInput(candidates: Collection<InputCandidate>, preferredId: Int): Int? {
            val sources = candidates.filter { it.isSource }
            if (preferredId >= 0) sources.firstOrNull { it.id == preferredId }?.let { return it.id }
            return sources.firstOrNull { it.type == TYPE_BUILTIN_MIC }?.id
        }
    }
}
