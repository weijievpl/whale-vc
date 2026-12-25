/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 面向普通用户的文案映射（纯 JVM，可单测；去 AI 味 G1）。
 *
 * 引擎名、探测器原始值、调试码不直接上屏：页面只展示这里给出的人话，原始值留给开发者选项。
 */
object UserFacingLabels {
    /** 音频模块：库名 / 模型名 → 用户能懂的功能名。 */
    private val AUDIO_MODULES = linkedMapOf(
        "RNNoise" to "降噪",
        "RNNoise 残差环境音" to "环境音",
        "Silero VAD" to "人声检测",
        "GTCRN" to "AI 降噪",
        "DPDFNet" to "深度降噪",
    )

    fun audioModuleTitle(engine: String): String = AUDIO_MODULES[engine.trim()] ?: engine.trim()

    /** 执行路径：HTP / CPU → 硬件加速 / CPU 运算。 */
    fun executionPath(mode: String?): String = when {
        mode.isNullOrBlank() -> "未运行"
        mode.contains("HTP", ignoreCase = true) || mode.contains("NPU", ignoreCase = true) -> "硬件加速"
        mode.contains("CPU", ignoreCase = true) -> "CPU 运算"
        else -> "已运行"
    }

    /** Root 探测原始值（none / 空 / unknown）→ 中文。 */
    fun rootLabel(raw: String?): String {
        val v = raw?.trim().orEmpty()
        return when {
            v.isEmpty() || v.equals("none", ignoreCase = true) || v == "无" || v.equals("unknown", ignoreCase = true) -> "未获取"
            v == "检测中" || v == "检测失败" -> v
            else -> v.replaceFirstChar { it.uppercaseChar() }
        }
    }

    /** 真的拿到了 Root 才算：还在检测、没检测成都不算。 */
    fun hasRoot(raw: String?): Boolean = rootLabel(raw) !in setOf("未获取", "检测中", "检测失败")

    /**
     * 物理音量键盲操的通道状态：探测器给出的是带 V-01 input=… / UserService / bind / grant= 的调试串，
     * 设置页只显示一句人话；原始串只在开发者选项里看得到。
     */
    fun volumeKeyStatus(raw: String?): String {
        val v = raw?.trim().orEmpty()
        return when {
            v.isEmpty() -> "未开启"
            v.contains("已关闭") -> "未开启"
            v.contains("均不可用") || v.contains("不可用（已静默降级）") || v.contains("bind 失败") || v.contains("超过") ->
                "不可用 · 需要 Root 或 Shizuku"
            v.contains("正在探测") || v.contains("连接中") -> "正在连接…"
            v.startsWith("Root 通道已激活") -> "已接管 · Root"
            v.startsWith("Shizuku 已接管") || v.startsWith("Shizuku 已激活") -> "已接管 · Shizuku"
            looksTechnical(v) -> "状态未知"
            else -> v
        }
    }

    /** 设置页「音量键接管」一行：右边 [value] 是状态，[note] 只在用不了或用不全时写一句；[blocked] 时点进去授权。 */
    data class TakeoverRow(val value: String, val note: String?, val blocked: Boolean)

    fun takeoverRow(raw: String?, islandOn: Boolean): TakeoverRow {
        val status = volumeKeyStatus(raw)
        val blocked = status.startsWith("不可用")
        return TakeoverRow(
            value = if (blocked) "不可用" else status,
            note = when {
                blocked -> "需要 Shizuku 或 Root；没接上时，手点也能展开灵动岛"
                status.startsWith("已接管") && !islandOn -> "灵动岛还没打开，音量键现在只能切原声"
                else -> null
            },
            blocked = blocked,
        )
    }

    /** 上屏前的最后一道闸：带英文调试键值的串不给普通用户看。 */
    fun looksTechnical(text: String): Boolean =
        Regex("""\b[A-Za-z]-\d{2}\b|=\s*(yes|no|true|false)\b|\bnone\b|UserService|\bgrant=|\bctxOk\b|\bmode=""", RegexOption.IGNORE_CASE)
            .containsMatchIn(text)
}
