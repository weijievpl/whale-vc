package com.rvc.app

import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 复审 #3：shell 麦启停与本地录音开关移出 rvc-capture，假服务分别阻塞启动 / 停止 / 重开。 */
class ShellMicControlTest {
    private fun waitUntil(timeoutMs: Long = 3_000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return true
            Thread.sleep(2)
        }
        return cond()
    }

    private fun elapsedMs(block: () -> Unit): Long {
        val t0 = System.nanoTime()
        block()
        return (System.nanoTime() - t0) / 1_000_000
    }

    private class FakeOps(
        val startGate: CountDownLatch? = null,
        val stopGate: CountDownLatch? = null,
        val openGate: CountDownLatch? = null,
        var nextToken: Long = 5L,
    ) : ShellMicControl.Ops<String> {
        val alive = java.util.concurrent.atomic.AtomicBoolean(true)
        val stops: MutableList<Long> = Collections.synchronizedList(ArrayList())
        val released: MutableList<String> = Collections.synchronizedList(ArrayList())
        val releaseThreads: MutableList<String> = Collections.synchronizedList(ArrayList())
        val published = AtomicReference<String?>(null)
        val opened = AtomicInteger()
        val startEntered = CountDownLatch(1)
        val stopEntered = CountDownLatch(1)
        val openEntered = CountDownLatch(1)

        override fun start(): ShellMicControl.StartResult {
            startEntered.countDown()
            startGate?.await()
            return ShellMicControl.StartResult(nextToken, 9, false, null)
        }
        override fun stop(token: Long) {
            stops += token
            stopEntered.countDown()
            stopGate?.await()
        }
        override fun sessionAlive(): Boolean = alive.get()
        override fun openLocal(): String? {
            openEntered.countDown()
            openGate?.await()
            return "local-${opened.incrementAndGet()}"
        }
        override fun publishLocal(r: String): Boolean {
            if (!alive.get()) return false
            published.set(r)
            return true
        }
        override fun releaseLocal(r: String) {
            released += r
            releaseThreads += Thread.currentThread().name
        }
        override fun log(msg: String) = Unit
    }

    private fun reader(budget: ShellMicThreadBudget) =
        ShellMicReader({ _, _, _, _ -> Thread.sleep(5); 0 }, ByteArray(960 * 2), emptyBackoffNs = 200_000L, budget = budget)

    private fun control(ops: FakeOps, budget: ShellMicThreadBudget = ShellMicThreadBudget(8)) =
        ShellMicControl(reader(budget), ops, budget)

    private fun startAndAwait(c: ShellMicControl<String>): Long {
        val seq = c.startSeq
        assertTrue(c.requestStart())
        assertTrue(waitUntil { c.startSeq != seq })
        return c.startedGen
    }

    @Test fun aBlockedRemoteStartNeverBlocksTheCaptureSideAndALateTokenIsStoppedOnce() {
        val gate = CountDownLatch(1)
        val ops = FakeOps(startGate = gate)
        val c = control(ops)
        assertTrue("投递启动请求不等远端", elapsedMs { assertTrue(c.requestStart()) } < 50)
        assertTrue(ops.startEntered.await(2, TimeUnit.SECONDS))
        assertFalse("在途启动期间不可再次启动", c.idle())
        assertTrue("会话收尾不等远端启动返回", elapsedMs { c.shutdown() } < 50)
        gate.countDown()
        assertTrue(waitUntil { !c.controlAlive })
        assertEquals("关闭后返回的 token 当场停一次", listOf(5L), ops.stops.toList())
        assertEquals("旧结果永不发布给采集线程", 0L, c.startedGen)
        assertEquals(0L, c.ownedToken)
    }

    @Test fun aBlockedRemoteStopDoesNotDelayReopeningTheLocalRecorder() {
        val stopGate = CountDownLatch(1)
        val ops = FakeOps(stopGate = stopGate)
        val c = control(ops)
        assertTrue(startAndAwait(c) > 0L)
        assertEquals(5L, c.ownedToken)
        assertTrue("回退投递不等远端", elapsedMs { assertTrue(c.drop(reopenLocal = true)) } < 50)
        assertTrue("远端 stop 卡住时本地录音照样重开", waitUntil { ops.published.get() == "local-1" })
        assertTrue(waitUntil { !c.localPending })
        assertTrue(ops.stopEntered.await(2, TimeUnit.SECONDS))
        assertFalse("stop 未返回前不再发起新启动", c.idle())
        stopGate.countDown()
        assertTrue(waitUntil { c.idle() })
        assertEquals(listOf(5L), ops.stops.toList())
        c.shutdown()
        assertTrue(waitUntil { !c.controlAlive })
        assertEquals("token 只停一次", listOf(5L), ops.stops.toList())
    }

    @Test fun shutdownWhileAStopIsBlockedStillStopsTheTokenExactlyOnce() {
        val stopGate = CountDownLatch(1)
        val ops = FakeOps(stopGate = stopGate)
        val c = control(ops)
        startAndAwait(c)
        c.drop()
        assertTrue(ops.stopEntered.await(2, TimeUnit.SECONDS))
        assertTrue(elapsedMs { c.shutdown() } < 50)
        stopGate.countDown()
        assertTrue(waitUntil { !c.controlAlive })
        assertEquals(listOf(5L), ops.stops.toList())
    }

    @Test fun aRecorderOpenedAfterShutdownIsReleasedInsteadOfPublished() {
        val openGate = CountDownLatch(1)
        val ops = FakeOps(openGate = openGate)
        val c = control(ops)
        startAndAwait(c)
        assertTrue(c.drop(reopenLocal = true))
        assertTrue(ops.openEntered.await(2, TimeUnit.SECONDS))
        assertTrue(c.localPending)
        c.shutdown()
        openGate.countDown()
        assertTrue(waitUntil { !c.controlAlive })
        assertNull("会话已关：不得发布", ops.published.get())
        assertEquals("自己打开的录音自己释放，不泄漏", listOf("local-1"), ops.released.toList())
        assertFalse(c.localPending)
    }

    @Test fun theRetiredLocalRecorderIsReleasedOnTheControlThreadExactlyOnce() {
        val ops = FakeOps()
        val c = control(ops)
        startAndAwait(c)
        assertTrue(c.retireLocal("old-local"))
        assertTrue(waitUntil { ops.released.isNotEmpty() })
        assertEquals(listOf("old-local"), ops.released.toList())
        assertEquals("停止 / 释放不在采集线程上做", listOf("rvc-shell-ctl"), ops.releaseThreads.toList())
        c.shutdown()
        assertTrue(waitUntil { !c.controlAlive })
        assertEquals("不重复释放", 1, ops.released.size)
    }

    @Test fun anExhaustedThreadBudgetRefusesToStartAndADeadSessionPublishesNothing() {
        val full = ShellMicThreadBudget(0)
        val ops = FakeOps()
        val c = ShellMicControl(reader(full), ops, full)
        assertFalse("预算耗尽：不开控制线程，调用方按启动失败处理", c.requestStart())
        assertEquals(0, c.controlThreadsStarted)

        val ops2 = FakeOps()
        ops2.alive.set(false)
        val c2 = control(ops2)
        assertEquals("会话已失效：不调远端、不发布代际", 0L, startAndAwait(c2))
        assertTrue(ops2.stops.isEmpty())
        assertEquals(1L, ops2.startEntered.count)
        c2.shutdown()
    }

    @Test fun captureThreadNeverCallsRemoteStartStopOrRecorderLifecycle() {
        val preview = File("src/main/java/com/rvc/app/AppAudioPreview.kt").readText().replace("\r\n", "\n")
        val capture = preview.substringAfter("val capture = Thread({").substringBefore("val playback = Thread({")
        val shellPart = capture.substringBefore("// PR-D3B：输入路由丢失后的受控重建。") +
            capture.substringAfter("try {\n                while (").substringBefore("// PR-D3B：输入路由丢失 → 防抖后受控重建")
        for (banned in listOf("startShellMic(", "stopShellMic(", "openLocalRecord()", "oldLocal?.stop()", "oldLocal?.release()", "synchronized(stateLock)")) {
            assertFalse("采集线程 shell 段不得出现 $banned", shellPart.contains(banned))
        }
        assertTrue(capture.contains("shellControl.requestStart()"))
        assertTrue(capture.contains("shellControl.retireLocal(oldLocal)"))
        assertTrue(capture.contains("dropShellMic(reopenLocal = needLocal)"))
        assertTrue(capture.contains("if (shellControl.localPending) {"))
        val control = File("src/main/java/com/rvc/app/ShellMicControl.kt").readText()
        assertFalse(Regex("(?m)^\\s*import android\\.").containsMatchIn(control))
        val loop = control.substringAfter("private fun controlLoop() {").substringBefore("private fun stopOwned()")
        assertTrue("本地重开先于远端 stop", loop.indexOf("doReopen()") in 0 until loop.indexOf("stopOwned()"))
    }
}
