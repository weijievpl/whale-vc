/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 变声时本机监听的音量与静音，由播放线程写到声卡上（纯 JVM）。
 *
 * 音频焦点变化、拔耳机的系统回调在主线程上，只改一个标记就返回；播放线程每块（20ms）来 [sync] 一次，变了才写。
 * 以前回调自己去写，正好赶上后台在停流、换流，主线程就得陪着等音频服务。
 */
internal class LocalOutputSync(private val device: Device) {
    interface Device {
        /** AudioTrack 的音量，0 是静音。 */
        fun volume(gain: Float)

        /** Oboe 那一路要不要静音。 */
        fun silence(muted: Boolean)
    }

    private var trackGain = Float.NaN
    private var told = false
    private var silenced = false

    /** 只由播放线程调用。第一次一定会写：开播放线程之前标记可能已经又变过。不分配。 */
    fun sync(muted: Boolean, gain: Float) {
        val wanted = if (muted) 0f else gain
        if (wanted != trackGain) {
            trackGain = wanted
            device.volume(wanted)
        }
        if (!told || muted != silenced) {
            told = true
            silenced = muted
            device.silence(muted)
        }
    }
}
