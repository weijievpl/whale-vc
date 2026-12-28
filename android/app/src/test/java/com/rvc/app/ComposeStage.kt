/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 单测用的小舞台：真的跑一套 Compose 组合与重组，只是不产生任何界面节点。
 * 用来数「数值在动时，到底重组了几次」——这是源码守卫看不出来的。
 */
internal class ComposeStage : AutoCloseable {
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Unconfined + Job() + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private val composition = Composition(NoNodes, recomposer)
    private var nanos = 0L

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
    }

    fun show(content: @Composable () -> Unit) = composition.setContent(content)

    /** 走一帧：把刚写进去的状态告诉重组器，再让它处理完。[took] 是离上一帧多久，写大了就是卡了一下。 */
    fun frame(took: Long = FRAME_NANOS) {
        Snapshot.sendApplyNotifications()
        nanos += took
        clock.sendFrame(nanos)
    }

    override fun close() {
        composition.dispose()
        recomposer.cancel()
        scope.cancel()
    }

    private object NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    private companion object {
        const val FRAME_NANOS = 8_333_333L
    }
}
