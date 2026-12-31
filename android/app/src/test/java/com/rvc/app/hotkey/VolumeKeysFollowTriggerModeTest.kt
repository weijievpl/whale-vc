/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.hotkey

import com.rvc.app.SettingChoices
import com.rvc.app.UserFacingLabels
import com.rvc.app.island.IslandTriggerMode
import com.rvc.app.island.IslandTriggerPolicy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-129：音量键没有自己的开关。接不接管只看灵动岛触发模式；升级不替人打开，接不上时岛仍然点得开。 */
class VolumeKeysFollowTriggerModeTest {

    private val root = File("src/main/java/com/rvc/app")
    private fun src(rel: String) = File(root, rel).readText().replace("\r\n", "\n")
    private fun String.occurrences(part: String) = split(part).size - 1

    private fun String.body(from: String, to: String): String {
        assertTrue("找不到 $from", contains(from))
        return substringAfter(from).substringBefore(to)
    }

    private fun assertInOrder(what: String, text: String, vararg parts: String) {
        val at = parts.map { text.indexOf(it) }
        assertTrue("$what：$at", at.all { it >= 0 } && at == at.sorted())
    }

    @Test fun upgradingNeverStartsListeningOnItsOwn() {
        val stored = IslandTriggerMode.entries.map { it.storageValue } + listOf(null, "unknown")
        for (mode in stored) {
            assertEquals("旧开关没开过，升级后仍不监听（$mode）", IslandTriggerMode.TOUCH_ONLY, IslandTriggerPolicy.migrated(mode, legacySwitchOn = false))
        }
        for (mode in IslandTriggerMode.entries) {
            assertEquals("旧开关开着，照旧用选好的模式", mode, IslandTriggerPolicy.migrated(mode.storageValue, legacySwitchOn = true))
        }
        assertEquals("旧开关开着、从没选过模式：旧版默认就是混合", IslandTriggerMode.HYBRID, IslandTriggerPolicy.migrated(null, legacySwitchOn = true))
    }

    /** 选了「仅音量键」却接不上：不能只剩一个点不开的小点。 */
    @Test fun aDeadChannelNeverLocksTheIsland() {
        for (mode in IslandTriggerMode.entries) {
            val effective = IslandTriggerPolicy.effectiveModeForChannel(mode, volumeKeyEnabled = false)
            assertTrue("$mode：手点能展开", IslandTriggerPolicy.acceptsTouch(effective))
            assertFalse("$mode：胶囊照常显示", IslandTriggerPolicy.isMicroDot(effective))
            assertEquals("接上以后换回所选的方式", mode, IslandTriggerPolicy.effectiveModeForChannel(mode, volumeKeyEnabled = true))
        }
        val controller = src("hotkey/ShizukuVolumeKeyTransport.kt").body("object VolumeKeyTransportController {", "\n}\n")
        assertEquals("只有两条通道都不行才算走不通：探测失败、连接中断", 2, controller.occurrences("reachable = false)"))
        val follow = src("island/IslandOverlayService.kt").body("private fun followKeyChannel() {", "\n    }\n")
        assertInOrder("接上或断开当场换", follow, "VolumeKeyTransportController.reachable.collect {", "effectiveTriggerMode(", "applyPresence()")
        assertFalse("正展开着的控制台不受影响", follow.contains("expanded = false"))
    }

    @Test fun theTriggerModeIsTheOnlySwitch() {
        val controller = src("hotkey/ShizukuVolumeKeyTransport.kt").body("object VolumeKeyTransportController {", "\n}\n")
        assertTrue(controller.contains("IslandTriggerPolicy.acceptsVolumeKey(IslandOverlayService.triggerMode(context))"))
        assertFalse("不再存自己的开关", controller.contains("putBoolean("))
        assertFalse("外面没有绕过触发模式的入口", controller.contains("fun enable(") || controller.contains("    fun connect(") || controller.contains("    fun release("))

        val service = src("island/IslandOverlayService.kt")
        val pick = service.body("        fun setTriggerMode(context: Context, mode: IslandTriggerMode) {", "\n        }\n")
        assertInOrder("先落盘，音量键跟上，再告诉岛", pick, "saveTriggerMode(context, mode)", "VolumeKeyTransportController.reconcile(context)", "IslandStateBus.command(IslandCommand.SetTriggerMode(mode))")
        val read = service.body("        fun triggerMode(context: Context): IslandTriggerMode {", "\n        }\n")
        assertInOrder("折算过就只认存下的模式", read, "if (prefs.getBoolean(KEY_MODE_DRIVES_KEYS, false)) return IslandTriggerMode.fromStorage(stored)", "IslandTriggerPolicy.migrated(", ".also { saveTriggerMode(context, it) }")
        val readers = root.walkTopDown().filter { it.isFile && it.extension == "kt" && it.readText().contains("legacySwitchOn(context)") }.map { it.name }.toList()
        assertEquals("旧开关只在折算时读一次", listOf("IslandOverlayService.kt"), readers)
    }

