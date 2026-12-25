/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.inject.InjectMode
import com.rvc.app.ui.design.WhaleStatusPillPolicy
import com.rvc.app.ui.design.WhaleTone

/**
 * 首页与页头的状态、延迟读数怎么说（纯 JVM，可单测）。
 *
 * - 仅试听（[InjectMode.NORMAL]）是正常状态，不标红；
 * - 没量到就写「未测」，量到之前不说「流畅」，也不显示负数；
 * - 一件事只说一遍：主卡说开没开，页头胶囊说通道，链路卡只报跑得顺不顺和图标说不了的事。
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

    /** 四个节点下面的小字；空着就是没有要补充的。麦克风没有可补充的，不占一格。 */
    data class StationNotes(val rack: String, val voice: String, val channel: String)

    /**
     * 延迟明细的内容。【T-111】数值与名称拆开（[singleBlockValue] 等），首页按等分读数排版；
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
        val singleBlockText: String get() = "$WORK_LABEL $singleBlockValue"
        val queueLagText: String get() = "$LAG_LABEL $queueLagValue"
        val budgetText: String get() = "$BLOCK_LABEL $budgetValue"
    }

    /** 声音一段一段地变：每段多长、变一段要多久、从这一段录满到送出去要多久（最近 30 段的中位数）。 */
    const val BLOCK_LABEL = "每段时长"
    const val WORK_LABEL = "处理用时"
    const val LAG_LABEL = "录满到送出"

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

    const val INJECT_OPENING_PROGRESS = "正在打开通道…"

    /** 开着变声，其他 App 却听不到：通道没打开，或者没有要接管的录音。 */
    const val CHANNEL_DOWN = "通道没接通"

    /**
     * 【第一波 1b】首页 Hero 的页内进度（显示在示波器标签处）：变声引擎启动期优先，
     * 其次是正在打开通道；都没有则返回 null，示波器标签回到常规模式文案。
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

    /** 启动、打开通道的那一两秒里通道还没接上是正常的：主卡不标红，等进度结束再如实判断。 */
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
        return when {
            injectOpening -> ChannelPill(INJECT_OPENING_PROGRESS, WhaleStatusPillPolicy.Health.Warn)
            running && injectRunning && !fault -> ChannelPill("通道已打开", WhaleStatusPillPolicy.Health.Normal)
            // 【第一波 2】引擎启动期通道还没接上是预期状态：显示「正在启动变声…」，不误报。
            starting -> ChannelPill(STARTING_PILL, WhaleStatusPillPolicy.Health.Warn)
            running && fault -> ChannelPill("$CHANNEL_DOWN · 点我排查", WhaleStatusPillPolicy.Health.Danger)
            isNormal -> ChannelPill("仅本机试听", if (running) WhaleStatusPillPolicy.Health.Normal else WhaleStatusPillPolicy.Health.Idle)
            else -> ChannelPill("${modeTitle(injectMode)} 通道", WhaleStatusPillPolicy.Health.Idle)
        }
    }

    /** 链路卡标题右边只报跑得顺不顺。没开时没什么可报；通道没接通时那一节自己标红，这里不再说一遍。 */
    fun chainSummary(running: Boolean, fault: Boolean, latency: LatencyView): ChainSummary? =
        if (!running || fault) null else ChainSummary(latency.badgeLabel, latency.tone)

    /** 只写图标和颜色说不了的事：机架是用户自己关的、变一段要多久、声音为什么没送给别的 App。 */
    fun stationNotes(
        running: Boolean,
        rackEnabled: Boolean,
        inferenceBlockMs: Long,
        fault: Boolean,
        injectMode: InjectMode,
    ): StationNotes = StationNotes(
        rack = if (rackEnabled) "" else "已关",
        voice = if (running && inferenceBlockMs > 0L) "$inferenceBlockMs ms" else "",
        channel = when {
            !running -> ""
            fault -> "没接通"
            injectMode == InjectMode.NORMAL -> "仅试听"
            else -> ""
        },
    )

    fun injectTile(
        running: Boolean,
        injectRunning: Boolean,
        injectMode: InjectMode,
        injectStats: String,
    ): InjectTile = when {
        !running -> InjectTile("未运行", on = false, warn = false)
        injectRunning -> InjectTile(injectStats, on = true, warn = false)
        injectMode == InjectMode.NORMAL -> InjectTile("仅本机试听", on = false, warn = false)
        else -> InjectTile(CHANNEL_DOWN, on = false, warn = true)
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
                badgeLabel = "待命",
                singleBlockValue = UNMEASURED,
                queueLagValue = UNMEASURED,
                budgetValue = budgetLabel,
                bufferNoteText = "开启变声后显示实测值",
            )
        }
        val validWork = inferenceBlockMs.takeIf { it > 0L }
        val validLag = lagP50Ms.takeIf { it > 0L }
        if (validWork == null && validLag == null) {
            return LatencyView(
                tone = Tone.INFO,
                badgeLabel = "测量中",
                singleBlockValue = UNMEASURED,
                queueLagValue = UNMEASURED,
                budgetValue = budgetLabel,
                bufferNoteText = "说句话就有读数",
            )
        }
        val measured = validWork ?: validLag ?: 0L
        val tightThreshold = (safeBudget * 70L) / 100L
        val (tone, badge) = when {
            measured <= tightThreshold -> Tone.NORMAL to "流畅"
            measured <= safeBudget.toLong() -> Tone.WARN to "有点吃力"
            else -> Tone.DANGER to "跟不上"
        }
        return LatencyView(
            tone = tone,
            badgeLabel = badge,
            singleBlockValue = validWork?.let { "$it ms" } ?: UNMEASURED,
            queueLagValue = validLag?.let { "$it ms" } ?: UNMEASURED,
            budgetValue = budgetLabel,
            bufferNoteText = "另有约 ${outRingMs.coerceAtLeast(0)} ms 播放缓冲，不含手机系统自身的延迟",
        )
    }
}
