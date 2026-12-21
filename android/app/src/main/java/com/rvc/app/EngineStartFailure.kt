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
}
