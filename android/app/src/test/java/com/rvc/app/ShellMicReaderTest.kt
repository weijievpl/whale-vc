package com.rvc.app

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 审查 B06（Astra 蓝图 §4）：shell 麦同步拉取移到独立读取线程，采集线程只取现成数据。 */
class ShellMicReaderTest {
    private fun src(rel: String): String = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private fun waitUntil(timeoutMs: Long = 3_000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return true
            Thread.sleep(2)
        }
        return cond()
    }

    // 每个用例独立线程预算：上一用例尚未退出的读取线程不占本用例的名额。
    private fun reader(budget: ShellMicThreadBudget = ShellMicThreadBudget(8), puller: ShellMicReader.Puller) =
        ShellMicReader(puller, ByteArray(960 * 2), emptyBackoffNs = 200_000L, budget = budget)

    @Test fun hungServiceNeverBlocksTheConsumerOrTheStop() {
        val entered = CountDownLatch(1)
        val r = reader { _, _, _, _ -> entered.countDown(); Thread.sleep(200); 0 }
        val gen = r.arm(7L)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val dst = ShortArray(960)
        val t0 = System.nanoTime()
        repeat(50) { assertEquals(0, r.poll(dst, gen)) }
        assertTrue("取数从不阻塞", (System.nanoTime() - t0) / 1_000_000 < 50)
        val s0 = System.nanoTime()
        r.shutdown()
        assertTrue("停机不等待挂起的远端调用", (System.nanoTime() - s0) / 1_000_000 < 50)
    }

    @Test fun anEmptyLocalQueueNeverCountsAsARemoteEmpty() {
        val release = CountDownLatch(1)
        val r = reader { _, _, _, _ -> release.await(); 0 }
        val gen = r.arm(1L)
        val dst = ShortArray(960)
        repeat(ShellMicHandoffPolicy.MAX_CONSECUTIVE_EMPTY_PULLS * 4) { assertEquals(0, r.poll(dst, gen)) }
        assertFalse("队空不等于远端空回复", r.remoteEmptyFallback(gen))
        assertEquals(0, r.remoteEmptyStreak(gen))
        release.countDown()
        r.shutdown()
    }

    @Test fun twentyFiveRealRemoteEmptiesSignalOncePerGeneration() {
        val calls = AtomicInteger()
        val r = reader { _, _, _, _ -> calls.incrementAndGet(); 0 }
        val gen = r.arm(1L)
        assertTrue(waitUntil { r.remoteEmptyFallback(gen) })
        assertTrue(calls.get() >= ShellMicHandoffPolicy.MAX_CONSECUTIVE_EMPTY_PULLS)
        // 控制端看到信号后撤销代际回退本地麦：模拟采集循环，只回退一次。
        var fallbacks = 0
        var current = gen
        repeat(20) {
            if (current > 0 && ShellMicHandoffPolicy.shouldFallbackToLocalMic(
                    usingShellMic = true, injectMode = com.rvc.app.inject.InjectMode.SHIZUKU, injectRunning = true,
                    shizukuBound = true, pullResult = 0, consecutiveEmptyPulls = r.remoteEmptyStreak(current),
                )
            ) {
                fallbacks++
                r.revoke()
                current = 0
            }
        }
        assertEquals(1, fallbacks)
        r.shutdown()
    }

    @Test fun fullRingRejectsNewPacketsAndTheConsumerSkipsTheOldest() {
        val seq = AtomicInteger()
        val r = reader { _, dst, _, max -> val v = seq.incrementAndGet(); for (i in 0 until max) dst[i] = v.toShort(); max }
        val gen = r.arm(1L)
        assertTrue("环满后拒收新包", waitUntil { r.rejectedFull > 0 })
        val dst = ShortArray(960)
        val first = r.poll(dst, gen)
        assertEquals(960, first)
        assertTrue("满环时消费端先跳过最旧一包", r.skippedOld >= 1)
        val a = dst[0].toInt()
        assertEquals(960, r.poll(dst, gen))
        assertTrue("包内顺序不乱", dst[0].toInt() > a && dst.all { it == dst[0] })
        r.shutdown()
    }

    @Test fun lateRepliesFromARevokedGenerationAreRejectedAndNoSecondThreadIsSpawned() {
        val gate = CountDownLatch(1)
        val firstCall = CountDownLatch(1)
        val tokens = java.util.Collections.synchronizedList(ArrayList<Long>())
        val r = reader { token, dst, _, max ->
            tokens += token
            if (token == 1L) { firstCall.countDown(); gate.await(); dst.fill(9); max } else 0
        }
        val g1 = r.arm(1L)
        assertTrue(firstCall.await(2, TimeUnit.SECONDS))
        r.revoke()
        val g2 = r.arm(2L)
        assertTrue(g2 > g1)
        gate.countDown()
        assertTrue(waitUntil { r.lateDropped >= 1 })
        assertEquals("迟到的旧代际包不入环", 0, r.poll(ShortArray(960), g2))
        assertFalse(r.firstPacketReady(g2))
        assertEquals("阻塞期间不增开线程", 1, r.threadsStarted)
        assertTrue(waitUntil { tokens.contains(2L) })
        r.shutdown()
    }

    @Test fun overdueRepliesAreDetectedAndClearedByRevoke() {
        val release = CountDownLatch(1)
        val r = reader { _, _, _, _ -> release.await(); 0 }
        val gen = r.arm(3L)
        assertFalse(r.replyOverdue(gen, 150_000_000L))
        Thread.sleep(220)
        assertTrue("最后回复超时", r.replyOverdue(gen, 150_000_000L))
        r.revoke()
        assertFalse("撤销后旧代际不再报超时（只关闭一次）", r.replyOverdue(gen, 150_000_000L))
        release.countDown()
        r.shutdown()
    }

    /** T-198：进程被冻住 40 秒再放开，读取线程和采集线程一样没在跑，不能当成远端没回话退回本机麦。 */
    @Test fun aFrozenProcessDoesNotLookLikeAHungService() {
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000_000L)
        val release = CountDownLatch(1)
        val r = ShellMicReader(
            { _, _, _, _ -> release.await(); 0 }, ByteArray(960 * 2),
            nanoClock = clock::get, budget = ShellMicThreadBudget(8),
        )
        val limit = ShellMicHandoffPolicy.REPLY_TIMEOUT_NS
        val gen = r.arm(9L)
        clock.addAndGet(40_000_000_000L)
        assertTrue("不说一声的话就会被当成没回话", r.replyOverdue(gen, limit))
        r.thawed()
        assertFalse(r.replyOverdue(gen, limit))
        clock.addAndGet(limit)
        assertFalse(r.replyOverdue(gen, limit))
        clock.addAndGet(1L)
        assertTrue("放开以后还是不回话，那就是真的挂住了", r.replyOverdue(gen, limit))
        release.countDown()
        r.shutdown()
    }

    @Test fun handoffWaitsForTheFirstRealPacketAndErrorsStopPulling() {
        val calls = AtomicInteger()
        val r = reader { _, _, _, _ -> if (calls.incrementAndGet() < 3) 0 else -1 }
        val gen = r.arm(5L)
        assertTrue(waitUntil { r.remoteError(gen) })
        assertFalse("没收到有效包就不交接", r.firstPacketReady(gen))
        val after = calls.get()
        Thread.sleep(60)
        assertEquals("失效后本代际不再拉取", after, calls.get())
        assertEquals(-1, r.lastError)
        r.shutdown()

        val ok = reader { _, dst, _, max -> dst.fill(1); max }
        val g = ok.arm(6L)
        assertTrue(waitUntil { ok.firstPacketReady(g) })
        ok.shutdown()
    }

    /** 复审 #1：旧代占满三槽 → 换代 → 新代首包被满环拒收后断流：不得报「首包就绪」，交接前环里必须真有本代样本。 */
    @Test fun aRejectedFirstPacketNeverTriggersHandoffAfterAFullStaleRing() {
        val newGenCalls = AtomicInteger()
        val hang = CountDownLatch(1)
        val r = reader { token, dst, _, max ->
            if (token == 1L) { dst.fill(1); max } else {
                if (newGenCalls.incrementAndGet() > 1) hang.await()
                dst.fill(2); max
            }
        }
        val g1 = r.arm(1L)
        assertTrue("旧代占满三槽", waitUntil { r.rejectedFull > 0 })
        r.revoke()
        val g2 = r.arm(2L)
        assertTrue(g2 > g1)
        assertTrue(waitUntil { newGenCalls.get() >= 2 })
        assertFalse("满环被拒的包不算首包", r.firstPacketReady(g2))
        assertFalse("环里没有本代样本", r.hasPacket(g2))
        assertTrue("消费端顺手跳过旧代包、腾出槽位", r.staleSkipped >= 3)
        hang.countDown()
        assertTrue("断流恢复后本代包进环才算首包", waitUntil { r.firstPacketReady(g2) && r.hasPacket(g2) })
        val dst = ShortArray(960)
        assertEquals(960, r.poll(dst, g2))
        assertTrue("交接取到的是本代样本", dst.all { it == 2.toShort() })
        r.shutdown()
    }

    /** 复审 #2：活跃会话连续 25 个空回复后又来 1 个正常包：计数归零，但整代回退信号仍在，采集循环照样回退一次。 */
    @Test fun twentyFiveEmptiesThenARealPacketStillFallsBackOnce() {
        val calls = AtomicInteger()
        val r = reader { _, dst, _, max ->
            if (calls.incrementAndGet() <= ShellMicHandoffPolicy.MAX_CONSECUTIVE_EMPTY_PULLS) 0 else { dst.fill(3); max }
        }
        val gen = r.arm(1L)
        assertTrue(waitUntil { r.firstPacketReady(gen) })
        assertEquals("正常包到来后连续空计数归零", 0, r.remoteEmptyStreak(gen))
        assertTrue("回退信号对整代有效，不被恢复抹掉", r.remoteEmptyFallback(gen))
        assertTrue(captureLoopWouldFallBack(r, gen))
        r.revoke()
        assertEquals("撤销后旧代际计数不再暴露", 0, r.remoteEmptyStreak(gen))
        r.shutdown()
    }

    @Test fun twentyFourEmptiesThenRecoveryKeepsTheShellMic() {
        val calls = AtomicInteger()
        val r = reader { _, dst, _, max ->
            if (calls.incrementAndGet() <= ShellMicHandoffPolicy.MAX_CONSECUTIVE_EMPTY_PULLS - 1) 0 else { dst.fill(4); max }
        }
        val gen = r.arm(1L)
        assertTrue(waitUntil { r.firstPacketReady(gen) })
        assertFalse(r.remoteEmptyFallback(gen))
        assertFalse("24 个空回复后恢复：不回退", captureLoopWouldFallBack(r, gen))
        r.shutdown()
    }

    /** 停机迟返：读取线程阻塞时停机，远端随后返回正常包也不入环、不置首包，线程退出并归还预算。 */
    @Test fun aReplyArrivingAfterShutdownIsDroppedAndTheThreadReturnsItsBudget() {
        val budget = ShellMicThreadBudget(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val r = reader(budget) { _, dst, _, max -> entered.countDown(); release.await(); dst.fill(5); max }
        val gen = r.arm(9L)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertEquals(1, budget.liveThreads)
        r.shutdown()
        release.countDown()
        assertTrue(waitUntil { !r.readerAlive })
        assertEquals(0, r.poll(ShortArray(960), gen))
        assertFalse(r.firstPacketReady(gen))
        assertEquals("线程退出后归还预算", 0, budget.liveThreads)
    }

    /** 跨会话限额：仍阻塞未返回的读取线程占满预算时，新会话不再开线程（arm 返回 0，调用方回退本地麦）。 */
    @Test fun hungReadersAcrossSessionsAreCappedByTheThreadBudget() {
        val budget = ShellMicThreadBudget(1)
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val a = reader(budget) { _, _, _, _ -> entered.countDown(); release.await(); 0 }
        assertTrue(a.arm(1L) > 0L)
        // 等读取线程真的挂进远端调用再停机（否则它直接退出、归还预算）。
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        a.shutdown()
        val b = reader(budget) { _, _, _, _ -> 0 }
        assertEquals("旧会话读取线程仍挂在远端：新会话不再增开", 0L, b.arm(2L))
        assertFalse(b.readerStarted)
        release.countDown()
        assertTrue(waitUntil { budget.liveThreads == 0 })
        assertTrue("旧线程退出后新会话可以启动", b.arm(3L) > 0L)
        b.shutdown()
    }

    private fun captureLoopWouldFallBack(r: ShellMicReader, gen: Long): Boolean =
        ShellMicHandoffPolicy.shouldFallbackToLocalMic(
            usingShellMic = true, injectMode = com.rvc.app.inject.InjectMode.SHIZUKU, injectRunning = true,
            shizukuBound = true, pullResult = 1,
            consecutiveEmptyPulls = if (r.remoteEmptyFallback(gen)) {
                ShellMicHandoffPolicy.MAX_CONSECUTIVE_EMPTY_PULLS
            } else {
                r.remoteEmptyStreak(gen)
            },
        )

    @Test fun captureThreadOnlyPollsAndTheReaderOwnsTheBinderPull() {
        val preview = src("AppAudioPreview.kt")
        val capture = preview.substringAfter("val capture = Thread({").substringBefore("val playback = Thread({")
        assertFalse("采集线程不再直接发同步 Binder 拉取", capture.contains("WhaleShizukuLauncher.pullShellMic("))
        assertTrue(capture.contains("val pulled = shellReader.poll(pcm16, shellGen)"))
        assertTrue("首包有效才交接", capture.contains("shellReader.firstPacketReady(shellGen)"))
        assertTrue("超时撤销代际", capture.contains("shellReader.replyOverdue(shellGen, ShellMicHandoffPolicy.REPLY_TIMEOUT_NS)"))
        assertTrue("回退只看真实远端空回复", capture.contains("shellReader.remoteEmptyStreak(shellGen)"))
        assertTrue("复审 #2：活跃态同样读取整代回退信号", capture.contains("consecutiveEmptyPulls = if (shellReader.remoteEmptyFallback(shellGen)) {"))
        assertTrue("复审 #1：本代样本在环里才交接", capture.contains("shellReader.firstPacketReady(shellGen) && shellReader.hasPacket(shellGen)"))
        assertTrue(preview.contains("WhaleShizukuLauncher.pullShellMic(token, dst, scratch, max)"))
        val close = preview.substringAfter("val captureClose = DelayedCloseHandoff {").substringBefore("val playbackClose = DelayedCloseHandoff {")
        assertTrue("会话结束让读取 / 控制线程退出（不等待）", close.contains("shellControl.shutdown()"))
        val reader = src("ShellMicReader.kt")
        assertFalse(Regex("(?m)^\\s*import android\\.").containsMatchIn(reader))
        val poll = reader.substringAfter("fun poll(dst: ShortArray, gen: Long): Int {").substringBefore("private fun ensureThread()")
        for (banned in listOf("synchronized", "ShortArray(", "park", "sleep", "Log.")) assertFalse("取数路径不得出现 $banned", poll.contains(banned))
    }
}
