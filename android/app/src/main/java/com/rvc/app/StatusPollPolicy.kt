/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 运行状态轮询（吞吐统计 + 状态快照文件）的节奏（纯 JVM，可单测；性能 P2）。
 *
 * 变声的典型用法是挂在后台、切到微信：旧版不论前后台都每秒唤醒主线程一次、拼一大段 JSON、写一次文件。
 * 现在界面可见时每秒一次；切到后台降为 5 秒一次，且只更新诊断需要的字段，不再刷新只给界面看的电平 / 延迟。
 */
object StatusPollPolicy {
    const val FOREGROUND_INTERVAL_MS = 1_000L
    const val BACKGROUND_INTERVAL_MS = 5_000L

    fun intervalMs(uiVisible: Boolean): Long = if (uiVisible) FOREGROUND_INTERVAL_MS else BACKGROUND_INTERVAL_MS

    /** 只给界面看的电平 / 延迟 / 引擎详情只在界面可见时发布。 */
    fun publishesUiOnlyState(uiVisible: Boolean): Boolean = uiVisible

    /** 每小时写状态文件的次数（引擎持续运行时）。 */
    fun snapshotWritesPerHour(uiVisible: Boolean): Long = 3_600_000L / intervalMs(uiVisible)
}
