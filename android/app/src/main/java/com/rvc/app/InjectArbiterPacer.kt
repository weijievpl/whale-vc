/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 【性能 P8】按需注入仲裁的「什么时候读一次录音活动」调度（纯 JVM，可单测）。
 *
 * 旧行为：每秒通过 Shizuku / su 拉起一次 `dumpsys audio | sed`，不管有没有人在录音。
 * 事件驱动：系统录音状态一变（任何 App 开始 / 停止 / 被静音），RecordingActivityWatcher 唤醒一次，
 * 去抖后读一次录音活动拿权威的 uid / 包名；平时只做 [FALLBACK_MS] 一次的低频兜底，
 * 仲裁器开着注入且目标已停时，在冷却到期那一刻补读一次以便按时关闭。
 *
 * 不变量：
 * - 调度只看录音事件与时间，不看亮灭屏 / 前后台：灭屏通话、锁屏发语音照常接管，兜底也照常跑。
 * - 任意两次读之间至少隔 [MIN_SPACING_MS]（读失败后的重试至少隔 [RETRY_MS]，冷却补读至少隔 [LEGACY_POLL_MS]），
 *   事件风暴也不会比旧的每秒轮询更密。
 * - 开发者开关关闭或录音回调注册失败时，完全回到旧的每秒轮询。
 * - 谁是目标、开不开、关不关仍然只由 InjectArbiter 决定（含 #120 排除 uid=2000 shell 麦），本类只管节拍。
 */
object InjectArbiterPacer {
    const val KEY_EVENT_DRIVEN = "perf_arbiter_event_driven"

    /** 旧的每秒轮询（开关关闭 / 回调不可用时的行为，也是变声未运行时的空转检查间隔）。 */
    const val LEGACY_POLL_MS = InjectArbiter.POLL_MS
    /** 录音事件去抖：start / update 往往成串到达，合并成一次读。 */
    const val EVENT_DEBOUNCE_MS = 150L
    /** 两次读之间的最小间隔。 */
    const val MIN_SPACING_MS = 500L
    /** 读失败（Shizuku / su 暂时不可用）后带着待读事件重试的间隔。 */
    const val RETRY_MS = 2_000L
    /** 低频兜底：万一漏了回调，最迟这么久也会读一次。 */
    const val FALLBACK_MS = 10_000L
    /** tickArbiter 返回值：不用提前补读（既不在冷却，也没有缓着的接管）。 */
    const val NO_CLOSE_DUE = -1L

    data class State(
        /** 开关打开且录音回调已注册。 */
        val eventDriven: Boolean = false,
        /** 上次读（或空转检查）结束的时间（单调时钟）。 */
        val lastReadMs: Long = 0L,
        val lastReadOk: Boolean = true,
        /** 收到录音变化事件、还没成功读过的最早时间；null = 没有待读事件。 */
        val pendingSinceMs: Long? = null,
        /** 该补读一次的时间：冷却到期好按时关闭，或缓着的接管好按时动手；null = 都没有。 */
        val closeDueMs: Long? = null,
        /** 上一拍变声没在运行（只做廉价的空转检查，不读录音活动）。 */
        val idle: Boolean = false,
    )

    /** 仲裁开始：带一个待读事件，开始后尽快读一次（目标可能早已在录音）。 */
    fun start(nowMs: Long): State = State(lastReadMs = nowMs, pendingSinceMs = nowMs)

    fun onEvent(s: State, nowMs: Long): State = if (s.pendingSinceMs != null) s else s.copy(pendingSinceMs = nowMs)

    fun dueAtMs(s: State): Long {
        if (s.idle || !s.eventDriven) return s.lastReadMs + LEGACY_POLL_MS
        var due = s.lastReadMs + FALLBACK_MS
        val pendingSince = s.pendingSinceMs
        if (pendingSince != null) {
            val spacing = if (s.lastReadOk) MIN_SPACING_MS else RETRY_MS
            due = minOf(due, maxOf(pendingSince + EVENT_DEBOUNCE_MS, s.lastReadMs + spacing))
        }
        val closeDue = s.closeDueMs
        if (closeDue != null) due = minOf(due, maxOf(closeDue, s.lastReadMs + LEGACY_POLL_MS))
        return due
    }

    /** 距下一次读还要等多久（≥0；0 = 现在就读）。 */
    fun waitMs(s: State, nowMs: Long): Long = (dueAtMs(s) - nowMs).coerceAtLeast(0L)

    /**
     * 读完一次。closeInMs：null = 读失败（保留待读事件稍后重试）；[NO_CLOSE_DUE] = 不用提前补读；≥0 = 过多久补读。
     */
    fun afterRead(s: State, nowMs: Long, closeInMs: Long?): State = if (closeInMs == null) {
        s.copy(lastReadMs = nowMs, lastReadOk = false, pendingSinceMs = s.pendingSinceMs ?: nowMs, idle = false)
    } else {
        s.copy(
            lastReadMs = nowMs,
            lastReadOk = true,
            pendingSinceMs = null,
            closeDueMs = if (closeInMs >= 0L) nowMs + closeInMs else null,
            idle = false,
        )
    }

    /** 变声没在运行：不读，记一个待读事件，开跑后的第一拍立刻补读。 */
    fun afterIdle(s: State, nowMs: Long): State =
        s.copy(lastReadMs = nowMs, pendingSinceMs = s.pendingSinceMs ?: nowMs, idle = true)

    /**
     * 更新「最近一次有目标在录音」的时间。事件驱动下目标持续录音时只有兜底读会刷新它（最久 10 秒前），
     * 如果目标停的那次读直接拿旧值比冷却，会跳过冷却立刻拆注入（微信连发语音时反复重建、连带杀 shell 并发麦）。
     * 所以事件驱动下看到「上次有目标、这次没了」时，以这次读为停止时刻起算冷却；旧的每秒轮询行为不变。
     */
    fun lastActiveAfterRead(
        eventDriven: Boolean,
        hadTargets: Boolean,
        hasTargets: Boolean,
        lastActiveMs: Long,
        nowMs: Long,
    ): Long = when {
        hasTargets -> nowMs
        eventDriven && hadTargets -> nowMs
        else -> lastActiveMs
    }
}
