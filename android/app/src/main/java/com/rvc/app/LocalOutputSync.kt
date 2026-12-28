/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 变声时本机监听的音量与静音，由播放线程一家写到声卡上（纯 JVM）。
 *
 * 音频焦点变化、拔耳机的系统回调在主线程上，发现自激在采集线程上，它们都只改一个数值就返回；
 * 播放线程每写一块之前来 [sync] 一次，变了才写，写成了才记下，没写成的下一块接着写。
 * 生效的时间是「播放线程下一次轮到时」：平时一块是 20 毫秒，声卡卡住、写不进去时会更久，不能当成上限。
 */
internal class LocalOutputSync(private val device: Device) {
    /** 返回有没有写成。 */
    interface Device {
        /** AudioTrack 的音量，0 是静音。 */
        fun volume(gain: Float): Boolean

        /** Oboe 那一路要不要静音。 */
        fun silence(muted: Boolean): Boolean
    }

    private var trackGain = Float.NaN
    private var told = false
    private var silenced = false

    /** 只由播放线程调用。第一次一定会写：开播放线程之前标记可能已经又变过。不分配。 */
    fun sync(muted: Boolean, gain: Float) {
        val wanted = if (muted) 0f else gain
        if (wanted != trackGain && device.volume(wanted)) trackGain = wanted
        if ((!told || muted != silenced) && device.silence(muted)) {
            told = true
            silenced = muted
        }
    }
}
