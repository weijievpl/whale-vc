/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.assertEquals
import org.junit.Test

/** 长页面头一次搭：第一屏先出来，其余的一段一段补，最后一段不少；转屏回来一次搭完。 */
class StagedPageTest {
    private val shown = ArrayList<String>()
    private var whole = 0

    private fun ComposeStage.page(atOnce: Boolean, settle: suspend () -> Unit = {}, idle: suspend () -> Unit = {}) = show {
        whole++
        val built = rememberStaged(first = 0, all = 3, atOnce = atOnce, settle = settle, idle = idle)
        note("第一屏")
        StagedPart(built, 1) { note("引擎") }
        StagedPart(built, 2) { note("诊断") }
        StagedPart(built, 3) { note("关于") }
    }

    private fun note(part: String) {
        if (part !in shown) shown += part
    }

    @Test fun theRestArrivesOnePartPerFrameOnceThePageIsStill() = ComposeStage().use { stage ->
        val still = CompletableDeferred<Unit>()
        val breaths = Channel<Unit>(Channel.UNLIMITED)
        stage.page(atOnce = false, settle = { still.await() }, idle = { breaths.receive() })
        repeat(5) { stage.frame() }
        assertEquals("还在切页，只有第一屏", listOf("第一屏"), shown)
        still.complete(Unit)
        // 真机上每画完一帧，主线程才有空一次。
        val sizes = (1..5).map {
            stage.frame()
            breaths.trySend(Unit)
            shown.size
        }
        assertEquals("一帧补一段", listOf(1, 2, 3, 4, 4), sizes)
        assertEquals(listOf("第一屏", "引擎", "诊断", "关于"), shown)
        assertEquals("补一段不会把整页重来一遍", 1, whole)
    }

    @Test fun aBusyPhoneHoldsTheNextPartBack() = ComposeStage().use { stage ->
        var idle = CompletableDeferred<Unit>()
        stage.page(atOnce = false, idle = { idle.await() })
        repeat(3) { stage.frame() }
        assertEquals("主线程没空，先不搭", listOf("第一屏"), shown)
        val first = idle
        idle = CompletableDeferred()
        first.complete(Unit)
        repeat(3) { stage.frame() }
        assertEquals("空了一次，补一段", listOf("第一屏", "引擎"), shown)
    }

    @Test fun comingBackToAScrolledPageBuildsItAllAtOnce() = ComposeStage().use { stage ->
        stage.page(atOnce = true, settle = { error("不用等") })
        assertEquals("少一截就停不在原来的位置", listOf("第一屏", "引擎", "诊断", "关于"), shown)
    }
}
