/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-121：三档硬件材质怎么定。先看手机，再由省电模式、材质与减弱动效往下压，只压不抬。 */
class MaterialTierPolicyTest {

    /** 真机基准：骁龙 8 Elite，16 GB 的机器系统报出来约 15.2 GB；媒体性能等级厂商不一定填。 */
    private val xiaomi15Pro = MaterialDevice(lowRam = false, ramMb = 15_200, cores = 8, sdk = 37, performanceClass = 0, soc = "SM8750")
    private val midRange = MaterialDevice(lowRam = false, ramMb = 7_400, cores = 8, sdk = 34, performanceClass = 0, soc = "SM7550")
    private val entry = MaterialDevice(lowRam = false, ramMb = 3_700, cores = 8, sdk = 33, performanceClass = 0, soc = "MT6765")
    private val devices = listOf(xiaomi15Pro, midRange, entry)
    private val skins = listOf("frost", "clay", "eng")
    private val switches = listOf(false, true)

    private fun resolve(device: MaterialDevice, skin: String = "frost", powerSaver: Boolean = false, reduceMotion: Boolean = false) =
        MaterialTierPolicy.resolve(device, skin, powerSaver, reduceMotion)

    // ---------------------------------------------------------------- 手机能到哪一档

    @Test fun flagshipPhonesReachTheTopTier() {
        assertEquals(MaterialDecision(MaterialTier.HIGH, MaterialTierReason.DEVICE), resolve(xiaomi15Pro))
        assertEquals("芯片型号没填，12 GB 起步的内存也认得出", MaterialTier.HIGH, MaterialTierPolicy.deviceTier(xiaomi15Pro.copy(soc = "")))
        assertEquals("骁龙 8 系只配 8 GB 也够", MaterialTier.HIGH, MaterialTierPolicy.deviceTier(xiaomi15Pro.copy(ramMb = 7_400)))
        assertEquals("大小写不影响", MaterialTier.HIGH, MaterialTierPolicy.deviceTier(xiaomi15Pro.copy(ramMb = 7_400, soc = "sm8650")))
        assertEquals("厂商自报的性能等级够高", MaterialTier.HIGH, MaterialTierPolicy.deviceTier(midRange.copy(performanceClass = 33)))
    }

    @Test fun ordinaryPhonesKeepTodaysLook() {
        assertEquals(MaterialDecision(MaterialTier.BALANCED, MaterialTierReason.DEVICE), resolve(midRange))
        assertEquals("性能等级差一级", MaterialTier.BALANCED, MaterialTierPolicy.deviceTier(midRange.copy(performanceClass = 32)))
        assertEquals("正好 8 GB 不算 12 GB 起步", MaterialTier.BALANCED, MaterialTierPolicy.deviceTier(midRange.copy(ramMb = 8_192)))
        assertEquals("六核的大内存平板", MaterialTier.BALANCED, MaterialTierPolicy.deviceTier(xiaomi15Pro.copy(cores = 6)))
        assertEquals("Android 11 及以前读不到芯片型号，不猜", MaterialTier.BALANCED, MaterialTierPolicy.deviceTier(xiaomi15Pro.copy(sdk = 30)))
    }

    @Test fun entryPhonesStayFlat() {
        assertEquals(MaterialDecision(MaterialTier.LOW, MaterialTierReason.DEVICE), resolve(entry))
        assertEquals("系统自己说是低内存机", MaterialTier.LOW, MaterialTierPolicy.deviceTier(xiaomi15Pro.copy(lowRam = true)))
        assertEquals("四核", MaterialTier.LOW, MaterialTierPolicy.deviceTier(xiaomi15Pro.copy(cores = 4)))
        assertEquals("4 GB 手机报出来总不到 4096", MaterialTier.LOW, MaterialTierPolicy.deviceTier(midRange.copy(ramMb = 4_095)))
        assertEquals("6 GB 手机不受牵连", MaterialTier.BALANCED, MaterialTierPolicy.deviceTier(midRange.copy(ramMb = 5_500)))
    }

    /** 内存或核数读不到时按 0 传进来：既不冒充旗舰，也不因此被打成入门机。 */
    @Test fun unknownFactsNeitherPromoteNorPunish() {
        val blank = MaterialDevice(lowRam = false, ramMb = 0, cores = 0, sdk = 37, performanceClass = 0, soc = "")
        assertEquals(MaterialTier.BALANCED, MaterialTierPolicy.deviceTier(blank))
        assertEquals(MaterialTier.HIGH, MaterialTierPolicy.deviceTier(xiaomi15Pro.copy(ramMb = 0)))
    }

    // ---------------------------------------------------------------- 协同降级

