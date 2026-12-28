package com.rvc.app.nativeengine

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-108 N2（Astra v0.9.6 规格 3.3）：双会话路由束 + ≤ 20 ms 控制线程驱动 C1 失速回落闭环。 */
class RouteBundleTest {
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test fun candidateIsUsedOnlyWhileRoutedAndClosedExactlyOnceAfterRunsExit() {
        val closes = AtomicInteger()
        val lease = CandidateLease("npu") { closes.incrementAndGet() }
        assertTrue(lease.present && lease.routed)
        assertSame("npu", lease.acquire())
        lease.revoke()
        assertNull("撤销后下一块起走基础图", lease.acquire())
        assertFalse("还有一个在用的 run：超时不关、不并发关", lease.retire(timeoutMs = 5, sleep = {}, nowMs = run { var t = 0L; { t += 3; t } }))
        assertEquals(0, closes.get())
        lease.release()
        assertTrue(lease.retire(5))
        assertTrue(lease.retire(5))
        assertEquals("只关一次", 1, closes.get())
        assertFalse(lease.present)
        lease.route()
        assertNull("关了就不能再路由", lease.acquire())
        val empty = CandidateLease<String>(null) { fail() }
        assertFalse(empty.present || empty.routed)
        assertNull(empty.acquire())
        assertTrue("没有候选时退役立即完成", empty.retire(0))
    }

    private fun fail(): Nothing = throw AssertionError("不应关闭")

    @Test fun retiringNeverClosesUnderAConcurrentRun() {
        repeat(20) {
            val inUse = AtomicInteger()
            val closedWhileBusy = AtomicBoolean(false)
            val lease = CandidateLease("npu") { if (inUse.get() > 0) closedWhileBusy.set(true) }
            val stop = AtomicBoolean(false)
            val synth = Thread {
                while (!stop.get()) {
                    if (lease.acquire() != null) {
                        inUse.incrementAndGet()
                        Thread.yield()
                        inUse.decrementAndGet()
                        lease.release()
                    }
                }
            }
            synth.start()
            Thread.sleep(2)
            assertTrue(lease.retire(2_000))
            stop.set(true)
            synth.join(2_000)
            assertFalse("关闭时没有在用的 run", closedWhileBusy.get())
            assertEquals(0, lease.inUse)
        }
    }

    @Test fun slotsAreLockFreeOrderedAndBounded() {
        val slots = RouteSlots(capacity = 4)
        val seen = ArrayList<Long>()
        var cursor = slots.drain(0) { s, _, _, _, _, _, _, _, _ -> seen += s }
        assertEquals(0L, cursor)
        for (i in 1L..6L) slots.write(i, 1, 10f, 5f, 1f, 1, 0, voiced = true, hardError = i == 6L)
        val errs = ArrayList<Boolean>()
        cursor = slots.drain(cursor) { s, _, _, _, _, _, _, _, err -> seen += s; errs += err }
        assertEquals("落后超过容量只读最新的 capacity 条", listOf(3L, 4L, 5L, 6L), seen)
        assertEquals(listOf(false, false, false, true), errs)
        assertEquals(6L, cursor)
        slots.runStarted(7, 1000)
        assertEquals(1000L, slots.runStartMs)
        slots.runFinished()
        assertEquals(-1L, slots.runStartMs)
        slots.cpuDelivered(7)
        assertEquals(7L, slots.cpuDeliveredEpoch)
    }

    private class Harness(h: Long = 300) {
        val controller = RouteController(h).also { it.beginProbe(); it.activate() }
        val slots = RouteSlots()
        var fallbacks = ArrayList<RouteController.Reason>()
        var stuck = 0
        var confirmed = 0
        val loop = RouteLoop(controller, slots, { fallbacks += it }, { stuck++ }, { confirmed++ })
        var seq = 0L
        fun block(cost: Float, err: Boolean = false) = slots.write(++seq, controller.routeEpoch, cost, 50f, 5f, 1, 0, true, err)
    }

    @Test fun loopTurnsSlowBlocksIntoOneFallbackAndConfirmsTheCpuTakeover() {
        val t = Harness()
        repeat(2) { t.block(400f) }
        t.loop.step(0)
        assertTrue(t.fallbacks.isEmpty())
        t.block(400f)
        t.loop.step(20)
        assertEquals(listOf(RouteController.Reason.SLOW_COST), t.fallbacks)
        t.block(999f)
        t.loop.step(40)
        assertEquals("同代次只回落一次", 1, t.fallbacks.size)
        assertEquals(0, t.confirmed)
        t.slots.cpuDelivered(t.controller.routeEpoch)
        t.loop.step(60)
        assertEquals("首个合格 CPU 块送达后才确认", 1, t.confirmed)
        assertEquals(RouteController.State.CPU_HOLD, t.controller.state)
        t.loop.step(80)
        assertEquals("只确认一次", 1, t.confirmed)
    }

    @Test fun hardErrorsAndUnreturnedRunsAreCaughtByTheWatchdog() {
        val err = Harness()
        err.block(10f, err = true)
        err.loop.step(0)
        assertEquals(listOf(RouteController.Reason.HARD_ERROR), err.fallbacks)
        val hang = Harness(h = 300)
        hang.slots.runStarted(hang.controller.routeEpoch, 1_000)
        hang.loop.step(1_500)
        assertTrue(hang.fallbacks.isEmpty())
        hang.loop.step(1_601)
        assertEquals("2H 未返回：请求回落", listOf(RouteController.Reason.RUN_TIMEOUT), hang.fallbacks)
        hang.loop.step(2_201)
        assertEquals("4H 仍未返回：升级卡住", 1, hang.stuck)
        hang.slots.cpuDelivered(hang.controller.routeEpoch)
        hang.loop.step(2_300)
        assertEquals("卡住后迟到的 CPU 块不算恢复", 0, hang.confirmed)
    }

