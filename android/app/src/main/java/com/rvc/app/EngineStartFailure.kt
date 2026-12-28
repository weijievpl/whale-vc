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

    /** 每一档叫什么。代码和旧存档里的 ADVANCED，界面上叫「低延迟档」。 */
    fun tierName(tier: NativeEngineConfig.Tier): String = when (tier) {
        NativeEngineConfig.Tier.POWER_SAVE -> "省电档"
        NativeEngineConfig.Tier.ADVANCED -> "低延迟档"
        NativeEngineConfig.Tier.LONG_CONTEXT -> "高音质档"
        NativeEngineConfig.Tier.STANDARD -> "标准档"
    }

    /** 选中生成器的图帧数不够档位窗口时返回引擎的原话（差多少写在里面，上屏时才翻成 [PlainWords.noTier]，原话进诊断报告）；够用返回 null。 */
    fun tierPreflight(generatorFrames: Int, tier: NativeEngineConfig.Tier): String? =
        GeneratorOutputRate.tierMismatchReason(generatorFrames, tier.len, tierName(tier))

    /** 启动异常的状态文本 → 原因；不是启动失败返回 null。 */
    fun reasonOf(status: String): String? =
        status.takeIf { it.startsWith(PREVIEW_FAILURE_PREFIX) }?.removePrefix(PREVIEW_FAILURE_PREFIX)?.trim()?.ifBlank { null }

    /** 运行中途整条会话失败（启动期已过）：措辞改为「中断」，同样常驻到下一次启动。 */
    const val RUNTIME_PREFIX = "变声已中断："

    fun notice(reason: String?, starting: Boolean = true): String =
        (if (starting) NOTICE_PREFIX else RUNTIME_PREFIX) + (reason?.trim()?.ifBlank { null } ?: "原因不明，可以在「设置 → 诊断」导出诊断报告")

    /** 从已生成的提示里取回原因（两种前缀都认）。 */
    fun reasonFromNotice(notice: String): String = notice.removePrefix(NOTICE_PREFIX).removePrefix(RUNTIME_PREFIX)

    // ---- T-106（Muse T-104 真机截图）：同一段长报错不再在横幅、Hero、示波器图例三处同时刷屏 ----

    const val START_FAILED_LABEL = "启动失败"
    const val INTERRUPTED_LABEL = "已中断"

    /** 极短状态字：Hero 状态字与示波器图例只放它，不塞整句原因。 */
    fun shortLabel(error: String): String = if (error.startsWith(RUNTIME_PREFIX)) INTERRUPTED_LABEL else START_FAILED_LABEL

    /** 恢复卡正文只写原因：前缀已由卡片标题说了，不再重复「变声启动失败：」。 */
    fun heroDetail(error: String): String = reasonFromNotice(error).trim().ifBlank { error }

    /**
     * T-119：总线页有常驻的恢复卡，顶部横幅不再重复同一条失败，也就不会压住右上角的通道胶囊；
     * 其它页面、其它提示照旧整句弹出，原因不丢。
     */
    fun bannerVisible(notice: String, engineStartError: String?, onBusPage: Boolean): Boolean =
        !onBusPage || engineStartError.isNullOrBlank() || notice != engineStartError

    /**
     * T-119：恢复卡能不能直接给「切换标准档」。只认一种情况——正在用省电档或高音质档，且失败原因就是
     * 「这个音色没有这一档的版本」那一句；看不准的失败一律不替用户改档位。
     */
    fun suggestsStandardTier(error: String?, tierPref: String): Boolean {
        val tier = NativeEngineConfig.Tier.fromPref(tierPref)
        if (tierPreflight(NativeEngineConfig.Tier.STANDARD.len, tier) == null) return false
        return error == notice(PlainWords.noTier(tierName(tier)))
    }
}
