/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Handler
import android.os.Looper

/**
 * 【性能 P8】系统录音状态变化的唤醒信号。
 *
 * 在 App 进程里注册 AudioManager.AudioRecordingCallback：不需要任何特权，任何 App 开始 / 停止录音或被静音时都会回调，
 * 只是普通 App 拿到的是匿名化配置（看不到 uid / 包名）。所以这里**只当触发器用**，谁在录仍由仲裁器读一次
 * `dumpsys audio` 的录音活动决定。注入进程（WhaleInjectorService / shell 并发麦）完全不参与，注入链路零改动。
 *
 * 回调跑在主线程，只做一次非阻塞投递（onChange 里不得做 IO / IPC）。
 */
internal class RecordingActivityWatcher private constructor(
    private val audioManager: AudioManager,
    private val callback: AudioManager.AudioRecordingCallback,
) : AutoCloseable {

    override fun close() {
        runCatching { audioManager.unregisterAudioRecordingCallback(callback) }
    }

    companion object {
        /** 注册失败返回 null，调用方回退到旧的每秒轮询。 */
        fun register(context: Context, onChange: () -> Unit): RecordingActivityWatcher? {
            val am = context.getSystemService(AudioManager::class.java) ?: return null
            val cb = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>?) {
                    onChange()
                }
            }
            return runCatching {
                am.registerAudioRecordingCallback(cb, Handler(Looper.getMainLooper()))
                RecordingActivityWatcher(am, cb)
            }.getOrNull()
        }
    }
}
