/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 音频服务卡住时主线程不陪着等：停流排到后台，静音只改标记，读盘在后台做完再公布。 */
class AudioLaneTest {
    private fun CountDownLatch.arrives() = assertTrue("等太久了", await(5, TimeUnit.SECONDS))

    /** 音频服务卡住，停流一直不返回：主线程照样马上往下走，后面排着的等它好了按先后做完。 */
    @Test fun theMainThreadNeverWaitsForAWedgedAudioService() {
        val lane = AudioLane("test-lane") { true }
        val service = CountDownLatch(1)
        val done = CountDownLatch(3)
        val order = Collections.synchronizedList(ArrayList<String>())
        val threads = Collections.synchronizedSet(HashSet<Thread>())
        fun stop(name: String, work: () -> Unit = {}) = lane.run {
            threads += Thread.currentThread()
            try {
                work()
                order += name
            } finally {
                done.countDown()
            }
        }
        stop("第一只") { service.arrives() }
        stop("坏的") { error("已经释放过了") }
        stop("第三只")
        assertEquals("走到这里时一件都还没做完", emptyList<String>(), order.toList())
        service.countDown()
        done.arrives()
        assertEquals("按先后做，坏的一件不耽误后面", listOf("第一只", "第三只"), order.toList())
        assertEquals("全在同一条后台线程", 1, threads.size)
        assertNotSame(Thread.currentThread(), threads.single())
    }

    /** 本来就在后台的调用方还要接着等旧线程退出，所以得当场停完再返回。 */
    @Test fun aBackgroundCallerStopsTheStreamRightThere() {
        var stopper: Thread? = null
        AudioLane("test-lane") { false }.run { stopper = Thread.currentThread() }
        assertSame(Thread.currentThread(), stopper)
    }

    // ---- 静音与音量 ----

    private class Card : LocalOutputSync.Device {
        val log = ArrayList<String>()
        override fun volume(gain: Float) { log += "音量 $gain" }
        override fun silence(muted: Boolean) { log += if (muted) "静音" else "出声" }
        fun take(): List<String> = log.toList().also { log.clear() }
    }

    @Test fun thePlaybackThreadWritesOnlyWhatChanged() {
        val card = Card()
        val output = LocalOutputSync(card)
        output.sync(muted = false, gain = .8f)
        assertEquals("第一块两样都写，不管之前是什么", listOf("音量 0.8", "出声"), card.take())
        repeat(50) { output.sync(muted = false, gain = .8f) }
        assertEquals("没变就不碰声卡", emptyList<String>(), card.take())
        output.sync(muted = false, gain = .5f)
        assertEquals("拖耳返音量", listOf("音量 0.5"), card.take())
        output.sync(muted = true, gain = .5f)
        assertEquals("拔了耳机", listOf("音量 0.0", "静音"), card.take())
        output.sync(muted = true, gain = .3f)
        assertEquals("静音时调音量先记着", emptyList<String>(), card.take())
        output.sync(muted = false, gain = .3f)
        assertEquals(listOf("音量 0.3", "出声"), card.take())
    }

    /** 开播放线程之前焦点就丢了，第一块就得是静音的，一声都不能漏。 */
    @Test fun aSessionThatStartsMutedStaysSilentFromTheFirstBlock() {
        val card = Card()
        LocalOutputSync(card).sync(muted = true, gain = 1f)
        assertEquals(listOf("音量 0.0", "静音"), card.take())
    }

    // ---- 后台读盘 ----

    /** 先叫的那次读得慢，后叫的不能被它的旧结果盖回去；读盘不在调用的线程上。 */
    @Test fun aSlowOldReadNeverOverwritesTheNewOne() = runBlocking {
        val scope = CoroutineScope(Job())
        val reading = CountDownLatch(1)
        val disk = CountDownLatch(1)
        val readers = Collections.synchronizedSet(HashSet<Thread>())
        val published = Collections.synchronizedList(ArrayList<String>())
        val installed = AtomicReference("缺一个")
        val status = FreshRead(scope, Dispatchers.IO, read = {
            readers += Thread.currentThread()
            installed.get().also {
                reading.countDown()
                disk.await(5, TimeUnit.SECONDS)
            }
        }) { published += it }
        val first = status.refresh()
        reading.arrives()
        installed.set("齐了")
        val second = status.refresh()
        assertEquals("还没读完，先不公布", emptyList<String>(), published.toList())
        disk.countDown()
        joinAll(first, second)
        assertEquals(listOf("缺一个", "齐了"), published.toList())
        assertTrue("调用的线程一次都没读", Thread.currentThread() !in readers)
        scope.cancel()
    }
}
