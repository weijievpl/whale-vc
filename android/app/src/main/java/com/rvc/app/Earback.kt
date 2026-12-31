/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.rvc.app.island.IslandStateBus
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 变声后的声音现在从哪里放出来。 */
internal enum class HearingRoute(val label: String) {
    HEADPHONES("耳机"), SPEAKER("外放"),
    /** 系统没说。这时按用户自己的选择来，不替他关。 */
    UNKNOWN("没问到");

    companion object {
        /**
         * 戴在耳朵上的：有线（圆孔和 USB）、蓝牙听歌、蓝牙通话、低功耗蓝牙、助听器。
         * 蓝牙音箱也走听歌这一种，系统分不出来，只好当耳机；低功耗蓝牙音箱有自己的编号，算外放。
         */
        private val ON_THE_EARS = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID,
        )

        private val ON_A_WIRE = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
        )

        /** T-215：确定是从有线（圆孔、USB）出来的。蓝牙也接着、分不清走哪个时不算。 */
        fun wired(types: Collection<Int>): Boolean = types.any { it in ON_A_WIRE } && types.none { it in ON_THE_EARS && it !in ON_A_WIRE }

        /** [types] 是 [AudioDeviceInfo.getType]。手机自己的喇叭和听筒永远在名单里，有一样戴在耳朵上的就算耳机。 */
        fun of(types: Collection<Int>): HearingRoute = when {
            types.isEmpty() -> UNKNOWN
            types.any { it in ON_THE_EARS } -> HEADPHONES
            else -> SPEAKER
        }
    }
}

/**
 * T-196：耳返开不开，看两件事——用户想不想要、声音从哪里出来（纯 JVM）。
 * 没戴耳机时喇叭放出来的又会被麦克风录回去，越叫越响，所以外放时先关着；用户看过提醒还是要开，就开。
 */
internal data class EarbackState(
    /** 用户自己的选择，存在手机里。换了设备也不改它，接上耳机照它来。 */
    val wanted: Boolean = EarbackPolicy.DEFAULT_ENABLED,
    val route: HearingRoute = HearingRoute.UNKNOWN,
    /** 外放着也要听，看过提醒才会是真的。接过一次耳机就作废，拔下来重新先关着。 */
    val forced: Boolean = false,
) {
    /** 自己现在听不听得见。 */
    val on: Boolean get() = wanted && (route != HearingRoute.SPEAKER || forced)

    /** 用户要听，只是因为在外放先替他关着。 */
    val held: Boolean get() = wanted && !on

    fun routed(next: HearingRoute): EarbackState = copy(route = next, forced = forced && next != HearingRoute.HEADPHONES)

    /** 用户拨了开关。返回 null = 正在外放，先提醒一句，[confirmed] 了再来。 */
    fun asked(enable: Boolean, confirmed: Boolean): EarbackState? = when {
        !enable -> copy(wanted = false, forced = false)
        route != HearingRoute.SPEAKER -> copy(wanted = true)
        confirmed -> copy(wanted = true, forced = true)
        else -> null
    }

    fun describe(): String = "$on（想要=$wanted 出声=${route.label}${if (forced) " 外放也要听" else ""}）"
}

/** 灵动岛上弹不了确认框：第一下先提醒，[WINDOW_MS] 里再点一下才算确认。 */
internal class SecondTap {
    private var firstAt: Long? = null

    fun confirms(nowMs: Long): Boolean {
        val yes = firstAt?.let { nowMs - it in 0..WINDOW_MS } == true
        firstAt = if (yes) null else nowMs
        return yes
    }

    companion object {
        const val WINDOW_MS = 6_000L
    }
}

internal object EarbackCopy {
    const val ASK_TITLE = "没戴耳机，先别开耳返"
    const val ASK = "没戴耳机开耳返会产生刺耳回声，请先连蓝牙或有线耳机；外放试听请用下方「回听刚才 ${ReplayRing.WINDOW_SECONDS} 秒」。"
    const val WAIT = "先不开"
    const val FORCE = "仍要打开"
    const val ISLAND = "没戴耳机会有刺耳回声，再点一次才打开"

    /** 开关下面那句：现在听不听得见，为什么。 */
    fun note(state: EarbackState): String = when {
        state.held -> "正在外放，先关着；接上耳机会自动打开"
        state.on && state.route == HearingRoute.SPEAKER -> "正在外放，可能会有刺耳回声"
        else -> "在耳机里听到变声后的自己"
    }
}

