/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/**
 * 一份可以提前在别的线程上打开的资源。[early] 为真时马上在后台线程上开；否则到 [take] 才在调用线程上开，
 * 和原来一份接一份地打开完全一样。
 *
 * 归属只有两种结局：[take] 之后归调用方；没取走的由 [abandon] 等它开完再关掉。不会有开了一半没人管的会话。
 * [take] 与 [abandon] 由同一条线程调用。
 */
internal class EarlyOpen<T : Any>(
    early: Boolean,
    threadName: String,
    private val discard: (T) -> Unit,
    private val open: () -> T,
) {
    private val opening: CompletableFuture<T>? = if (early) launch(threadName) else null
    private var taken = false

    /** 打开时抛的错原样抛给调用方；等待途中被中断按「启动已取消」处理。 */
    fun take(): T {
        val future = opening ?: return open()
        val opened = try {
            future.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw NativeEngineException("启动已取消")
        }
        taken = true
        return opened
    }

    fun abandon() {
        if (taken) return
        taken = true
        runCatching { opening?.thenAccept { discard(it) }?.join() }
    }

    private fun launch(name: String): CompletableFuture<T>? {
        val future = CompletableFuture<T>()
        val thread = Thread({
            try {
                future.complete(open())
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }, name)
        thread.isDaemon = true
        // 线程建不出来（内存或线程数到顶）就当没提前，照旧由 take 在调用线程上开。
        return future.takeIf { runCatching { thread.start() }.isSuccess }
    }
}
