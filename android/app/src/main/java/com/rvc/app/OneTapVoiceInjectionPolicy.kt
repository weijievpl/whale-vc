package com.rvc.app

import com.rvc.app.inject.InjectMode

/** Pure decision policy for one-tap voice startup; injection failure never controls local audio startup. */
object OneTapVoiceInjectionPolicy {
    enum class Action { NONE, START_SHIZUKU, START_ROOT, SWITCH_TO_ROOT, LOCAL_ONLY }

    fun decide(mode: InjectMode, shizukuReady: Boolean, rootAvailable: Boolean): Action = when (mode) {
        InjectMode.NORMAL -> Action.NONE
        InjectMode.SHIZUKU -> when {
            shizukuReady -> Action.START_SHIZUKU
            rootAvailable -> Action.SWITCH_TO_ROOT
            else -> Action.LOCAL_ONLY
        }
        InjectMode.ROOT -> if (rootAvailable) Action.START_ROOT else Action.LOCAL_ONLY
        InjectMode.PRIV_APP, InjectMode.SHM -> Action.LOCAL_ONLY
    }
}

/** Earback is the inverse of the legacy local-playback mute flag. */
object EarbackPolicy {
    const val PREFERENCE_KEY = "earback_enabled"
    const val DEFAULT_ENABLED = true

    fun storedEnabledOrDefault(stored: Boolean?): Boolean = stored ?: DEFAULT_ENABLED
    fun muteLocalPlayback(earbackEnabled: Boolean): Boolean = !earbackEnabled
    fun earbackEnabled(muteLocalPlayback: Boolean): Boolean = !muteLocalPlayback
}

/** 耳返音量，0–100%、一格 1%。只管自己耳机里听到的大小；对方听到的由注入音量决定，两边互不影响。 */
internal object EarbackVolume {
    const val PREFERENCE_KEY = "earback_volume"
    const val DEFAULT_PERCENT = 100

    fun clamp(percent: Int): Int = percent.coerceIn(0, 100)

    /** 平方曲线：50% 是 −12 dB，听起来差不多就是一半响。直接按比例乘，滑杆的后半截几乎听不出变化。 */
    fun gain(percent: Int): Float {
        val part = clamp(percent) / 100f
        return part * part
    }
}
