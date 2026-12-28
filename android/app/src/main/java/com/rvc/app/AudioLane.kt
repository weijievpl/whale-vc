/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 开流、停流、关流这些要等系统音频服务（audioserver）的动作走的后台线程（纯 JVM）。
 *
 * audioserver 卡住时，这类调用能等上好几秒；主线程等满 5 秒，系统就弹「应用无响应」。
 * [run]：本来就在后台的照旧当场做完，调用方接着往下走；在主线程上的排到后台，马上返回。
 * 同一条 [AudioLane] 一件件按先后做，一件出错不耽误后面的；闲 5 秒线程就收掉。
 */
internal class AudioLane(name: String, private val onMain: () -> Boolean) {
    private val worker = ThreadPoolExecutor(1, 1, IDLE_SECONDS, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, name).apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    fun run(work: () -> Unit) {
        if (onMain()) worker.execute { runCatching(work) } else work()
    }

    private companion object {
        const val IDLE_SECONDS = 5L
    }
}
