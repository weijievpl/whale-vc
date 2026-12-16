/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

/**
 * 【性能 P6】特征阶段的「HuBERT ‖ 音高」并行汇合（纯 JVM，可单测）。
 *
 * - executor == null：按旧顺序串行（先 primary = HuBERT，再 secondary = 音高）。
 * - executor != null：先把 secondary 交给音高线程，再在调用线程上跑 primary，最后等 secondary 汇合。
 *
 * 安全约束（特征线程独占的输入缓冲 a16 与音高会话都依赖它）：
 * - primary 抛异常时，先等 secondary 跑完再把异常抛出，绝不让音高线程在调用方离开后还读着输入缓冲；
 * - secondary 抛异常时，抛出它原本的异常（与串行时 runF0 直接抛出同口径）；
 * - 等待被中断（停机 shutdownNow）时恢复中断标志并抛出；会话关闭由停机收口等待音高线程退出后再做。
 */
internal object ParallelFeature {
    fun <P, S> run(executor: ExecutorService?, secondary: Callable<S>, primary: () -> P): Pair<P, S> {
        if (executor == null) {
            val p = primary()
            return p to secondary.call()
        }
        val future: Future<S> = executor.submit(secondary)
        val p = try {
            primary()
        } catch (t: Throwable) {
            awaitQuietly(future)
            throw t
        }
        return p to await(future)
    }

    private fun <S> await(future: Future<S>): S = try {
        future.get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw e
    }

    private fun awaitQuietly(future: Future<*>) {
        try {
            future.get()
        } catch (_: ExecutionException) {
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
