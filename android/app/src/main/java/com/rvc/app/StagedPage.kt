/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay

/**
 * 很长的页面头一次搭的时候分几步：先搭第一屏看得见的 [first] 段，其余的等切页走完、主线程空下来，再一段一段补上，
 * 一次点过去就不会顿住。[atOnce] 是一次搭完（转屏回来要停在原来的位置，少一截就停不住）。用 [StagedPart] 把每一段包起来。
 */
@Composable
internal fun rememberStaged(
    first: Int,
    all: Int,
    atOnce: Boolean,
    settle: suspend () -> Unit = { delay(PageFadePolicy.DURATION_MS * 2L) },
    idle: suspend () -> Unit = { awaitMainThreadIdle() },
): IntState {
    val built = remember { mutableIntStateOf(if (atOnce) all else first) }
    LaunchedEffect(built) {
        if (built.intValue >= all) return@LaunchedEffect
        settle()
        while (built.intValue < all) {
            idle()
            built.intValue++
            withFrameNanos { }
        }
    }
    return built
}

/** 第 [index] 段（从 1 数起），轮到了才搭。进度在这里面读，补一段不会把整页重来一遍。 */
@Composable
internal fun StagedPart(built: IntState, index: Int, content: @Composable () -> Unit) {
    if (built.intValue >= index) content()
}
