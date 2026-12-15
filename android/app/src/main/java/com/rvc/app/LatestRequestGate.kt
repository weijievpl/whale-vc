/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.concurrent.atomic.AtomicLong

/**
 * “只认最后一次请求”的代际闸门（PR-D2a，纯 JVM）。
 *
 * 魔搭详情快速连点 A→B 时，A 的慢响应可能晚于 B 返回；每次发起请求先 [begin] 拿令牌，
 * 回来时 [isCurrent] 为 false 就丢弃结果，详情页不会串台。关闭详情时 [invalidate]。
 */
class LatestRequestGate {
    private val generation = AtomicLong(0L)

    fun begin(): Long = generation.incrementAndGet()

    fun isCurrent(token: Long): Boolean = generation.get() == token

    fun invalidate() {
        generation.incrementAndGet()
    }
}
