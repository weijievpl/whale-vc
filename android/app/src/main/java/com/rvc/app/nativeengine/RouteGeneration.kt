/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** 控制端发布、合成端只读的交付许可：候选结果能不能写进输出环，只看这一个不可变值。 */
internal enum class DeliveryPermit { CANDIDATE, CPU_ONLY, STOPPED }

/**
 * T-110 P1-2：一代路由的完整快照（纯 JVM）——代次、候选租约、测量槽、运行心跳、CPU 确认、状态机都只属于这一代。
 *
 * 合成线程每块从租到的生成器会话读一次本对象，之后采样、心跳、确认全写进这同一个对象；换角色后旧块迟到的写入只落在
 * 旧对象里，新的一代从空白开始，不可能重放上一代的失速记录或确认。
 *
 * 控制侧方法（[step] / [isolate] / [close] / [stop]）只在 [RouteSupervisor] 的锁内调用；合成线程只读 [permit]、[lease]
 * 并写 [slots]，不取锁。
 */
internal class RouteGeneration<S : Any>(
    val epoch: Long,
    val lease: CandidateLease<S>,
    val hMs: Long,
    /** T-116：候选是 NPU 还是末级 FP32；只影响文案里怎么称呼它、退回的是什么。 */
    val kind: CandidateKind = CandidateKind.NPU,
) {
    val slots = RouteSlots()

    @Volatile var permit: DeliveryPermit = DeliveryPermit.CANDIDATE
        private set

    private val controller = RouteController(hMs).also {
        it.beginProbe()
        it.activate(epoch)
    }
    private var signals = 0
    private val loop = RouteLoop(
        controller, slots,
        onFallback = {
            isolate()
            signals = signals or FELL_BACK
        },
        onStuck = {
            isolate()
            signals = signals or STUCK
        },
        onCpuConfirmed = { signals = signals or CPU_CONFIRMED },
        onCpuDelivered = { signals = signals or CPU_DELIVERED },
    )

    val state: RouteController.State get() = controller.state
    val lastReason: RouteController.Reason? get() = controller.lastReason
    val fallbacks: Long get() = controller.fallbacks

    /** 控制线程：读新测量、跑看门狗，返回这一步发生的事（[FELL_BACK] 等位标志）。 */
    fun step(nowMs: Long): Int {
        if (permit == DeliveryPermit.STOPPED) return 0
        signals = 0
        loop.step(nowMs)
        return signals
    }

    /** 收回候选的交付许可：在途的那次推理返回后也不采用，下一块起走基础图。先收许可，再撤租约。 */
    fun isolate() {
        if (permit == DeliveryPermit.CANDIDATE) permit = DeliveryPermit.CPU_ONLY
        lease.revoke()
    }

    /** 切角色：候选已经退完，这一代结束（基础图照常出声）。 */
    fun close() {
        isolate()
        controller.stop()
    }

    /** 停机：在途结果一律作废，也不再补算。 */
    fun stop() {
        permit = DeliveryPermit.STOPPED
        lease.revoke()
        controller.stop()
    }

    fun summary(): String = controller.summary()

    companion object {
        const val FELL_BACK = 1
        const val STUCK = 2
        const val CPU_CONFIRMED = 4
        const val CPU_DELIVERED = 8
    }
}

/**
 * T-110 P1-4：合成线程的唯一出口判定（合成线程独占，单写者，不取锁）。
 *
 * 候选推理返回之后、更新相位 / 尾音 / 输出之前，在 [produce] 里判定一次：许可还在才采用；许可已收回的迟到结果直接丢弃，
 * 用时没超过一个块长就用基础图补算一次，超过了按缺块处理（抛错走已有的补静音）；已停机则什么都不输出。
 * 每个序号只有一次写环的机会（[claim]），CPU 块完整写进环之后才报给控制线程（[delivered]）。
 */
internal class RouteSynth {
    /** 本块采用的是候选（NPU / 末级 FP32）结果。 */
    var fromCandidate = false
    private var lastOutput = Long.MIN_VALUE

    /** 领取 [seq] 的写环资格；同一序号（或更旧的）只给一次。 */
    fun claim(seq: Long): Boolean {
        if (seq <= lastOutput) return false
        lastOutput = seq
        return true
    }