/** 全应用只有这一处管耳返：首页、灵动岛、调试页都从这里改，插拔耳机时自己跟着变。 */
internal object Earback {
    /** 刚插上、刚拔下时系统还没改完去向，过这么久再问一遍。 */
    const val SETTLE_MS = 1_600L

    private val flow = MutableStateFlow(EarbackState())
    val state: StateFlow<EarbackState> = flow.asStateFlow()

    private val lock = Any()
    private val watchers = CopyOnWriteArraySet<(EarbackState) -> Unit>()
    private val islandTap = SecondTap()
    private val lane = AudioLane("whale-earback") { Looper.myLooper() == Looper.getMainLooper() }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val askAgain = Runnable { lane.run(::check) }
    private val playback by lazy {
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    }
    @Volatile private var app: Context? = null
    @Volatile private var manager: AudioManager? = null

    /** T-215：声音现在确定是从有线出来的；跟着 [check] 一起更新，播放线程随时看。 */
    @Volatile var wired = false
        private set

    /** 读出存着的选择，接上插拔耳机的通知。重复叫没关系。 */
    fun attach(context: Context) {
        val home = context.applicationContext
        synchronized(lock) {
            if (app != null) return
            app = home
        }
        change { it.copy(wanted = AppPrefs.of(home, PrefStore.MAIN).getBoolean(EarbackPolicy.PREFERENCE_KEY, EarbackPolicy.DEFAULT_ENABLED)) }
        lane.run {
            val audio = home.getSystemService(AudioManager::class.java) ?: return@run
            manager = audio
            check()
            audio.registerAudioDeviceCallback(object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = recheck()
                override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = recheck()
            }, main)
        }
    }

    /** 再问一遍声音从哪里出来，过一会儿再确认一次。 */
    fun recheck() {
        lane.run(::check)
        main.removeCallbacks(askAgain)
        main.postDelayed(askAgain, SETTLE_MS)
    }

    /** 开变声的那条后台线程上叫：当场问清楚再出声。 */
    fun checkNow() = lane.run(::check)

    /** 每次问完、或者用户改了主意都会叫，不管变没变。 */
    fun watch(watcher: (EarbackState) -> Unit) { watchers += watcher }
    fun unwatch(watcher: (EarbackState) -> Unit) { watchers -= watcher }

    /** 用户拨了开关。返回 false = 正在外放，什么都没改，先把 [EarbackCopy.ASK] 给他看。 */
    fun set(enabled: Boolean, confirmed: Boolean = false): Boolean {
        var heard = true
        val after = change { now -> now.asked(enabled, confirmed) ?: now.also { heard = false } }
        if (heard) app?.let { AppPrefs.of(it, PrefStore.MAIN).edit().putBoolean(EarbackPolicy.PREFERENCE_KEY, after.wanted).apply() }
        return heard
    }

    fun setFromIsland(context: Context, enabled: Boolean) {
        attach(context)
        if (set(enabled)) return
        if (islandTap.confirms(SystemClock.uptimeMillis())) set(enabled, confirmed = true)
        else IslandStateBus.notify(EarbackCopy.ISLAND, SecondTap.WINDOW_MS)
    }

    private fun check() {
        val audio = manager ?: return
        val types = runCatching { outputsOf(audio) }.getOrDefault(emptyList())
        wired = HearingRoute.wired(types)
        change { it.routed(HearingRoute.of(types)) }
    }

    /** Android 13 起能直接问「这种声音现在从哪里出来」；更早的只能看接着些什么。 */
    private fun outputsOf(audio: AudioManager): List<Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val now = audio.getAudioDevicesForAttributes(playback).map { it.type }
            if (now.isNotEmpty()) return now
        }
        return audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
    }

    private fun change(next: (EarbackState) -> EarbackState): EarbackState {
        val after = synchronized(lock) {
            next(flow.value).also {
                flow.value = it
                AppAudioPreview.muteLocalPlayback = EarbackPolicy.muteLocalPlayback(it.on)
            }
        }
        IslandStateBus.update { if (it.earbackEnabled == after.on) it else it.copy(earbackEnabled = after.on) }
        watchers.forEach { it(after) }
        return after
    }
}
