/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 读一次盘再公布结果，读在 [on] 上做，不占调用的线程（纯 JVM）。
 * 连着叫几次就排队读，后叫的后公布：刚下载完又查一次时，不会被之前那次慢的旧结果盖回去。
 */
internal class FreshRead<T>(
    private val scope: CoroutineScope,
    private val on: CoroutineDispatcher,
    private val read: () -> T,
    private val publish: (T) -> Unit,
) {
    private val order = Mutex()

    /** 返回的 [Job] 结束时，结果已经公布。 */
    fun refresh(): Job = scope.launch(on) { order.withLock { publish(read()) } }
}