    fun hasOutput(seq: Long): Boolean = seq <= lastOutput

    /** 返回本块波形；null = 已停机，这一块不输出。 */
    inline fun <S : Any> produce(
        route: RouteGeneration<S>?,
        seq: Long,
        nowMs: () -> Long,
        candidate: (S) -> FloatArray,
        onHardError: (Throwable) -> Unit,
        base: () -> FloatArray,
    ): FloatArray? {
        fromCandidate = false
        val q = route?.lease?.acquire()
        if (route != null && q != null) {
            val started = nowMs()
            var wave: FloatArray? = null
            var error: Throwable? = null
            route.slots.runStarted(route.epoch, started)
            try {
                wave = candidate(q)
            } catch (t: Throwable) {
                error = t
            } finally {
                route.slots.runFinished()
                route.lease.release()
            }
            val tookMs = nowMs() - started
            val permit = route.permit
            if (permit == DeliveryPermit.STOPPED) return null
            if (error != null) {
                // 硬错：合成侧立刻撤租约，并当场记进本代的测量槽（不等本块输出成功）。
                route.lease.revoke()
                route.slots.write(seq, route.epoch, tookMs.toFloat(), 0f, 0f, 0, 0L, voiced = false, hardError = true)
                onHardError(error)
            } else if (wave != null && permit == DeliveryPermit.CANDIDATE) {
                fromCandidate = true
                return wave
            }
            if (tookMs > route.hMs) throw NativeEngineException("${route.kind.label} 结果用了 $tookMs ms，已经过期，没有采用")
        }
        return base()
    }

    /** 本块输出之后调用：[complete] = 整块都写进了输出环。撤销候选后的完整 CPU 块才算接管成功。 */
    fun delivered(route: RouteGeneration<*>?, complete: Boolean) {
        if (route != null && complete && !fromCandidate && !route.lease.routed) route.slots.cpuDelivered(route.epoch)
    }
}

/**
 * T-110 P1-2 / P1-3：路由的唯一生命周期边界（纯 JVM）。换代、安装候选、切角色、停机都在同一把锁里排队。
 *
 * - 停机先进 [stop]：标记停止、作废探测票、收回当前这一代的许可；此后 [submit] / [install] 一律拒绝，控制线程不会再被建起来。
 * - 每次安装分配只增不减的代次和全新的 [RouteGeneration]，最后一步才发布给合成线程。
 * - 定时线程只读数值槽、改许可，每 [tickMs] 一次；探测、编译、退役这些慢活在另一条线程上，不耽误看门狗。
 *
 * 锁内没有推理、没有关会话、没有文件操作；合成线程每块都不进这把锁。
 */