    /** 该接的接、该放的放：回到前台断了就重连，切到「仅手点」一定放手。 */
    @Test fun reconcileWorksInBothDirections() {
        val controller = src("hotkey/ShizukuVolumeKeyTransport.kt").body("object VolumeKeyTransportController {", "\n}\n")
        val reconcile = controller.body("fun reconcile(context: Context) {", "\n    }\n")
        assertInOrder("不该接管而没停：放手", reconcile, "if (!wanted(ctx)) {", "VolumeKeyTransportArbiter.State.IDLE) release(ctx)", "VolumeKeyTransportArbiter.State.FAILED", "connect(ctx)")
        val release = controller.body("private fun release(ctx: Context) {", "\n    }\n")
        assertInOrder("先作废路由，再停两条通道", release, "arbiter.stop()", "ShizukuVolumeKeyTransport.stop()", "RootInputService.setEnabled(ctx, false)")
    }

    @Test fun settingsFoldTheKeyOptionsTogetherWithTheMode() {
        val settings = src("GlassSettingsScreen.kt")
        assertFalse("单独的开关已经拿掉", settings.contains("物理音量键盲操") || settings.contains("VolumeKeyTransportController.enable("))
        val group = settings.body("SectionLabel2(\"悬浮与快捷\")", "SectionLabel2(\"外观\")")
        val head = group.substringBefore("AnimatedVisibility(")
        val fold = group.substringAfter("AnimatedVisibility(")
        assertTrue("展开与否只看触发模式", fold.trimStart().startsWith("visible = com.rvc.app.island.IslandTriggerPolicy.acceptsVolumeKey(islandTriggerMode),"))
        assertTrue("尊重减弱动效", fold.contains("if (motionOff) fadeIn(snap()) else expandVertically() + fadeIn()") && fold.contains("if (motionOff) fadeOut(snap()) else shrinkVertically() + fadeOut()"))
        for (item in listOf("title = \"音量键接管\"", "VolumeKeyTransportController.setExpandKey(settingsContext, picked)", "单击照常调音量，不需要无障碍权限。")) {
            assertTrue("$item 跟着模式收放", fold.contains(item) && !head.contains(item))
        }
        assertTrue("选模式的那一行不跟着收放", head.contains("SettingChoices.ISLAND_TRIGGER, islandTriggerMode.storageValue, pickTriggerMode)"))
        for (mode in IslandTriggerMode.entries) assertTrue("三种模式始终都能选", SettingChoices.ISLAND_TRIGGER.any { it.value == mode.storageValue })
        assertTrue("接不上时能点进去授权", fold.contains("onClick = if (takeover.blocked) onGoVmic else null,"))
    }

    @Test fun theTakeoverRowTellsWhatWorksRightNow() {
        val taken = UserFacingLabels.takeoverRow("Shizuku 已接管 · V-01 input=no · V-02 shell=yes · V-03 nodes=2", islandOn = true)
        assertEquals("已接管 · Shizuku", taken.value)
        assertNull("一切正常就不多说", taken.note)
        assertFalse(taken.blocked)

        val hidden = UserFacingLabels.takeoverRow("Root 通道已激活 · Shizuku 通道停用", islandOn = false)
        assertEquals("已接管 · Root", hidden.value)
        assertTrue("岛没开时说清楚音量键还能干什么", hidden.note.orEmpty().contains("只能切原声"))

        for (raw in listOf("Shizuku 未运行或尚未授予鲸变权限 · Root/Shizuku 均不可用", "Shizuku bind 失败（已静默降级） · Root/Shizuku 均不可用", "Shizuku 连接中断 · Root/Shizuku 均不可用")) {
            for (islandOn in listOf(true, false)) {
                val row = UserFacingLabels.takeoverRow(raw, islandOn)
                assertEquals("不可用", row.value)
                assertTrue(row.blocked)
                assertTrue("说清楚缺什么、现在怎么用", row.note.orEmpty().let { it.contains("Shizuku 或 Root") && it.contains("手点") })
                assertFalse(UserFacingLabels.looksTechnical(row.value + row.note))
            }
        }
        val probing = UserFacingLabels.takeoverRow("正在探测 Shizuku UserService（最多 2 秒）…", islandOn = false)
        assertEquals("正在连接…", probing.value)
        assertNull(probing.note)
        assertFalse(probing.blocked)
    }
}
