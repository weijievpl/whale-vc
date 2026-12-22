/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.inject.InjectMode
import com.rvc.app.ui.design.WhaleStatusPillPolicy
import com.rvc.app.ui.design.WhaleTone

/**
 * Honest UI status and latency-metric projection policy (PR-A).
 *
 * Guarantees:
 * - Normal earback-only preview ([InjectMode.NORMAL]) is projected as healthy/calm, never red/orange fault.
 * - Unmeasured metrics are explicitly rendered as "未测" (never "流畅" before real blocks arrive,
 *   and never displaying bogus negative lag values).
 * - Latency口径 is explicit: single-block processing vs block budget vs queue lag p50 vs output ring buffer.
 */
object BusStatusProjection {
    data class ChannelPill(
        val label: String,
        val health: WhaleStatusPillPolicy.Health,
    )

    data class ChainSummary(
        val label: String,
        val tone: Tone,
    )

    data class InjectTile(
        val value: String,
        val on: Boolean,
        val warn: Boolean,
    )

    /** [tag] 是这一档在界面上的语气，标签与数值共用同一套颜色。 */
    enum class Tone(val tag: WhaleTone) {
        IDLE(WhaleTone.NEUTRAL),
        NORMAL(WhaleTone.OK),
        INFO(WhaleTone.INFO),
        WARN(WhaleTone.WARN),
        DANGER(WhaleTone.DANGER),
    }

    /**
     * 实时延迟卡的内容。【T-111】数值与名称拆开（[singleBlockValue] 等），首页按等分读数排版；
     * 整句形式（[singleBlockText] 等）给读屏用，口径与屏幕上完全一致。
     */
    data class LatencyView(
        val tone: Tone,
        val badgeLabel: String,
        val singleBlockValue: String,
        val queueLagValue: String,
        val budgetValue: String,
        val bufferNoteText: String,
    ) {
        val singleBlockText: String get() = "单块处理 $singleBlockValue"
        val queueLagText: String get() = "队列滞后 p50 $queueLagValue"
        val budgetText: String get() = "块预算 $budgetValue"
    }

    /** 没有真实测量值时一律写「未测」，绝不显示 0 或负数。 */
    private const val UNMEASURED = "未测"

    fun modeTitle(mode: InjectMode): String = when (mode) {
        InjectMode.SHIZUKU -> "Shizuku"
        InjectMode.ROOT -> "Root"
        else -> "仅试听"
    }

    fun isInjectionFault(
        running: Boolean,
        injectMode: InjectMode,
        injectRunning: Boolean,
        hasTargets: Boolean,
    ): Boolean = running && injectMode != InjectMode.NORMAL && (!injectRunning || !hasTargets)

    const val INJECT_OPENING_PROGRESS = "正在建立注入通道…"

    /**
     * 【第一波 1b】首页 Hero 的页内进度（显示在示波器标签处）：变声引擎启动期优先，
     * 其次是正在建立注入通道；都没有则返回 null，示波器标签回到常规模式文案。
     */
    fun startProgress(engineStartStatus: String?, injectOpening: Boolean): String? = when {
        !engineStartStatus.isNullOrBlank() -> engineStartStatus
        injectOpening -> INJECT_OPENING_PROGRESS
        else -> null
    }

    /**
     * T-101：首页 Hero 的启动失败投影——未运行、也不在启动中，且有最近一次启动失败原因时返回该原因
     * （示波器标签显示它、状态字显示「启动失败」）；否则 null，照常显示「待命」。
     */
    fun startFailure(running: Boolean, starting: Boolean, engineStartError: String?): String? =
        engineStartError?.takeIf { !running && !starting && it.isNotBlank() }

    /** 启动期 / 建链期注入尚未就绪是预期状态：Hero 不显示「注入断开」，等进度结束再如实判断。 */
    fun heroFault(injectFault: Boolean, startProgress: String?): Boolean = injectFault && startProgress == null

    const val STARTING_PILL = "正在启动变声…"