internal class RouteSupervisor<S : Any>(
    private val hMs: Long,
    private val tickMs: Long,
    /** 锁内回调，只准改字段：CPU 块已经写进输出环，或候选已经关完。 */
    private val onCpuInUse: () -> Unit,
    /** 锁外回调：给用户看的状态。 */
    private val onStatus: (String) -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val lock = Any()
    @Volatile private var stopping = false
    @Volatile private var ticket = 0L
    private var epochs = 0L
    private var current: RouteGeneration<S>? = null
    private var timer: ScheduledExecutorService? = null
    private var worker: ExecutorService? = null
    private var lastTickMs = -1L
    private var maxGapMs = 0L

    val isStopping: Boolean get() = stopping

    /** 开一次新的探测：之前没完成的探测全部作废。 */
    fun newTicket(): Long = synchronized(lock) { ++ticket }

    fun isCurrent(t: Long): Boolean = !stopping && ticket == t

    /** 慢活（探测 / 编译 / 退役）排到工作线程；停机后拒绝。 */
    fun submit(task: () -> Unit): Boolean = synchronized(lock) {
        if (stopping) return@synchronized false
        val w = worker ?: Executors.newSingleThreadExecutor { r -> Thread(r, "whale-route-work").apply { isDaemon = true } }.also { worker = it }
        w.execute { runCatching(task) }
        true
    }

    /**
     * 一次性提交候选：仍是当前这张票、没有停机、[accept] 通过、会话还肯接收（[adopt] 非空）才成立。
     * 返回 false 时什么都没留下，候选由调用方关闭并归还额度。[publish] 是最后一步，之后合成线程才看得到这一代。
     */
    fun install(
        t: Long,
        accept: () -> Boolean,
        adopt: () -> CandidateLease<S>?,
        kind: CandidateKind = CandidateKind.NPU,
        publish: (RouteGeneration<S>) -> Unit,
    ): Boolean = synchronized(lock) {
        if (stopping || ticket != t || !accept()) return@synchronized false
        startTimerLocked()
        val lease = adopt() ?: return@synchronized false
        val next = RouteGeneration(++epochs, lease, hMs, kind)
        lastTickMs = -1L
        current = next
        publish(next)
        true
    }

    private fun startTimerLocked() {
        if (timer != null) return
        val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "whale-route-ctl").apply { isDaemon = true } }
        timer = exec
        // 与遥测开关解耦：关遥测照样回落。
        exec.scheduleAtFixedRate({ runCatching { tick() } }, tickMs, tickMs, TimeUnit.MILLISECONDS)
    }

    /** 控制线程每 [tickMs] 一次。 */
    internal fun tick() {
        var signals = 0
        var reason: RouteController.Reason? = null
        var kind = CandidateKind.NPU
        synchronized(lock) {
            val g = current
            if (stopping || g == null) {
                lastTickMs = -1L
                return
            }
            val now = nowMs()
            if (lastTickMs >= 0) maxGapMs = maxOf(maxGapMs, now - lastTickMs)
            lastTickMs = now
            signals = g.step(now)
            reason = g.lastReason
            kind = g.kind
            if (signals and RouteGeneration.CPU_DELIVERED != 0) onCpuInUse()
            // 首个完整 CPU 块已进输出环：等候选在用的推理退出后关闭并归还额度（工作线程等，不占看门狗）。
            if (signals and RouteGeneration.CPU_CONFIRMED != 0) submit { g.lease.retire(4 * hMs) }
        }
        if (signals == 0 || stopping) return
        if (signals and RouteGeneration.STUCK != 0) {
            onStatus("${kind.label} 推理超过 4 倍块长仍未返回，已停止采用它的结果；若一直没有声音，请停止变声并重启应用")
        } else if (signals and RouteGeneration.FELL_BACK != 0 && reason != RouteController.Reason.HARD_ERROR) {
            onStatus("${kind.label} 失速（${reason?.name}），正在改用${kind.fallback}")
        }
        if (signals and RouteGeneration.CPU_CONFIRMED != 0) onStatus("已改用${kind.fallback}，变声继续")
    }

    /**
     * 切角色前退掉当前候选：先作废进行中的探测、不再投新块，再等在用的推理真实退出并关完。等待期间看门狗照常盯着它。
     * [timeoutMs] 内没退出返回 false（不并发关）：候选保持隔离，由调用方拒绝热切。
     */
    fun withdraw(timeoutMs: Long = 4 * hMs): Boolean {
        val g = synchronized(lock) {
            ticket++
            current
        } ?: return true
        g.lease.revoke()
        if (!g.lease.retire(timeoutMs)) {
            synchronized(lock) { g.isolate() }
            return false
        }
        synchronized(lock) {
            if (current === g) {
                current = null
                g.close()
                onCpuInUse()
            }
        }
        return true
    }

    /** 停机优先于一切恢复操作；可重复调用，停了就不能再启用。 */
    fun stop() {
        synchronized(lock) {
            stopping = true
            ticket++
            current?.stop()
            current = null
            timer?.shutdownNow()
            worker?.shutdownNow()
        }
    }

    /** [stop] 之后：定时线程与进行中的探测 / 退役都已退出。 */
    val isTerminated: Boolean
        get() = synchronized(lock) { (timer?.isTerminated ?: true) && (worker?.isTerminated ?: true) }

    fun awaitExit(timeoutMs: Long): Boolean {
        val (t, w) = synchronized(lock) { timer to worker }
        t?.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
        w?.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
        return isTerminated
    }

    /** 报告头一行；没有候选在跑时为 null。 */
    fun summary(): String? = synchronized(lock) { current?.let { "${it.summary()} · 巡检最大间隔 $maxGapMs ms" } }
}
