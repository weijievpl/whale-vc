/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.pthimport.PthImportCancelled
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private const val LOOK_EVERY_MS = 100L

/**
 * 做 [work]，一边看着 [stopped]，喊停了就取消它。[work] 在登记成音色之前要叫一下交给它的那个函数：
 * 先喊停的，那一下就抛出，登记不了；先登记的，后来再喊停也做到底。不会装上了却说成取消。
 * 占着叫它的线程，直到做完。
 */
internal fun <T> stoppable(stopped: () -> Boolean, work: suspend (registering: () -> Unit) -> T): T = runBlocking {
    val settled = AtomicBoolean()
    val job = async { work { if (stopped() || !settled.compareAndSet(false, true)) throw PthImportCancelled() } }
    val guard = launch {
        while (!stopped()) delay(LOOK_EVERY_MS)
        if (settled.compareAndSet(false, true)) job.cancel()
    }
    try {
        job.await()
    } finally {
        guard.cancel()
    }
}
