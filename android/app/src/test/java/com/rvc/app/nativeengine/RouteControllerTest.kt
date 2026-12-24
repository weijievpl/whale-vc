package com.rvc.app.nativeengine

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-107 C1（Astra v0.9.6 规格 3.3 / 2B）：失速判定、回落状态机、每 seq 至多一次、生成器额度。 */
class RouteControllerTest {
    private val h = 300L
    private fun active(): RouteController = RouteController(h).also { it.beginProbe(); it.activate() }
    private fun sample(c: RouteController, seq: Long, cost: Float = 100f, lag: Float = 50f, wait: Float = 10f, depth: Int = 1,
                       under: Long = 0, voiced: Boolean = true, err: Boolean = false, epoch: Long = c.routeEpoch) =
        c.onBlock(RouteController.BlockSample(epoch, seq, voiced, cost, lag, wait, depth, under, err))

    @Test fun threeSlowBlocksInFiveTriggerExactlyOneFallback() {
        val c = active()
        assertEquals(RouteController.Action.None, sample(c, 1, cost = 400f))
        assertEquals(RouteController.Action.None, sample(c, 2))
        assertEquals(RouteController.Action.None, sample(c, 3, cost = 400f))
        assertEquals("静音块不计入", RouteController.Action.None, sample(c, 4, cost = 999f, voiced = false))
        assertEquals("旧代次的块不计入", RouteController.Action.None, sample(c, 5, cost = 999f, epoch = 0))
        val a = sample(c, 6, cost = 400f)
        assertEquals(RouteController.Action.RequestFallback(1, RouteController.Reason.SLOW_COST), a)
        assertEquals(RouteController.State.REQUESTED, c.state)
        assertEquals("同代次只请求一次", RouteController.Action.None, sample(c, 7, cost = 999f))
        assertEquals(1L, c.fallbacks)
        val ok = active()
        repeat(20) { assertEquals("5 块里只有 2 块慢：不回落", RouteController.Action.None, sample(ok, it.toLong(), cost = if (it % 5 < 2) 400f else 100f)) }
    }

    @Test fun lagGrowthWaitUnderrunAndHardErrorsTrigger() {
        val lag = active()
        sample(lag, 1, lag = 700f, depth = 1)
        assertEquals(RouteController.Action.None, sample(lag, 2, lag = 700f, depth = 2))
        assertEquals(RouteController.Action.RequestFallback(1, RouteController.Reason.LAG_GROWTH), sample(lag, 3, lag = 700f, depth = 3))
        val wait = active()
        assertEquals(RouteController.Action.None, sample(wait, 1, wait = 200f, under = 1))
        assertEquals(RouteController.Action.RequestFallback(1, RouteController.Reason.WAIT_UNDERRUN), sample(wait, 2, wait = 200f, under = 2))
        val noUnder = active()
        repeat(5) { assertEquals("等待长但没有新增欠载：不回落", RouteController.Action.None, sample(noUnder, it.toLong(), wait = 200f, under = 0)) }
        val err = active()
        assertEquals("硬错误立即触发（含静音块）", RouteController.Action.RequestFallback(1, RouteController.Reason.HARD_ERROR), sample(err, 1, voiced = false, err = true))
    }

    @Test fun watchdogRequestsAt2HAndEscalatesAt4HWithoutClaimingRecovery() {
        val c = active()
        c.runStarted(c.routeEpoch, nowMs = 1_000)
        assertEquals(RouteController.Action.None, c.tick(1_000 + 2 * h))
        assertEquals(RouteController.Action.RequestFallback(1, RouteController.Reason.RUN_TIMEOUT), c.tick(1_001 + 2 * h))
        assertEquals(RouteController.State.REQUESTED, c.state)
        assertEquals(RouteController.Action.None, c.tick(1_000 + 3 * h))
        assertEquals(RouteController.Action.EscalateStuck(1), c.tick(1_001 + 4 * h))
        assertEquals("未返回的 run：绝不虚报已恢复", RouteController.State.STUCK, c.state)
        assertFalse("卡住后迟到的确认无权改状态", c.confirmCpu(1))
    }

    @Test fun confirmationsAreEpochBoundAndStopWins() {
        val c = active()
        sample(c, 1, err = true)
        assertFalse("迟到 / 错代次的确认无效", c.confirmCpu(0))
        assertTrue(c.confirmCpu(1))
        assertEquals(RouteController.State.CPU_HOLD, c.state)
        assertEquals("CPU_HOLD 不自动升回", RouteController.Action.None, sample(c, 2, cost = 999f))
        val s = active()
        s.stop()
        assertEquals(RouteController.Action.None, sample(s, 1, err = true))
        assertFalse("停机优先：确认被拒", s.confirmCpu(1))
        s.baseReady()
        assertEquals("停机后不被重新拉起", RouteController.State.STOPPING, s.state)
        val probe = RouteController(h)
        assertTrue(probe.beginProbe())
        probe.probeFailed()
        assertEquals("探测失败留在基础图", RouteController.State.BASE_READY, probe.state)
    }

