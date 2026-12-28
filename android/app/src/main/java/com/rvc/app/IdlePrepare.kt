/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.os.Looper
import android.os.MessageQueue
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/** 等到主线程手上没活的那一刻。在主线程上调用。 */
internal suspend fun awaitMainThreadIdle() = suspendCancellableCoroutine<Unit> { waiting ->
    val queue = Looper.myQueue()
    val idle = MessageQueue.IdleHandler {
        waiting.resume(Unit)
        false
    }
    queue.addIdleHandler(idle)
    waiting.invokeOnCancellation { queue.removeIdleHandler(idle) }
}
