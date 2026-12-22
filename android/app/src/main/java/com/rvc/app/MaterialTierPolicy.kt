/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * T-121 三档硬件材质，由省到华丽；比大小就是比档位。
 * [LOW] 纯平：纯色卡面，不投影、不铺雾面；[BALANCED] 均衡：渐变卡面与轻投影，也就是一直以来的样子；
 * [HIGH] 旗舰：在均衡之上给液态玻璃加一圈内缘高光和按压微光。三档都没有模糊，也都不开离屏层。
 */
enum class MaterialTier { LOW, BALANCED, HIGH }

/** 现在这一档是被谁定下来的；设置页和诊断报告照着它说，不猜。 */
enum class MaterialTierReason { DEVICE, POWER_SAVER, SKIN, REDUCE_MOTION }

data class MaterialDecision(val tier: MaterialTier, val reason: MaterialTierReason)

/** 判断手机强弱要看的几样硬件事实，启动时读一次，运行中不会变。读不到的填 0 或空串。 */
data class MaterialDevice(
    val lowRam: Boolean,
    val ramMb: Long,
    val cores: Int,
    val sdk: Int,
    val performanceClass: Int,
    val soc: String,
)

/**
 * 材质档的唯一决策点（纯 JVM，可单测）：先看手机能到哪一档，再由省电模式、材质与减弱动效逐条往下压。
 * 只压不抬——任何一个条件都不会让弱手机反而画得更多。
 */
object MaterialTierPolicy {
    /** 4 GB 及以下的手机，系统报出来的内存都不到这个数。 */
    const val ENTRY_RAM_MB = 4096L
    /** 12 GB 起步的手机，系统报出来的内存都超过这个数。 */
    const val FLAGSHIP_RAM_MB = 8192L
    const val ENTRY_CORES = 4
    const val FLAGSHIP_CORES = 8
    const val FLAGSHIP_SDK = 31
    /** 厂商自报的媒体性能等级：33 起要求的就是当年的旗舰配置。 */
    const val FLAGSHIP_PERFORMANCE_CLASS = 33
    /** 骁龙 8 系的型号都以它开头，骁龙 8 Elite 是 SM8750。 */
    private const val SNAPDRAGON_8 = "SM8"

    /** 内缘高光的线宽，和它往卡片里渗的柔光带高度；柔光带不高过行内边距，压不到字。 */
    const val EDGE_DP = 1f
    const val SHEEN_DP = WhaleGroupPolicy.ROW_PADDING_V_DP
    /** 按住卡片时亮起的那一圈。 */
    const val PRESS_EDGE_DP = 1.5f

    fun deviceTier(device: MaterialDevice): MaterialTier = when {
        device.lowRam || device.ramMb in 1 until ENTRY_RAM_MB || device.cores in 1..ENTRY_CORES -> MaterialTier.LOW
        device.sdk < FLAGSHIP_SDK || device.cores < FLAGSHIP_CORES -> MaterialTier.BALANCED
        device.performanceClass >= FLAGSHIP_PERFORMANCE_CLASS ||
            device.soc.startsWith(SNAPDRAGON_8, ignoreCase = true) ||
            device.ramMb > FLAGSHIP_RAM_MB -> MaterialTier.HIGH
        else -> MaterialTier.BALANCED
    }

    /** 原因记的是真正把档位压到这一档的那一条，设置页和诊断报告照着它说。 */
    fun resolve(device: MaterialDevice, skin: String, powerSaver: Boolean, reduceMotion: Boolean): MaterialDecision {
        var decision = MaterialDecision(deviceTier(device), MaterialTierReason.DEVICE)
        fun cap(limit: MaterialTier, reason: MaterialTierReason) {
            if (decision.tier > limit) decision = MaterialDecision(limit, reason)
        }
        if (powerSaver) cap(MaterialTier.LOW, MaterialTierReason.POWER_SAVER)
        // 内缘高光是玻璃的光；哑光与工程本来就靠纯色和细线，不加。
        if (skin != "frost") cap(MaterialTier.BALANCED, MaterialTierReason.SKIN)
        if (reduceMotion) cap(MaterialTier.BALANCED, MaterialTierReason.REDUCE_MOTION)
        return decision
    }

    /** 设置页「界面材质」下面那一行：现在是哪一档、因为什么。 */
    fun caption(decision: MaterialDecision): String = when (decision.tier) {
        MaterialTier.HIGH -> "旗舰档：玻璃卡片内缘带高光，按住音色卡会亮"
        MaterialTier.BALANCED -> when (decision.reason) {
            MaterialTierReason.SKIN -> "均衡档：内缘高光只配液态玻璃"
            MaterialTierReason.REDUCE_MOTION -> "均衡档：减弱动效开着，不加内缘高光"
            else -> "均衡档：按这台手机的配置选定"
        }
        MaterialTier.LOW -> when (decision.reason) {
            MaterialTierReason.POWER_SAVER -> "纯平档：系统省电模式开着，卡片用纯色，不投影"
            else -> "纯平档：按这台手机的配置，卡片用纯色，不投影"
        }
    }
}