    @Test fun powerSaverMakesEverythingFlat() {
        for (skin in skins) for (still in switches) {
            assertEquals(MaterialDecision(MaterialTier.LOW, MaterialTierReason.POWER_SAVER), resolve(xiaomi15Pro, skin, powerSaver = true, reduceMotion = still))
        }
        assertEquals("本来就是纯平的手机，不怪省电模式", MaterialTierReason.DEVICE, resolve(entry, powerSaver = true).reason)
    }

    @Test fun reducedMotionAndSolidSkinsStopAtBalanced() {
        assertEquals(MaterialDecision(MaterialTier.BALANCED, MaterialTierReason.REDUCE_MOTION), resolve(xiaomi15Pro, reduceMotion = true))
        for (skin in listOf("clay", "eng")) {
            assertEquals(MaterialDecision(MaterialTier.BALANCED, MaterialTierReason.SKIN), resolve(xiaomi15Pro, skin))
        }
        assertEquals("中端机本来就是均衡，和减弱动效无关", MaterialTierReason.DEVICE, resolve(midRange, "clay", reduceMotion = true).reason)
    }

    /** 条件只会往下压：任何手机、任何材质，多打开一个开关都不会画得更多。 */
    @Test fun noConditionEverRaisesTheTier() {
        for (device in devices) for (skin in skins) for (still in switches) for (saver in switches) {
            val tier = resolve(device, skin, saver, still).tier
            assertTrue(tier <= MaterialTierPolicy.deviceTier(device))
            assertTrue("省电", resolve(device, skin, true, still).tier <= tier)
            assertTrue("减弱动效", resolve(device, skin, saver, true).tier <= tier)
            assertTrue("液态玻璃才可能最高", tier <= resolve(device, "frost", saver, still).tier)
        }
    }

    @Test fun theReasonIsAlwaysSomethingThatIsReallyOn() {
        for (device in devices) for (skin in skins) for (still in switches) for (saver in switches) {
            val decision = resolve(device, skin, saver, still)
            val real = when (decision.reason) {
                MaterialTierReason.DEVICE -> decision.tier == MaterialTierPolicy.deviceTier(device)
                MaterialTierReason.POWER_SAVER -> saver && decision.tier == MaterialTier.LOW
                MaterialTierReason.SKIN -> skin != "frost" && decision.tier == MaterialTier.BALANCED
                MaterialTierReason.REDUCE_MOTION -> still && decision.tier == MaterialTier.BALANCED
            }
            assertTrue("$decision 的原因对不上：$device $skin 省电=$saver 减弱动效=$still", real)
        }
    }

    // ---------------------------------------------------------------- 设置页那一行

    @Test fun theSettingsLineSaysWhichTierAndWhy() {
        val seen = mutableMapOf<MaterialDecision, String>()
        for (device in devices) for (skin in skins) for (still in switches) for (saver in switches) {
            val decision = resolve(device, skin, saver, still)
            seen[decision] = MaterialTierPolicy.caption(decision)
        }
        assertEquals("旗舰 1 种、均衡 3 种、纯平 2 种", 6, seen.size)
        assertEquals("每一种都有自己的说法", 6, seen.values.toSet().size)
        val names = mapOf(MaterialTier.HIGH to "旗舰档：", MaterialTier.BALANCED to "均衡档：", MaterialTier.LOW to "纯平档：")
        for ((decision, line) in seen) {
            assertTrue(line, line.startsWith(names.getValue(decision.tier)))
            assertFalse("不露内部叫法：$line", Regex("[A-Za-z]").containsMatchIn(line))
            assertTrue("一行说得完：$line", line.length <= 24 && !line.endsWith("。"))
        }
        assertTrue(seen.getValue(MaterialDecision(MaterialTier.LOW, MaterialTierReason.POWER_SAVER)).contains("省电模式"))
        assertTrue(seen.getValue(MaterialDecision(MaterialTier.BALANCED, MaterialTierReason.REDUCE_MOTION)).contains("减弱动效"))
        assertTrue(seen.getValue(MaterialDecision(MaterialTier.BALANCED, MaterialTierReason.SKIN)).contains("液态玻璃"))
    }

    /** 柔光带不高过任何一张卡片的内边距，字不会压在上面。 */
    @Test fun theSheenStaysInsideTheCardPadding() {
        for (padding in listOf(WhaleGroupPolicy.ROW_PADDING_V_DP, BusHomeGeometry.CARD_PADDING_DP, BusHomeGeometry.HERO_PADDING_DP, RackGeometry.CARD_PADDING_DP, SettingsGeometry.CARD_PADDING_DP)) {
            assertTrue(MaterialTierPolicy.SHEEN_DP <= padding)
        }
        assertTrue(MaterialTierPolicy.PRESS_EDGE_DP > MaterialTierPolicy.EDGE_DP)
    }
}
