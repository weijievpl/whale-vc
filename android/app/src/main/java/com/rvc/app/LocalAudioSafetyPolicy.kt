package com.rvc.app

/** Pure policy for local monitor playback; injection output is deliberately unaffected. */
internal class LocalAudioSafetyPolicy {
    enum class Event { FOCUS_LOSS, FOCUS_GAIN, ROUTE_BECOMING_NOISY }

    private var focusLost = false
    private var routeBecameNoisy = false
    private var noisyAtMs = 0L

    @Synchronized
    fun on(event: Event, nowMs: Long = 0L): Boolean {
        when (event) {
            Event.FOCUS_LOSS -> focusLost = true
            Event.FOCUS_GAIN -> focusLost = false
            Event.ROUTE_BECOMING_NOISY -> {
                routeBecameNoisy = true
                noisyAtMs = nowMs
            }
        }
        return isMuted()
    }

    /**
     * T-196：问清楚声音从哪里出来了，[audible] = 自己该听得见（耳机接回来了，或者看过提醒还是要外放）。
     * 以前拔过一次耳机，这一次变声里就再也听不到了。刚拔下的那一会儿系统可能还在报旧的耳机，先不信。
     */
    @Synchronized
    fun routeChecked(audible: Boolean, nowMs: Long): Boolean {
        if (audible && nowMs - noisyAtMs >= SETTLE_MS) routeBecameNoisy = false
        return isMuted()
    }

    @Synchronized
    fun isMuted(): Boolean = focusLost || routeBecameNoisy

    companion object {
        const val SETTLE_MS = 1_500L
    }
}