    /** T-110 P1-4：判定从控制器移到合成侧的 [RouteSynth]（只读控制端发布的许可）；并发 / 时序见 RouteGenerationTest。 */
    @Test fun eachSeqIsDeliveredAtMostOnceAndRevokedCandidatesAreDropped() {
        val g = RouteGeneration(1, CandidateLease("npu") {}, h)
        val synth = RouteSynth()
        fun run(seq: Long): Float? = synth.produce(g, seq, { 0L }, { _: String -> floatArrayOf(0.9f) }, {}) { floatArrayOf(0.1f) }?.get(0)
        assertEquals(0.9f, run(1))
        assertTrue(synth.claim(1))
        assertFalse("同一 seq 不交付第二次", synth.claim(1))
        assertFalse("乱序旧块不交付", synth.claim(0))
        assertEquals(0.9f, synth.produce(g, 2, { 0L }, { _: String -> floatArrayOf(0.9f) }, {}) { floatArrayOf(0.1f) }?.get(0))
        // 推理途中被撤销：迟到结果丢弃，CPU 补算的同一 seq 可以交付一次。
        assertEquals(0.1f, synth.produce(g, 2, { 0L }, { _: String -> g.isolate(); floatArrayOf(0.9f) }, {}) { floatArrayOf(0.1f) }?.get(0))
        assertFalse(synth.fromCandidate)
        assertTrue(synth.claim(2))
        assertFalse(synth.claim(2))
        assertTrue("只认真正写过的序号", synth.hasOutput(2) && !synth.hasOutput(3))
    }

    @Test fun epochsOnlyMoveForward() {
        val c = RouteController(h)
        assertTrue(c.beginProbe())
        assertEquals(7L, c.activate(7))
        assertEquals("用分配到的代次请求回落", RouteController.Action.RequestFallback(7, RouteController.Reason.HARD_ERROR), sample(c, 1, err = true))
        assertTrue(c.confirmCpu(7))
        c.baseReady()
        assertTrue(c.beginProbe())
        assertTrue("旧代次不能再启用", runCatching { c.activate(7) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(8L, c.activate())
    }

    @Test fun budgetNeverExceedsTwoAndNeverUnderflowsUnderConcurrency() {
        val b = GeneratorBudget()
        val base = b.tryAcquire("base")
        val cand = b.tryAcquire("candidate")
        assertNull("禁止三开", b.tryAcquire("third"))
        assertEquals(1L, b.rejected)
        assertTrue(b.release(cand))
        assertFalse("重复归还不下溢", b.release(cand))
        assertFalse(b.release(null))
        assertEquals(1, b.active)
        assertTrue(b.release(base))
        assertEquals(0, b.active)
        val pool = Executors.newFixedThreadPool(8)
        val done = CountDownLatch(400)
        repeat(400) {
            pool.execute {
                b.tryAcquire("x")?.let { t -> Thread.yield(); b.release(t); b.release(t) }
                done.countDown()
            }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdown()
        assertTrue("并发下峰值 ≤ 2：${b.peak}", b.peak <= GeneratorBudget.MAX)
        assertEquals("全部归还、无下溢", 0, b.active)
    }

    @Test fun engineAccountsEverySessionAndReportsTheRoute() {
        val engine = File("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        // T-110 P1-1：原来固定「建完再登记」的断言，换成 GeneratorOwnershipTest 的真实计数 / 闩锁；这里只守接线——
        // 每一处建生成器会话都在占到额度之后，且全进程共用一本账。
        assertTrue("全进程共用一本账", engine.contains("private val generatorBudget = GeneratorBudget.process"))
        for (create in listOf("NativeOrtLoad.create(env, genForUse, genIdentity)", "NativeOrtLoad.create(env, targetForUse, targetIdentity)")) {
            assertEquals(create, 1, engine.split(create).size - 1)
            val gate = engine.substringBefore(create).substringAfterLast("OwnedGenerator.reserve(", "")
            assertTrue("$create 在占到额度之后才执行", gate.contains("generatorBudget, ") && gate.length < 400)
        }
        assertEquals("NPU 候选只从所有权流程里建", 1, engine.split("NativeQnn.openSession(").size - 1)
        val flow = engine.substringAfter("CandidateFlow.run(").substringBefore("if (outcome is CandidateFlow.Outcome.Failed)")
        assertTrue(flow.contains("budget = generatorBudget,") && flow.contains("open = { ctx -> inferenceThreads.creating(InferenceStage.SYNTH) { NativeQnn.openSession("))
        assertTrue("会话真正关闭后才归还额度", engine.contains("runCatching { base.close() }"))
        val telemetry = File("src/main/java/com/rvc/app/nativeengine/AudioTimelineTelemetry.kt").readText()
        assertTrue("缺测显示「未测」", telemetry.contains("routeSummary() }.getOrDefault(\"\").ifBlank { \"未测\" }"))
        val controller = File("src/main/java/com/rvc/app/nativeengine/RouteController.kt").readText()
        assertFalse("控制器不碰 Android / 音频环", controller.contains("import android") || controller.contains("OutputRing") || controller.contains("AudioTrack"))
    }
}
