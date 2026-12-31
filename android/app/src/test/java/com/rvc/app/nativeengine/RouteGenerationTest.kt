package com.rvc.app.nativeengine

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-110 P1-2 / P1-3 / P1-4：代次隔离、停机边界与交付拦截（假时钟 + 闩锁的行为级并发测试）。 */
class RouteGenerationTest {
    private val h = 100L
    private val clock = AtomicLong(1_000L)
    private val label = java.util.concurrent.atomic.AtomicReference("CPU")
    private val statuses = CopyOnWriteArrayList<String>()
    /** 定时线程照常建起来（可查它有没有被重建 / 遗留），但间隔一小时，巡检由测试用假时钟手动触发。 */
    private val routes = supervisor(tickMs = 3_600_000L)

    private fun supervisor(tickMs: Long, now: () -> Long = { clock.get() }) =
        RouteSupervisor<String>(h, tickMs, onCpuInUse = { label.set("CPU") }, onStatus = { statuses += it }, nowMs = now)

    @After fun tearDown() = routes.stop()

    /** 一个角色的生成器会话替身：候选租约 + 当前这一代。 */
    private inner class Role(val name: String) {
        val closes = AtomicInteger()
        @Volatile var route: RouteGeneration<String>? = null
        fun install(to: RouteSupervisor<String> = routes, ticket: Long = to.newTicket(), accept: () -> Boolean = { true }): Boolean =
            to.install(ticket, accept, adopt = { CandidateLease("npu-$name") { closes.incrementAndGet() } }) {
                label.set("NPU")
                route = it
            }
    }

    /** 与引擎合成任务同一顺序：判定 → 写环（每序号一次）→ 报告送达；过期结果走补静音（记 0）。 */
    private inner class Synth {
        val core = RouteSynth()
        val out = CopyOnWriteArrayList<Pair<Long, Float>>()
        val baseRuns = AtomicInteger()
        val hardErrors = AtomicInteger()
        @Volatile var ringFull = false
        fun block(role: Role, seq: Long, candidate: () -> FloatArray = { floatArrayOf(0.9f) }) {
            try {
                val y = core.produce(role.route, seq, { clock.get() }, { _: String -> candidate() }, { hardErrors.incrementAndGet() }) {
                    baseRuns.incrementAndGet()
                    floatArrayOf(0.1f)
                } ?: return
                var written = 0
                if (core.claim(seq) && !ringFull) {
                    out += seq to y[0]
                    written = 1
                }
                core.delivered(role.route, complete = written == 1)
            } catch (_: NativeEngineException) {
                if (core.claim(seq)) out += seq to 0f
            }
        }
    }

