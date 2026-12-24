package com.rvc.app.nativeengine

import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * T-110 P1-1 / P1-5 / P2-C1：生成器会话额度与所有权的行为测试。
 * 取代原来只在源码里找「建完再登记」字符串的断言：用独立于账本的开关计数 + 闩锁，分别卡住 apply、探测与关闭。
 */
class GeneratorOwnershipTest {
    private class Fake(val id: String)

    /** 独立计数：live = 开始构造 − 构造失败 − 完成关闭；账本说什么都不影响它。 */
    private class Factory {
        private val lock = Any()
        private var live = 0
        private var highest = 0
        val opened: MutableList<String> = Collections.synchronizedList(ArrayList())
        val closed: MutableList<String> = Collections.synchronizedList(ArrayList())
        @Volatile var whileOpening: (String) -> Unit = {}
        @Volatile var whileClosing: (String) -> Unit = {}
        val liveNow: Int get() = synchronized(lock) { live }
        val peak: Int get() = synchronized(lock) { highest }

        fun open(id: String): Fake {
            synchronized(lock) {
                live++
                highest = maxOf(highest, live)
            }
            try {
                whileOpening(id)
            } catch (t: Throwable) {
                synchronized(lock) { live-- }
                throw t
            }
            opened += id
            return Fake(id)
        }

        fun close(f: Fake) {
            try {
                whileClosing(f.id)
            } finally {
                synchronized(lock) { live-- }
                closed += f.id
            }
        }
    }

    private fun own(budget: GeneratorBudget, fac: Factory, id: String, waitMs: Long = 200): OwnedGenerator<Fake>? =
        OwnedGenerator.reserve(budget, id, waitMs, closer = { s: Fake -> fac.close(s) }) { fac.open(id) }

    private fun awaitTrue(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(2)
        assertTrue(what, condition())
    }

    @Test fun rapidRoleSwitchesNeverOpenAThirdGenerator() {
        val budget = GeneratorBudget()
        val fac = Factory()
        val queue = ConcurrentLinkedQueue<Runnable>()
        val fallbacks = AtomicInteger()
        val active = AtomicReference(own(budget, fac, "A"))
        val bClosing = CountDownLatch(1)
        val letBClose = CountDownLatch(1)
        fac.whileClosing = { id ->
            if (id == "B") {
                bClosing.countDown()
                check(letBClose.await(5, TimeUnit.SECONDS))
            }
        }
        val self = AtomicReference<NativeRoleHotSwapCoordinator<OwnedGenerator<Fake>>?>()
        val coordinator = NativeRoleHotSwapCoordinator<OwnedGenerator<Fake>>(
            load = { request, generation ->
                OwnedGenerator.reserve(
                    budget, "hot-swap", 5_000,
                    wanted = { self.get()?.isCurrent(generation) == true },
                    closer = { s: Fake -> fac.close(s) },
                ) { fac.open(request.roleId) } ?: throw IllegalStateException("没等到额度")
            },
            applyExecutor = Executor { queue.add(it) },
            applyCandidate = { _, next -> active.getAndSet(next) },
            retireCandidate = { it.close() },
            onState = {},
            onFallback = { _, _ -> fallbacks.incrementAndGet() },
            threadName = "test-t110-rapid",
        )
        self.set(coordinator)
        try {
            assertTrue(coordinator.request(NativeHotSwapRequest("B", File("B"))))
            awaitTrue("B 已建好、卡在待应用") { queue.size == 1 }
            assertEquals(2, fac.liveNow)
            assertTrue(coordinator.request(NativeHotSwapRequest("C", File("C"))))
            assertTrue("被取代的 B 立刻退役，不等它排到的 apply", bClosing.await(5, TimeUnit.SECONDS))
            Thread.sleep(80)
            assertFalse("B 还没真正关完：C 不得开始构造", "C" in fac.opened)
            assertEquals(2, fac.liveNow)
            letBClose.countDown()
            awaitTrue("B 关完后 C 才建好") { queue.size == 2 }
            queue.remove().run()
            assertEquals("过期的 B apply 什么都不换", "A", active.get()?.session?.id)
            queue.remove().run()
            assertEquals("C", active.get()?.session?.id)
            awaitTrue("A 退役") { "A" in fac.closed }
            assertEquals(listOf("A", "B", "C"), fac.opened.toList())
            assertEquals("各关一次", listOf("B", "A"), fac.closed.toList())
            assertEquals("任一时刻真实打开 ≤ 2", 2, fac.peak)
            awaitTrue("账本与真实一致") { budget.active == 1 && fac.liveNow == 1 }
            assertEquals(0, fallbacks.get())
        } finally {
            letBClose.countDown()
            coordinator.shutdown()
            coordinator.closeRetireExecutor()
        }
    }

