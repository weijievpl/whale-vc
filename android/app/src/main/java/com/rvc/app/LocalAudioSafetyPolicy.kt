package com.rvc.app

/** Pure policy for local monitor playback; injection output is deliberately unaffected. */
internal class LocalAudioSafetyPolicy {
    enum class Event { FOCUS_LOSS, FOCUS_GAIN, ROUTE_BECOMING_NOISY }

    private var focusLost = false
    private var routeBecameNoisy = false

    @Synchronized
    fun on(event: Event): Boolean {
        when (event) {
            Event.FOCUS_LOSS -> focusLost = true
            Event.FOCUS_GAIN -> focusLost = false
            Event.ROUTE_BECOMING_NOISY -> routeBecameNoisy = true
        }
        return isMuted()
    }

    @Synchronized
    fun isMuted(): Boolean = focusLost || routeBecameNoisy
}
