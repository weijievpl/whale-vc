/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.GeneratorOutputRate
import com.rvc.app.nativeengine.NativeEngineConfig

/**
 * T-101（Muse 天玑 1080 真机反馈）：变声启动失败必须显式、持续可见，不能只闪一下全局提示就回到「待命」。
 *
 * - [tierPreflight]：启动前用角色清单就能判定的失败（如只有标准档生成器却选了省电档）直接拦下，
 *   不进引擎、不启动前台服务；
 * - [reasonOf]：识别 AppAudioPreview 启动异常发出的「试听失败：…」状态；
 * - [notice]：统一成「变声启动失败：原因」，同时进全局提示与 Hero 常驻状态，直到下一次启动或改档位。
 */
object EngineStartFailure {
    const val NOTICE_PREFIX = "变声启动失败："
    const val PREVIEW_FAILURE_PREFIX = "试听失败："

    fun tierName(tier: NativeEngineConfig.Tier): String = when (tier) {
        NativeEngineConfig.Tier.POWER_SAVE -> "省电档"
        NativeEngineConfig.Tier.ADVANCED -> "高级档"
        NativeEngineConfig.Tier.STANDARD -> "标准档"
    }

    /** 选中生成器的图帧数不够档位窗口时返回拒绝理由（与引擎内同一口径）；够用返回 null。 */
    fun tierPreflight(generatorFrames: Int, tier: NativeEngineConfig.Tier): String? =
        GeneratorOutputRate.tierMismatchReason(generatorFrames, tier.len, tierName(tier))

    /** 启动异常的状态文本 → 原因；不是启动失败返回 null。 */
    fun reasonOf(status: String): String? =
        status.takeIf { it.startsWith(PREVIEW_FAILURE_PREFIX) }?.removePrefix(PREVIEW_FAILURE_PREFIX)?.trim()?.ifBlank { null }

    /** 运行中途整条会话失败（启动期已过）：措辞改为「中断」，同样常驻到下一次启动。 */
    const val RUNTIME_PREFIX = "变声已中断："

    fun notice(reason: String?, starting: Boolean = true): String =
        (if (starting) NOTICE_PREFIX else RUNTIME_PREFIX) + (reason?.trim()?.ifBlank { null } ?: "原因未知，请查看设置页诊断日志")

    /** 从已生成的提示里取回原因（两种前缀都认）。 */
    fun reasonFromNotice(notice: String): String = notice.removePrefix(NOTICE_PREFIX).removePrefix(RUNTIME_PREFIX)

    // ---- T-106（Muse T-104 真机截图）：同一段长报错不再在横幅、Hero、示波器图例三处同时刷屏 ----

    const val START_FAILED_LABEL = "启动失败"
    const val INTERRUPTED_LABEL = "已中断"

    /** 极短状态字：Hero 状态字与示波器图例只放它，不塞整句原因。 */
    fun shortLabel(error: String): String = if (error.startsWith(RUNTIME_PREFIX)) INTERRUPTED_LABEL else START_FAILED_LABEL

    /** Hero 红字只写原因：前缀已由旁边的状态字说了，不再重复「变声启动失败：」。 */
    fun heroDetail(error: String): String = reasonFromNotice(error).trim().ifBlank { error }

    /** 总线页上的横幅一行说完，整句原因留在 Hero 常驻，横幅不再三行压住音色名。 */
    const val BANNER_ON_BUS_START = "变声启动失败，原因见音色卡"
    // 横幅措辞须含 NoticePolicy 的失败关键词，才按失败分级（红色描边、5 s 起停留）。
    const val BANNER_ON_BUS_RUNTIME = "变声中途失败，原因见音色卡"

    /**
     * 顶部全局横幅实际显示的文字：只有「当前提示就是常驻的启动失败」且用户正停在总线页（Hero 就在下方）时才缩成一行；
     * 其它页面、其它提示照旧整句显示，原因不丢。
     */
    fun bannerText(notice: String, engineStartError: String?, onBusPage: Boolean): String = when {
        !onBusPage || engineStartError.isNullOrBlank() || notice != engineStartError -> notice
        notice.startsWith(RUNTIME_PREFIX) -> BANNER_ON_BUS_RUNTIME
        else -> BANNER_ON_BUS_START
    }
}
