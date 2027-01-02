/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.withContext

/**
 * 「停止变声」的先后（纯 JVM）：声音先停，别的再慢慢收。
 *
 * 关 Root 通道要等注入进程真的退出，正在打开的通道也要等它那一步做完，快慢都由不得我们。
 * 以前把这两件事排在停声音前面，小米 15 Pro 上点了「停止变声」要过 12 秒才没声音（T-231）。
 *
 * 两段都在 [StatusSnapshot.runTeardownIfCurrent] 里做：已经有新的一次变声时，迟到的停机一样也不动；
 * 先开始收的话，新的一次要等这一段收完才能开始。
 */
internal object VoiceStop {

    /**
     * @param generation 点下停止时是第几次变声
     * @param sound 停麦克风和耳返
     * @param silent 声音已经停了，界面可以先变过来
     * @param settle 等正在打开的通道收住
     * @param rest 剩下的，按顺序做；哪一样出错都不耽误后面的
     * @return false = 已经是新的一次变声，界面不用跟着改
     */
    suspend fun run(
        generation: Long,
        io: CoroutineContext,
        sound: () -> Unit,
        silent: () -> Unit,
        settle: suspend () -> Unit,
        rest: List<() -> Unit>,
    ): Boolean {
        val quiet = withContext(io) { StatusSnapshot.runTeardownIfCurrent(generation) { runCatching(sound) } }
        if (!quiet) return false
        silent()
        settle()
        return withContext(io) { StatusSnapshot.runTeardownIfCurrent(generation) { rest.forEach { runCatching(it) } } }
    }
}