    @Test fun switchingDuringAProbeWaitsForTheProbeSessionToReallyClose() {
        val budget = GeneratorBudget()
        val fac = Factory()
        own(budget, fac, "A")
        val ticket = AtomicInteger(1)
        val building = CountDownLatch(1)
        val letBuild = CountDownLatch(1)
        fac.whileOpening = { id ->
            if (id == "A-npu") {
                building.countDown()
                check(letBuild.await(5, TimeUnit.SECONDS))
            }
        }
        val outcome = AtomicReference<CandidateFlow.Outcome<String>?>()
        val probe = thread {
            outcome.set(
                CandidateFlow.run(
                    budget, 1_000, wanted = { ticket.get() == 1 }, prepare = { "ctx" }, open = { fac.open("A-npu") },
                    close = { s: Fake -> fac.close(s) }, admit = { _, _ -> "证据" }, hasEvidence = { true },
                    install = { _, _, _ -> ticket.get() == 1 },
                ),
            )
        }
        assertTrue(building.await(5, TimeUnit.SECONDS))
        ticket.incrementAndGet()
        val b = AtomicReference<OwnedGenerator<Fake>?>()
        val loader = thread { b.set(own(budget, fac, "B", waitMs = 5_000)) }
        Thread.sleep(80)
        assertNull("探测还占着额度：B 在等，不会三开", b.get())
        assertEquals(2, fac.liveNow)
        letBuild.countDown()
        probe.join(5_000)
        loader.join(5_000)
        assertEquals(CandidateFlow.Outcome.Superseded, outcome.get())
        assertEquals("过期的探测会话恰好关一次", listOf("A-npu"), fac.closed.toList())
        assertEquals("B", b.get()?.session?.id)
        assertEquals(2, fac.peak)
        assertEquals(2, budget.active)
    }

    @Test fun quotaComesBackOnlyAfterTheCloseCallReturns() {
        val budget = GeneratorBudget()
        val fac = Factory()
        val old = own(budget, fac, "old")
        own(budget, fac, "candidate")
        val closing = CountDownLatch(1)
        val letClose = CountDownLatch(1)
        fac.whileClosing = {
            closing.countDown()
            check(letClose.await(5, TimeUnit.SECONDS))
        }
        val closer = thread { old?.close() }
        assertTrue(closing.await(5, TimeUnit.SECONDS))
        assertEquals("正在关的也占额度", 2, budget.active)
        assertNull("停止后立刻重开：旧会话没关完就等不到额度", own(budget, fac, "restart", waitMs = 60))
        assertEquals("重复关闭无效", false, old?.close())
        letClose.countDown()
        closer.join(5_000)
        assertNotNull(own(budget, fac, "restart", waitMs = 1_000))
        assertEquals(2, fac.peak)
        assertEquals(listOf("old"), fac.closed.toList())
    }