    fun channelPill(
        running: Boolean,
        injectOpening: Boolean,
        injectRunning: Boolean,
        injectMode: InjectMode,
        hasTargets: Boolean,
        starting: Boolean = false,
    ): ChannelPill {
        val isNormal = injectMode == InjectMode.NORMAL
        val fault = isInjectionFault(running, injectMode, injectRunning, hasTargets)
        val title = modeTitle(injectMode)
        return when {
            injectOpening -> ChannelPill("正在建立通道…", WhaleStatusPillPolicy.Health.Warn)
            running && injectRunning && !fault -> ChannelPill("$title 注入中", WhaleStatusPillPolicy.Health.Normal)
            // 【第一波 2】引擎启动期注入尚未建立是预期状态：显示「正在启动变声…」，不误报「注入未就绪」。
            starting -> ChannelPill(STARTING_PILL, WhaleStatusPillPolicy.Health.Warn)
            running && isNormal -> ChannelPill("试听运行 · 未注入", WhaleStatusPillPolicy.Health.Normal)
            running && fault -> ChannelPill("注入未就绪 · 点我排查", WhaleStatusPillPolicy.Health.Danger)
            !running && isNormal -> ChannelPill("待命 · 仅本机试听", WhaleStatusPillPolicy.Health.Idle)
            else -> ChannelPill("待命 · $title", WhaleStatusPillPolicy.Health.Idle)
        }
    }

    fun chainSummary(
        running: Boolean,
        rackEnabled: Boolean,
        injectMode: InjectMode,
        injectFault: Boolean,
    ): ChainSummary {
        val isNormal = injectMode == InjectMode.NORMAL
        return when {
            !running && !rackEnabled -> ChainSummary("待命 · 机架旁路", Tone.IDLE)
            !running -> ChainSummary("全部待命", Tone.IDLE)
            injectFault -> ChainSummary("注入未就绪", Tone.DANGER)
            isNormal -> ChainSummary("试听运行 · 未向其他应用注入", Tone.INFO)
            !rackEnabled -> ChainSummary("运行中 · 机架旁路", Tone.NORMAL)
            else -> ChainSummary("全链活跃", Tone.NORMAL)
        }
    }

    fun injectTile(
        running: Boolean,
        injectRunning: Boolean,
        injectMode: InjectMode,
        injectStats: String,
    ): InjectTile = when {
        !running -> InjectTile("未运行", on = false, warn = false)
        injectRunning -> InjectTile(injectStats, on = true, warn = false)
        injectMode == InjectMode.NORMAL -> InjectTile("未向其他应用注入", on = false, warn = false)
        else -> InjectTile("注入未建立", on = false, warn = true)
    }

    fun latencyView(
        running: Boolean,
        inferenceBlockMs: Long,
        lagP50Ms: Long,
        blockBudgetMs: Int,
        outRingMs: Int,
    ): LatencyView {
        val safeBudget = blockBudgetMs.coerceAtLeast(1)
        val budgetLabel = "$safeBudget ms"
        if (!running) {
            return LatencyView(
                tone = Tone.IDLE,
                badgeLabel = "待机",
                singleBlockValue = UNMEASURED,
                queueLagValue = UNMEASURED,
                budgetValue = budgetLabel,
                bufferNoteText = "开始变声后显示实测值",
            )
        }
        val validWork = inferenceBlockMs.takeIf { it > 0L }
        val validLag = lagP50Ms.takeIf { it > 0L }
        if (validWork == null && validLag == null) {
            return LatencyView(
                tone = Tone.INFO,
                badgeLabel = "等待首块",
                singleBlockValue = UNMEASURED,
                queueLagValue = UNMEASURED,
                budgetValue = budgetLabel,
                bufferNoteText = "输出缓冲 ${outRingMs.coerceAtLeast(0)} ms · 等待第一块语音",
            )
        }
        val measured = validWork ?: validLag ?: 0L
        val tightThreshold = (safeBudget * 70L) / 100L
        val (tone, badge) = when {
            measured <= tightThreshold -> Tone.NORMAL to "余量充足"
            measured <= safeBudget.toLong() -> Tone.WARN to "预算吃紧"
            else -> Tone.DANGER to "超预算"
        }
        return LatencyView(
            tone = tone,
            badgeLabel = badge,
            singleBlockValue = validWork?.let { "$it ms" } ?: UNMEASURED,
            queueLagValue = validLag?.let { "$it ms" } ?: UNMEASURED,
            budgetValue = budgetLabel,
            bufferNoteText = "输出缓冲 ${outRingMs.coerceAtLeast(0)} ms · 不含系统音频链路",
        )
    }
}
