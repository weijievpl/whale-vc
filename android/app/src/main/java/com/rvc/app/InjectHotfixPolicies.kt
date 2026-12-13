package com.rvc.app

/** Distinguishes a complete successful read with zero active targets from an inaccessible read. */
object InjectRecordReadPolicy {
    sealed class Result {
        data class Success(val lines: List<String>) : Result()
        data object Unavailable : Result()
    }

    fun actionForUnavailable(open: Boolean): InjectArbiter.Action =
        InjectArbiter.Action.Keep(if (open) "录音活动读取失败，本轮保持现状" else "录音活动读取失败，本轮不变")
}

object VolumeKeyServicePolicy {
    // Android KeyEvent.KEYCODE_VOLUME_UP = 24, KEYCODE_VOLUME_DOWN = 25
    fun shouldIntercept(keyCode: Int, repeatCount: Int): Boolean =
        keyCode in setOf(24, 25) && repeatCount == 0
}

object SelfTestTonePlan {
    const val TONE_MS = 200
    const val PAUSE_MS = 180L
    fun shouldFeed(channelOpen: Boolean, probeRunning: Boolean, cancelled: Boolean): Boolean =
        channelOpen && probeRunning && !cancelled
}

/** Pure mode policy used by VirtualMicEngine and verified without Android or Process. */
object InjectModeCleanupPolicy {
    fun needsRootTeardown(oldMode: com.rvc.app.inject.InjectMode): Boolean =
        oldMode == com.rvc.app.inject.InjectMode.ROOT
}

data class InjectModeSwitchState(val busy: Boolean, val accepted: Boolean)
object InjectModeSwitchPolicy {
    fun begin(isBusy: Boolean): InjectModeSwitchState =
        if (isBusy) InjectModeSwitchState(busy = true, accepted = false)
        else InjectModeSwitchState(busy = true, accepted = true)
}

/** A command-stream read failure is a Keep, never an empty successful snapshot. */
object InjectRecordCommandPolicy {
    private const val EXIT_MARKER = "__WVC_RC__="
    fun parse(output: String): InjectRecordReadPolicy.Result {
        if (output.startsWith("ERR ")) return InjectRecordReadPolicy.Result.Unavailable
        val marker = Regex("(?m)^__WVC_RC__=(-?\\d+)\\s*$").find(output)?.groupValues?.get(1)?.toIntOrNull()
            ?: return InjectRecordReadPolicy.Result.Unavailable
        if (marker != 0) return InjectRecordReadPolicy.Result.Unavailable
        val body = output.substringBeforeLast(EXIT_MARKER).trimEnd()
        if (!body.contains("Events log: recording activity") || !body.contains("AudioDeviceBroker")) return InjectRecordReadPolicy.Result.Unavailable
        return InjectRecordReadPolicy.Result.Success(body.lines().filter { it.contains(" rec ") })
    }
    fun marker(status: Int): String = "$EXIT_MARKER$status"
}