    @Test fun waitingForQuotaStopsWhenSupersededInterruptedOrTimedOut() {
        val budget = GeneratorBudget()
        val fac = Factory()
        own(budget, fac, "a")
        own(budget, fac, "b")
        assertNull("超时", own(budget, fac, "late", waitMs = 30))
        val wanted = AtomicBoolean(true)
        val result = AtomicReference<Any?>("未返回")
        val superseded = thread {
            result.set(OwnedGenerator.reserve(budget, "x", 60_000, { wanted.get() }, { s: Fake -> fac.close(s) }) { fac.open("x") })
        }
        Thread.sleep(30)
        wanted.set(false)
        superseded.join(5_000)
        assertNull("被取代的请求立即放弃", result.get())
        val keptInterrupt = AtomicBoolean(false)
        val interrupted = thread {
            own(budget, fac, "y", waitMs = 60_000)
            keptInterrupt.set(Thread.currentThread().isInterrupted)
        }
        Thread.sleep(30)
        interrupted.interrupt()
        interrupted.join(5_000)
        assertFalse(interrupted.isAlive)
        assertTrue("停机打断等待，并保留中断标记", keptInterrupt.get())
        assertEquals("没拿到额度就绝不开始构造", listOf("a", "b"), fac.opened.toList())
        assertEquals(2, budget.active)
    }

    @Test fun failedConstructionAndFailedCloseBothReturnTheQuota() {
        val budget = GeneratorBudget()
        val fac = Factory()
        fac.whileOpening = { throw IllegalStateException("构造失败") }
        try {
            own(budget, fac, "bad")
            fail("构造失败要原样抛出")
        } catch (e: IllegalStateException) {
            assertEquals("构造失败", e.message)
        }
        assertEquals(0, budget.active)
        assertEquals(0, fac.liveNow)
        fac.whileOpening = {}
        fac.whileClosing = { throw IllegalStateException("关闭抛错") }
        val s = own(budget, fac, "s")
        assertTrue(runCatching { s?.close() }.isFailure)
        assertEquals("关闭抛错也不留账外余额", 0, budget.active)
    }

    @Test fun concurrentOwnersNeverExceedTheLimit() {
        val budget = GeneratorBudget()
        val fac = Factory()
        val workers = (1..6).map { w ->
            thread {
                repeat(60) { i ->
                    own(budget, fac, "$w-$i", waitMs = 10_000)?.let { s ->
                        Thread.yield()
                        s.close()
                        s.close()
                    }
                }
            }
        }
        workers.forEach { it.join(20_000) }
        assertTrue("真实打开峰值 ${fac.peak} ≤ 2", fac.peak <= GeneratorBudget.MAX)
        assertEquals(360, fac.opened.size)
        assertEquals(360, fac.closed.size)
        assertEquals(0, budget.active)
        assertEquals(0, fac.liveNow)
    }

    @Test fun everyCandidateFailureClosesTheSessionOnceAndKeepsTheCpuGraph() {
        class Case(val name: String, val opens: Int, val expect: (CandidateFlow.Outcome<String>) -> Boolean, val failAt: CandidateFlow.Stage? = null, val evidence: Boolean = true, val accept: Boolean = true)
        fun failed(stage: CandidateFlow.Stage) = { o: CandidateFlow.Outcome<String> -> o is CandidateFlow.Outcome.Failed && o.stage == stage }
        val cases = listOf(
            Case("准备失败", 0, failed(CandidateFlow.Stage.PREPARE), CandidateFlow.Stage.PREPARE),
            Case("建会话失败", 0, failed(CandidateFlow.Stage.OPEN), CandidateFlow.Stage.OPEN),
            Case("取证据时抛错（读放置记录失败）", 1, failed(CandidateFlow.Stage.ADMIT), CandidateFlow.Stage.ADMIT),
            Case("移交前抛错", 1, failed(CandidateFlow.Stage.INSTALL), CandidateFlow.Stage.INSTALL),
            Case("没有证据", 1, { it == CandidateFlow.Outcome.NoEvidence("证据") }, evidence = false),
            Case("角色已换 / 已停机，不接收", 1, { it == CandidateFlow.Outcome.Superseded }, accept = false),
        )
        for (c in cases) {
            val budget = GeneratorBudget()
            val fac = Factory()
            val base = own(budget, fac, "base")
            fun boom(stage: CandidateFlow.Stage) {
                if (c.failAt == stage) throw java.io.IOException("注入：$stage")
            }
            val o = CandidateFlow.run(
                budget, 100, wanted = { true },
                prepare = { boom(CandidateFlow.Stage.PREPARE); "ctx" },
                open = { boom(CandidateFlow.Stage.OPEN); fac.open("npu") },
                close = { s: Fake -> fac.close(s) },
                admit = { _, _ -> boom(CandidateFlow.Stage.ADMIT); "证据" },
                hasEvidence = { c.evidence },
                install = { _, _, _ -> boom(CandidateFlow.Stage.INSTALL); c.accept },
            )
            assertTrue("${c.name}：$o", c.expect(o))
            assertEquals("${c.name}：候选恰好关一次", List(c.opens) { "npu" }, fac.closed.toList())
            assertEquals("${c.name}：无账外余额", 1, budget.active)
            assertEquals("${c.name}：CPU 基础图照常可用", 1, fac.liveNow)
            base?.close()
        }
    }