    private fun slowSamples(g: RouteGeneration<String>) =
        repeat(3) { g.slots.write(it + 1L, g.epoch, h + 1f, 0f, 0f, 1, 0L, voiced = true, hardError = false) }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!cond()) {
            if (System.nanoTime() > end) throw AssertionError("超时：$what")
            Thread.sleep(1)
        }
    }

    @Test fun aNewGenerationNeverReplaysThePreviousOnes() {
        val a = Role("A")
        assertTrue(a.install())
        val ga = a.route!!
        slowSamples(ga)
        routes.tick()
        assertEquals("A 自己的失速照常回落", RouteController.State.REQUESTED, ga.state)
        ga.slots.cpuDelivered(ga.epoch)
        routes.tick()
        assertEquals(RouteController.State.CPU_HOLD, ga.state)
        waitFor("A 的候选退役") { a.closes.get() == 1 }
        assertTrue(routes.withdraw())

        val b = Role("B")
        assertTrue(b.install())
        val gb = b.route!!
        routes.tick()
        assertEquals("B 一块都没跑，不能因 A 的记录回落", RouteController.State.ACTIVE, gb.state)
        // A 的旧块迟到：慢样本、硬错、CPU 确认、还没归还的运行心跳，全落在 A 自己的对象里。
        slowSamples(ga)
        ga.slots.write(9, ga.epoch, 5f, 0f, 0f, 0, 0L, voiced = false, hardError = true)
        ga.slots.cpuDelivered(ga.epoch)
        ga.slots.runStarted(ga.epoch, clock.get())
        clock.addAndGet(10 * h)
        routes.tick()
        assertEquals(RouteController.State.ACTIVE, gb.state)
        assertEquals(0L, gb.fallbacks)
        assertEquals(DeliveryPermit.CANDIDATE, gb.permit)
        assertEquals(0, b.closes.get())

        assertTrue(routes.withdraw())
        val c = Role("C")
        assertTrue(c.install())
        slowSamples(gb)
        routes.tick()
        assertEquals(RouteController.State.ACTIVE, c.route!!.state)
        assertTrue("代次只增不减：${ga.epoch} ${gb.epoch} ${c.route!!.epoch}", ga.epoch < gb.epoch && gb.epoch < c.route!!.epoch)
        assertEquals("每个候选只关一次", listOf(1, 1, 0), listOf(a.closes.get(), b.closes.get(), c.closes.get()))
    }

    @Test fun samplesFromAnotherEpochAreIgnoredEvenInsideOneGeneration() {
        val a = Role("A")
        assertTrue(a.install())
        val g = a.route!!
        repeat(5) { g.slots.write(it + 1L, g.epoch - 1, 9 * h.toFloat(), 0f, 0f, 1, 0L, voiced = true, hardError = true) }
        g.slots.cpuDelivered(g.epoch - 1)
        routes.tick()
        assertEquals(RouteController.State.ACTIVE, g.state)
        assertEquals("NPU", label.get())
    }

    /** 探测线程已经通过检查、停在安装之前时插入 [intrude]；返回候选被关的次数与流程结果。 */
    private fun probeInterruptedBy(sup: RouteSupervisor<String>, budget: GeneratorBudget, intrude: () -> Unit): Pair<Int, CandidateFlow.Outcome<String>> {
        val closes = AtomicInteger()
        val atInstall = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val done = CountDownLatch(1)
        var outcome: CandidateFlow.Outcome<String>? = null
        var published = false
        val ticket = sup.newTicket()
        assertTrue(sup.submit {
            outcome = CandidateFlow.run(
                budget, quotaWaitMs = 1_000, wanted = { sup.isCurrent(ticket) },
                prepare = { "ctx" }, open = { "npu" }, close = { _: String -> closes.incrementAndGet() },
                admit = { _, _ -> "MIXED" }, hasEvidence = { true },
            ) { _, owner, _ ->
                assertTrue("安装前的检查已通过", sup.isCurrent(ticket))
                atInstall.countDown()
                while (true) {
                    try {
                        resume.await()
                        break
                    } catch (_: InterruptedException) {
                        // 停机会中断这条线程；中断撤不掉已经通过的检查，正是要覆盖的窗口。
                    }
                }
                sup.install(ticket, { true }, adopt = { CandidateLease(owner.session) { owner.close() } }) { published = true }
            }
            done.countDown()
        })
        assertTrue(atInstall.await(5, TimeUnit.SECONDS))
        try {
            intrude()
            assertFalse("探测还没退出", done.await(20, TimeUnit.MILLISECONDS))
        } finally {
            resume.countDown()
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertFalse("迟到的候选没有发布给合成线程", published)
        return closes.get() to outcome!!
    }

    @Test fun stoppingBetweenTheCheckAndTheInstallClosesTheLateCandidateOnce() {
        for (stops in 1..2) {
            val sup = supervisor(tickMs = 3_600_000L)
            val budget = GeneratorBudget()
            val (closes, outcome) = probeInterruptedBy(sup, budget) {
                repeat(stops) { sup.stop() }
                assertFalse("探测还在，清理不算完成", sup.isTerminated)
            }
            assertEquals("候选恰好关一次", 1, closes)
            assertEquals(CandidateFlow.Outcome.Superseded, outcome)
            assertEquals("额度全部归还", 0, budget.active)
            assertTrue("探测退出后才算停完", sup.awaitExit(5_000))
            assertFalse("停机后不能再排任务", sup.submit { statuses += "不该执行" })
            assertFalse("停机后不能再安装", Role("late").install(sup))
            assertTrue("没有被重新建起来的控制线程", sup.isTerminated)
            assertNull(sup.summary())
        }
        assertTrue("没有旧回调", statuses.isEmpty())
    }

    @Test fun swappingBetweenTheCheckAndTheInstallAlsoRejectsTheLateCandidate() {
        val budget = GeneratorBudget()
        val c = Role("C")
        val (closes, outcome) = probeInterruptedBy(routes, budget) {
            assertTrue("B→C：没有已装好的候选可退", routes.withdraw())
            assertTrue("C 用新票安装", c.install())
        }
        assertEquals(1, closes)
        assertEquals(CandidateFlow.Outcome.Superseded, outcome)
        assertEquals(0, budget.active)
        routes.tick()
        assertEquals("C 不受影响", RouteController.State.ACTIVE, c.route!!.state)
        assertEquals(0, c.closes.get())
    }

    @Test fun aSessionThatIsAlreadyClosingRefusesTheCandidate() {
        var published = false
        assertFalse(routes.install(routes.newTicket(), { true }, adopt = { null }) { published = true })
        assertFalse(routes.install(routes.newTicket(), { false }, adopt = { throw AssertionError("不该接收") }) { published = true })
        assertFalse(published)
        assertNull(routes.summary())
    }

    /** 让候选推理停在半路，执行 [during]，再放它返回。 */
    private fun lateRun(synth: Synth, role: Role, seq: Long, error: Boolean = false, during: () -> Unit) {
        val running = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val worker = thread(isDaemon = true) {
            synth.block(role, seq) {
                running.countDown()
                finish.await()
                if (error) throw IllegalStateException("HTP error") else floatArrayOf(0.9f)
            }
        }
        try {
            assertTrue(running.await(5, TimeUnit.SECONDS))
            during()
        } finally {
            finish.countDown()
        }
        worker.join(5_000)
        assertFalse(worker.isAlive)
    }

    @Test fun aRunThatReturnsAfterTwoBlocksIsDroppedAndCpuIsConfirmedOnlyOnceWritten() {
        val a = Role("A")
        assertTrue(a.install())
        val g = a.route!!
        val s = Synth()
        s.block(a, 1)
        lateRun(s, a, 2) {
            clock.addAndGet(2 * h)
            routes.tick()
            assertEquals("正好 2H 还不回落", RouteController.State.ACTIVE, g.state)
            clock.addAndGet(1)
            routes.tick()
            assertEquals(RouteController.State.REQUESTED, g.state)
            assertEquals("还没有 CPU 块送达，不提前改标签", "NPU", label.get())
        }
        assertEquals("迟到的 0.9 没有写进环；超过一个块长也不补算", listOf(1L to 0.9f, 2L to 0f), s.out)
        assertEquals(0, s.baseRuns.get())
        routes.tick()
        assertEquals("补的静音块不算 CPU 接管", RouteController.State.REQUESTED, g.state)
        assertEquals(0, a.closes.get())
        // 写环失败：同样不能确认。
        s.ringFull = true
        s.block(a, 3)
        routes.tick()
        assertEquals(RouteController.State.REQUESTED, g.state)
        assertEquals("NPU", label.get())
        s.ringFull = false
        s.block(a, 4)
        assertEquals(4L to 0.1f, s.out.last())
        routes.tick()
        assertEquals(RouteController.State.CPU_HOLD, g.state)
        assertEquals("CPU", label.get())
        waitFor("确认后才关候选") { a.closes.get() == 1 }
        assertEquals("每个序号至多一次输出", s.out.map { it.first }.distinct(), s.out.map { it.first })
    }

    @Test fun aRunStuckPastFourBlocksIsIsolatedWithoutClaimingRecovery() {
        val a = Role("A")
        assertTrue(a.install())
        val g = a.route!!
        val s = Synth()
        lateRun(s, a, 1) {
            clock.addAndGet(2 * h + 1)
            routes.tick()
            clock.addAndGet(2 * h)
            routes.tick()
            assertEquals(RouteController.State.STUCK, g.state)
            assertEquals("只收回许可，不强关在跑的会话", 0, a.closes.get())
            assertEquals("候选还没退出：拒绝切角色", false, routes.withdraw(timeoutMs = 5))
            assertEquals(0, a.closes.get())
            assertEquals("NPU", label.get())
        }
        assertEquals("迟到成功也不采用", listOf(1L to 0f), s.out)
        s.block(a, 2)
        routes.tick()
        assertEquals("之后的块由基础图出声", 2L to 0.1f, s.out.last())
        assertEquals("标签跟着实际送达的块走", "CPU", label.get())
        assertEquals("不虚报恢复", RouteController.State.STUCK, g.state)
        assertTrue(statuses.any { it.contains("超过 4 倍块长") })
        assertFalse(statuses.any { it.contains("已改用 CPU") })
        assertTrue("真正退出后才能退掉", routes.withdraw(timeoutMs = 1_000))
        assertEquals(1, a.closes.get())
    }

    @Test fun aRevokedResultWithinBudgetIsRecomputedOnCpuExactlyOnce() {
        val a = Role("A")
        assertTrue(a.install())
        val g = a.route!!
        val s = Synth()
        lateRun(s, a, 7) {
            // 前几块太慢：这一块还在跑时被撤销，但它自己没有超过一个块长。
            slowSamples(g)
            clock.addAndGet(h)
            routes.tick()
            assertEquals(DeliveryPermit.CPU_ONLY, g.permit)
        }
        assertEquals("丢掉 0.9，用基础图补算一次", listOf(7L to 0.1f), s.out)
        assertEquals(1, s.baseRuns.get())
        routes.tick()
        assertEquals(RouteController.State.CPU_HOLD, g.state)
        s.block(a, 7)
        assertEquals("同一序号不再输出第二次", 1, s.out.size)
    }

    @Test fun hardErrorsAreReportedEvenWhenTheBlockItselfIsLost() {
        val quick = Role("quick")
        assertTrue(quick.install())
        val s = Synth()
        lateRun(s, quick, 1, error = true) { clock.addAndGet(h / 2) }
        assertEquals("预算内补算", listOf(1L to 0.1f), s.out)
        routes.tick()
        assertEquals(RouteController.Reason.HARD_ERROR, quick.route!!.lastReason)
        assertEquals("同一步里确认 CPU 已接管", RouteController.State.CPU_HOLD, quick.route!!.state)
        assertTrue(routes.withdraw())

        val slow = Role("slow")
        assertTrue(slow.install())
        lateRun(s, slow, 2, error = true) { clock.addAndGet(h + 1) }
        assertEquals("超预算：按缺块处理", 2L to 0f, s.out.last())
        assertEquals("只补算过第一块", 1, s.baseRuns.get())
        routes.tick()
        assertEquals("块虽然丢了，硬错照样触发回落", RouteController.State.REQUESTED, slow.route!!.state)
        assertEquals(1L, slow.route!!.fallbacks)
        assertEquals(2, s.hardErrors.get())
    }

    @Test fun stoppingDuringARunDropsTheResultWithoutRecomputingOrTouchingState() {
        for (error in listOf(false, true)) {
            val sup = supervisor(tickMs = 3_600_000L)
            val a = Role("A")
            assertTrue(a.install(sup))
            val s = Synth()
            lateRun(s, a, 1, error = error) {
                clock.addAndGet(h / 2)
                sup.stop()
                assertEquals("停机不强关在跑的会话", 0, a.closes.get())
            }
            assertTrue("停机后什么都不写", s.out.isEmpty())
            assertEquals("也不补算", 0, s.baseRuns.get())
            assertEquals("停机期间的错误不记失败", 0, s.hardErrors.get())
            sup.tick()
            assertEquals(RouteController.State.STOPPING, a.route!!.state)
            assertTrue("候选仍由会话收尾时关", a.route!!.lease.retire(1_000))
            assertEquals(1, a.closes.get())
            assertTrue(sup.awaitExit(5_000))
        }
    }

    @Test fun healthyCandidateBlocksPassThroughAndASwapKeepsTheInFlightOne() {
        val a = Role("A")
        assertTrue(a.install())
        val s = Synth()
        for (seq in 1L..20L) {
            s.block(a, seq)
            routes.tick()
        }
        assertEquals((1L..20L).map { it to 0.9f }, s.out.toList())
        val swapped = CountDownLatch(1)
        lateRun(s, a, 21) {
            thread(isDaemon = true) {
                assertTrue(routes.withdraw(5_000))
                swapped.countDown()
            }
            waitFor("租约已撤，等在途推理退出") { !a.route!!.lease.routed }
            assertEquals("在途那块还没退出，不关", 0, a.closes.get())
        }
        assertTrue(swapped.await(5, TimeUnit.SECONDS))
        assertEquals(1, a.closes.get())
        assertEquals("切角色不丢块：在途那块照常输出一次", 21, s.out.size)
        s.block(a, 22)
        assertEquals("退掉候选后旧角色由基础图继续出声", 22L to 0.1f, s.out.last())
        assertEquals("CPU", label.get())
    }

    @Test fun slowBackgroundWorkNeverDelaysTheWatchdog() {
        val sup = supervisor(tickMs = 5L, now = { System.nanoTime() / 1_000_000 })
        val a = Role("A")
        assertTrue(a.install(sup))
        val release = CountDownLatch(1)
        assertTrue("编译 / 探测占着工作线程", sup.submit { release.await() })
        a.route!!.slots.runStarted(a.route!!.epoch, System.nanoTime() / 1_000_000)
        waitFor("看门狗照常在 2H 后回落") { a.route!!.permit == DeliveryPermit.CPU_ONLY }
        waitFor("4H 照常升级") { statuses.any { it.contains("超过 4 倍块长") } }
        assertNotNull(sup.summary())
        release.countDown()
        sup.stop()
        assertTrue(sup.awaitExit(5_000))
    }

    @Test fun engineDecidesDeliveryBeforePhaseTailAndRing() {
        val engine = File("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        val task = engine.substringAfter("val generator = generatorAtFeature").substringBefore("} catch (t: Throwable) {")
        val order = listOf("runNetG(generator, id, phone, pitch, pitchf, hop, stream) ?: return@execute", "phaseCarry.advance(", "val written = emit(", "routeSynth.delivered(generator.route, complete = written == config.tier.blockSamples)")
            .map { task.indexOf(it) }
        assertTrue("判定 → 相位 → 写环 → 报告送达：$order", order.all { it >= 0 } && order == order.sorted())
        assertEquals("两处写环都先领序号", 2, engine.split("if (routeSynth.claim(seq)) onOutput(output)").size - 1)
        assertEquals("没有绕过的写环", 2, engine.split("onOutput(output)").size - 1)
        assertEquals("NPU 标签只在安装候选时写", 1, engine.split("backendInUse = ProviderProfile.backendLabel(").size - 1)
        val stop = engine.substringAfter("fun stop(silent: Boolean = false) {").substringBefore("running = false")
        assertTrue("停机先进路由边界", stop.contains("routes.stop()"))
        val exit = engine.substringAfter("private fun closeSessionsWhenWorkersExit()").substringBefore("\n    }\n")
        val tail = exit.substringAfter("synExec.awaitTermination(")
        assertTrue("基础图先关，再等探测退出，最后通知", tail.indexOf("closeSessions()") in 0 until tail.indexOf("while (!routes.isTerminated)") &&
            tail.indexOf("while (!routes.isTerminated)") < tail.indexOf("notifyWorkersExited()"))
        assertTrue("已要求关闭的会话不再接收候选", engine.substringAfter("fun adoptCandidate(").substringBefore("private val ortPhaseLocked").contains("if (closeRequested.get() || closed.get()) return@synchronized null"))
        val preview = File("src/main/java/com/rvc/app/AppAudioPreview.kt").readText().replace("\r\n", "\n")
        assertTrue("送达以输出环真正收下的采样数为准", preview.contains("val written = tripleSession.outlet.write(gone, output, mark)"))
    }
}