    @Test fun controlThreadRunsAtLeastEvery20msIndependentOfTelemetry() {
        val engine = src("nativeengine/NativeRvcEngine.kt")
        val tick = Regex("const val ROUTE_TICK_MS = (\\d+)L").find(engine)!!.groupValues[1].toLong()
        assertTrue("≤ 20 ms", tick in 1..20)
        // T-110 P1-2 / P1-3：定时线程与心跳 / 撤销 / 确认移进 RouteGeneration.kt，行为由 RouteGenerationTest 覆盖；这里守接线。
        val route = src("nativeengine/RouteGeneration.kt")
        assertTrue(route.contains("exec.scheduleAtFixedRate({ runCatching { tick() } }, tickMs, tickMs, TimeUnit.MILLISECONDS)"))
        assertTrue(engine.contains("RouteSupervisor<LiveCandidate>(\n        config.tier.blockMs.toLong(), ROUTE_TICK_MS,"))
        assertFalse("与遥测解耦", route.contains("telemetry?.") || route.contains("AudioTimelineTelemetry"))
        assertFalse("控制器只有控制线程碰", route.substringAfter("internal class RouteSynth").substringBefore("internal class RouteSupervisor").contains("controller"))
        val run = engine.substringAfter("private fun runNetG(").substringBefore("private fun runOrt(")
        assertTrue("run 前后写看门狗心跳", run.contains("routeSynth.produce(") && route.contains("route.slots.runStarted(route.epoch, started)") && route.contains("route.slots.runFinished()"))
        assertTrue("截长补短前校验精确长度", run.contains("if (y.size != expected) throw NativeEngineException("))
        val load = engine.substringAfter("private fun loadGeneratorSession(").substringBefore("private fun ensureHotSwapCurrent(")
        assertTrue("切角色先退 A 的候选", load.indexOf("retireCandidateForSwap(old)") in 0 until load.indexOf("StreamQdqRole.open(request.roleDir)"))
        assertFalse("加载期间不再同步建 B 的候选（防三开）", load.contains("NativeQnn.openSession("))
        assertTrue("切换生效后后台探测 B 的候选", engine.substringAfter("private fun applyGeneratorSession(").substringBefore("\n    }\n").contains("probeCandidateLater(candidate)"))
        val probe = engine.substringAfter("private fun probeCandidateLater(").substringBefore("/** T-108 N2：最近一次 QNN 准入")
        // T-110 P1-1：占不到额度就不建，由 CandidateFlow 保证（GeneratorOwnershipTest 行为覆盖）。
        assertTrue("候选单独占额度，拿不到不建", probe.contains("budget = generatorBudget,") && probe.contains("quotaWaitMs = CANDIDATE_QUOTA_WAIT_MS,"))
        val stop = engine.substringAfter("fun stop(silent: Boolean = false) {").substringBefore("val wasRunning = running")
        assertTrue("停机优先：先停路由（控制线程、探测与许可在同一边界里收）", stop.contains("routes.stop()"))
        val slotHead = "if (route != null && routeSynth.fromCandidate) {\n                            val emitMs"
        assertTrue(engine.contains(slotHead))
        val slotWrite = engine.substringAfter(slotHead).substringBefore("if (Log.isLoggable(TAG, Log.DEBUG))")
        assertFalse("合成线程写槽零分配", slotWrite.contains("FloatArray(") || slotWrite.contains("listOf(") || slotWrite.contains("\"$"))
        val closeIdle = engine.substringAfter("fun closeWhenIdle() {").substringBefore("\n        }\n    }")
        assertTrue("基础租约清零后候选只关一次", closeIdle.contains("runCatching { candidate.retire(0L) }"))
    }

    @Test fun endToEndStallFallsBackAndRetiresTheCandidateOffTheSynthThread() {
        val closes = AtomicInteger()
        val lease = CandidateLease("npu") { closes.incrementAndGet() }
        val t = Harness()
        val retired = CountDownLatch(1)
        val loop = RouteLoop(t.controller, t.slots, { lease.revoke() }, { lease.revoke() }, {
            Thread { if (lease.retire(1_000)) retired.countDown() }.start()
        })
        // 合成线程：候选慢块 ×3 → 控制线程撤销 → 下一块走 CPU 并报告 → 控制线程确认并在后台关候选。
        repeat(3) {
            val q = lease.acquire()
            assertSame("npu", q)
            t.slots.write(it.toLong() + 1, t.controller.routeEpoch, 500f, 50f, 5f, 1, 0, true, false)
            lease.release()
        }
        loop.step(0)
        assertFalse(lease.routed)
        assertNull(lease.acquire())
        if (lease.present && !lease.routed) t.slots.cpuDelivered(t.controller.routeEpoch)
        loop.step(20)
        assertTrue(retired.await(2, TimeUnit.SECONDS))
        assertEquals(1, closes.get())
        assertEquals(RouteController.State.CPU_HOLD, t.controller.state)
    }
}
