/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.inject.InjectMode

/**
 * 虚拟麦通道抽屉的人话状态与选项适用性（纯 JVM，可单测；去 AI 味 V1）。
 *
 * 旧版顶部有一张点不动的「自动注入通道 + 48 kHz」说明卡，与「注入模式」「Shizuku 授权」「启用注入通道」
 * 把同一件事说了三遍。现在顶部只有一行大字状态 + 一行补充 + 唯一主开关；不适用当前模式的选项直接不渲染。
 */
object VmicChannelPolicy {
    enum class Tone { LIVE, READY, BUSY, OFF, WARN }

    data class Headline(val title: String, val detail: String, val tone: Tone, val showMainSwitch: Boolean)

    /** 分段控件：短标签，任何系统字号下都不截断。 */
    val MODES: List<Pair<InjectMode, String>> = listOf(
        InjectMode.SHIZUKU to "Shizuku",
        InjectMode.ROOT to "Root",
        InjectMode.NORMAL to "仅试听",
    )

    private val NO_ROOT = setOf("", "none", "无", "检测中", "检测失败", "unknown")

    fun rootAvailable(rootType: String?): Boolean = rootType?.trim()?.lowercase()?.let { it !in NO_ROOT } ?: false

    fun headline(
        mode: InjectMode,
        injectRunning: Boolean,
        injectOpening: Boolean,
        injectAuto: Boolean,
        liveTargets: List<String>,
        shizukuGranted: Boolean,
        rootAvailable: Boolean,
    ): Headline = when {
        mode == InjectMode.NORMAL -> Headline("仅本机试听", "不接管其他 App 的麦克风，对方会听到原声", Tone.OFF, showMainSwitch = false)
        injectOpening -> Headline("正在建立通道…", if (mode == InjectMode.ROOT) "Root" else "Shizuku", Tone.BUSY, showMainSwitch = true)
        injectRunning && liveTargets.isNotEmpty() -> Headline("正在接管", liveTargets.joinToString(" / "), Tone.LIVE, showMainSwitch = true)
        injectRunning && injectAuto -> Headline("待命", "目标 App 开麦时自动接管", Tone.READY, showMainSwitch = true)
        injectRunning -> Headline("已接管麦克风", "所有录音都会听到变声后的声音", Tone.LIVE, showMainSwitch = true)
        mode == InjectMode.SHIZUKU && !shizukuGranted -> Headline("未启用", "需要先在 Shizuku 里授权鲸变", Tone.WARN, showMainSwitch = true)
        mode == InjectMode.ROOT && !rootAvailable -> Headline("未启用", "没有获取到 Root 权限", Tone.WARN, showMainSwitch = true)
        else -> Headline("未启用", "打开后，其他 App 会听到变声后的声音", Tone.OFF, showMainSwitch = true)
    }

    /** 按需注入只在真的会注入时出现。 */
    fun showOnDemand(mode: InjectMode): Boolean = mode == InjectMode.SHIZUKU || mode == InjectMode.ROOT

    /** 防断麦底噪只有 Root 通道需要：Shizuku 通道已由 shell 服务内置微底噪。 */
    fun showComfortNoise(mode: InjectMode): Boolean = mode == InjectMode.ROOT

    fun onDemandNote(injectAuto: Boolean): String = if (injectAuto) "只在目标 App 录音时接管" else "始终接管麦克风"

    // ===== 【去 AI 味 V2】通道详情：默认折叠；面向用户只给人话，运维信息只在开发者选项解锁后出现 =====

    /** warn = 与当前模式相关的问题（例如 Root 模式却没有 Root）；其余一律中性色，不再满屏小圆点。 */
    data class DetailRow(val label: String, val value: String, val warn: Boolean = false)

    /** Root 状态的人话：探测器可能给出 none / 空串 / 检测中，用户只该看到「未获取」这类中文。 */
    fun rootLabel(rootType: String?): String {
        val raw = rootType?.trim().orEmpty()
        return when {
            raw.isEmpty() || raw.equals("none", ignoreCase = true) || raw == "无" || raw.equals("unknown", ignoreCase = true) -> "未获取"
            raw == "检测中" || raw == "检测失败" -> raw
            else -> raw.replaceFirstChar { it.uppercaseChar() }
        }
    }

    fun performanceLabel(adpfActive: Boolean, engineRunning: Boolean): String = when {
        adpfActive -> "已绑定"
        engineRunning -> "普通调度"
        else -> "启动后自动绑定"
    }

    fun detailRows(
        mode: InjectMode,
        rootType: String?,
        shizukuGranted: Boolean,
        engineRunning: Boolean,
        adpfActive: Boolean,
        developer: Boolean,
        policyRegistered: Boolean = false,
        captureSources: Int? = null,
        injectEndpoints: Int? = null,
        selectedSources: Int = 0,
    ): List<DetailRow> = buildList {
        add(DetailRow("Root 权限", rootLabel(rootType), warn = mode == InjectMode.ROOT && !rootAvailable(rootType)))
        add(DetailRow("Shizuku", if (shizukuGranted) "已授权" else "未授权", warn = mode == InjectMode.SHIZUKU && !shizukuGranted))
        add(DetailRow("变声引擎", if (engineRunning) "运行中" else "未运行"))
        add(DetailRow("性能核心", performanceLabel(adpfActive, engineRunning)))
        if (developer) {
            add(DetailRow("音频策略", if (policyRegistered) "已注册" else "未注册"))
            add(DetailRow("可用采集源", captureSources?.let { "$it 路" } ?: "读取中"))
            add(DetailRow("系统注入端点", injectEndpoints?.let { "$it 路" } ?: "读取中"))
            add(DetailRow("已选择覆盖源", "$selectedSources 类"))
        }
    }
}
