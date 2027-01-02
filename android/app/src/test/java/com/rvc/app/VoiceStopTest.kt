/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-231：点了「停止变声」，声音当场停；关通道再慢，也只是在后面慢慢收。 */
class VoiceStopTest {
    private val done = ConcurrentLinkedQueue<String>()

    private suspend fun until(count: Int) = withTimeout(5_000) { while (done.size < count) delay(2) }

    private suspend fun stop(
        generation: Long,
        sound: () -> Unit = { done += "声音" },
        settle: suspend () -> Unit = { done += "等通道" },
        rest: List<() -> Unit> = listOf<() -> Unit>({ done += "关通道" }, { done += "关服务" }, { done += "写状态" }),
    ) = VoiceStop.run(generation, Dispatchers.IO, sound, silent = { done += "界面" }, settle, rest)

    @Test fun theSoundIsGoneWhileTheChannelIsStillOpeningOrClosing() = runBlocking {
        val generation = StatusSnapshot.advanceGeneration()
        val opening = CompletableDeferred<Unit>()
        val closing = CountDownLatch(1)
        val stopping = async {
            stop(
                generation,
                settle = { opening.await(); done += "等通道" },
                rest = listOf<() -> Unit>({ done += "开始关通道"; closing.await(5, TimeUnit.SECONDS) }, { done += "关服务" }),
            )
        }
        until(2)
        delay(50)
        assertEquals("通道还没开完，声音和界面已经停了", listOf("声音", "界面"), done.toList())
        opening.complete(Unit)
        until(4)
        assertFalse("通道还在关", stopping.isCompleted)
        closing.countDown()
        assertTrue(stopping.await())
        assertEquals(listOf("声音", "界面", "等通道", "开始关通道", "关服务"), done.toList())
    }

    @Test fun aLateStopNeverTouchesTheNextVoice() = runBlocking {
        val old = StatusSnapshot.advanceGeneration()
        StatusSnapshot.advanceGeneration()
        assertFalse("已经是新的一次", stop(old))
        assertEquals(emptyList<String>(), done.toList())

        val current = StatusSnapshot.advanceGeneration()
        assertFalse("等通道的时候新的一次开始了，后面的都不做", stop(current, settle = { StatusSnapshot.advanceGeneration() }))
        assertEquals(listOf("声音", "界面"), done.toList())
    }

    @Test fun oneFailingStepDoesNotKeepTheOthersFromClosing() = runBlocking {
        val generation = StatusSnapshot.advanceGeneration()
        assertTrue(
            stop(
                generation,
                sound = { done += "声音"; error("耳机刚拔掉") },
                rest = listOf<() -> Unit>({ done += "关通道"; error("su 没有回应") }, { done += "关服务" }, { done += "写状态" }),
            ),
        )
        assertEquals(listOf("声音", "界面", "等通道", "关通道", "关服务", "写状态"), done.toList())
    }
}