    @Test fun installedCandidateBelongsToTheReceiverAndQuotaRefusalNeverBuilds() {
        val budget = GeneratorBudget()
        val fac = Factory()
        own(budget, fac, "base")
        val received = AtomicReference<OwnedGenerator<Fake>?>()
        fun probe() = CandidateFlow.run(
            budget, 30, wanted = { true }, prepare = { "ctx" }, open = { fac.open("npu") }, close = { s: Fake -> fac.close(s) },
            admit = { _, _ -> "证据" }, hasEvidence = { true }, install = { _, owner, _ -> received.set(owner); true },
        )
        assertEquals(CandidateFlow.Outcome.Installed("证据"), probe())
        assertTrue("移交后流程不再关它", fac.closed.isEmpty())
        assertEquals("没有余量：不建、不三开", CandidateFlow.Outcome.NoQuota, probe())
        assertEquals(listOf("base", "npu"), fac.opened.toList())
        received.get()?.close()
        assertEquals(listOf("npu"), fac.closed.toList())
        assertEquals(1, budget.active)
    }

    @Test fun aSecondRetireSeesClosingNotClosed() {
        val closing = CountDownLatch(1)
        val letClose = CountDownLatch(1)
        val closes = AtomicInteger()
        val lease = CandidateLease("npu") {
            closing.countDown()
            check(letClose.await(5, TimeUnit.SECONDS))
            closes.incrementAndGet()
        }
        val first = thread { lease.retire(5_000) }
        assertTrue(closing.await(5, TimeUnit.SECONDS))
        assertFalse("别人还在关：不能当成已释放", lease.retire(0))
        assertTrue("CLOSING 期间仍算在场", lease.present)
        assertNull(lease.acquire())
        val second = AtomicReference<Boolean?>()
        val waiter = thread { second.set(lease.retire(5_000)) }
        Thread.sleep(40)
        assertNull("后来者等同一个完成信号", second.get())
        letClose.countDown()
        first.join(5_000)
        waiter.join(5_000)
        assertEquals(true, second.get())
        assertFalse(lease.present)
        assertEquals("只关一次", 1, closes.get())
    }

    @Test fun sessionOptionsAreClosedOnceWhenConfigurationFails() {
        class Options : AutoCloseable {
            var closes = 0
            override fun close() { closes++ }
        }
        val bad = Options()
        val cause = IllegalStateException("addQnn 失败")
        val thrown = runCatching { bad.closeOnFailure { throw cause } }.exceptionOrNull()
        assertSame("原样抛出", cause, thrown)
        assertEquals(1, bad.closes)
        val good = Options()
        good.closeOnFailure { }
        assertEquals("配置成功：交给建会话流程，不在这里关", 0, good.closes)
        fun src(rel: String) = File("src/main/java/com/rvc/app/nativeengine/$rel").readText().replace("\r\n", "\n")
        assertTrue("QNN 选项", src("NativeQnn.kt").substringAfter("private fun create(").substringBefore("addQnn(").contains("closeOnFailure {"))
        assertTrue("CPU 选项", src("NativeOrtLoad.kt").substringAfter("internal fun cpuSessionOptions(", "").substringBefore("setOptimizationLevel(").contains("closeOnFailure {"))
        assertTrue("引擎各会话只用这一份 CPU 选项", src("NativeRvcEngine.kt").contains("private fun sessionOptions(threads: Int) = cpuSessionOptions(threads)\n"))
    }
}
