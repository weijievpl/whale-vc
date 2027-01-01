/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.inject.InjectMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 去 AI 味 V2：通道详情默认折叠、面向用户只给人话、运维信息只在开发者选项解锁后出现。 */
class VmicChannelDetailsTest {

    private val p = VmicChannelPolicy
    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun technicalValuesBecomePlainChinese() {
        assertEquals("未获取", p.rootLabel("none"))
        assertEquals("未获取", p.rootLabel("NONE"))
        assertEquals("未获取", p.rootLabel(""))
        assertEquals("未获取", p.rootLabel(null))
        assertEquals("检测中", p.rootLabel("检测中"))
        assertEquals("Magisk", p.rootLabel("magisk"))
        assertEquals("还在检测、没检测成都不算有 Root", listOf(true, true, false, false, false, false, false),
            listOf("magisk", "ksu", "none", "", null, "检测中", "检测失败").map { UserFacingLabels.hasRoot(it) })
        assertEquals("已绑定", p.performanceLabel(adpfActive = true, engineRunning = true))
        assertEquals("启动后自动绑定", p.performanceLabel(adpfActive = false, engineRunning = false))
    }

    @Test
    fun usersSeeThreePlainRowsAndDevelopersSeeTheRest() {
        val user = p.detailRows(InjectMode.SHIZUKU, "none", shizukuGranted = true, engineRunning = true, adpfActive = true, developer = false)
        assertEquals(listOf("Root 权限", "Shizuku", "变声引擎"), user.map { it.label })
        assertTrue("不再暴露英文值", user.none { it.value.contains("none", ignoreCase = true) })
        assertTrue("Shizuku 模式下没有 Root 不算问题", user.none { it.warn })
        val dev = p.detailRows(InjectMode.SHIZUKU, "none", true, true, true, developer = true,
            policyRegistered = true, captureSources = 8, injectEndpoints = 2, selectedSources = 6)
        assertEquals(8, dev.size)
        assertTrue(dev.map { it.label }.containsAll(listOf("性能核心", "音频策略", "可用采集源", "系统注入端点", "已选择覆盖源")))
        assertEquals("8 路", dev.first { it.label == "可用采集源" }.value)
        assertFalse("不再用 AudioPolicy / ADPF 原名", dev.any { it.label.contains("AudioPolicy") || it.label.contains("ADPF") })
        val rootMode = p.detailRows(InjectMode.ROOT, "none", false, false, false, developer = false)
        assertTrue("Root 模式却没有 Root 才提示", rootMode.first { it.label == "Root 权限" }.warn)
        assertFalse(rootMode.first { it.label == "Shizuku" }.warn)
    }

    /** 没有 Root 照样能用，设置页就不摆一行「未获取」；开发者仍然看得到。 */
    @Test
    fun settingsMentionRootOnlyWhenThereIsSomethingToSay() {
        val device = source("GlassSettingsScreen.kt").substringAfter("// ===== 6. 关于与更新").substringBefore("// ===== 6.1")
        assertTrue(device.contains("val rooted = UserFacingLabels.hasRoot(rootType)"))
        val row = device.substringAfter("if (rooted || developerUnlocked) {").substringBefore("\n                }\n")
        assertTrue(row.contains("label = \"Root 权限\",") && row.contains("statusOk = rooted,"))
        assertTrue("上一行知道自己是不是最后一行", device.substringAfter("label = \"处理器\",").substringBefore("if (rooted").contains("last = !rooted && !developerUnlocked,"))
    }

    @Test
    fun developerUnlockIsSharedFromSettings() {
        DeveloperMode.hide()
        DeveloperMode.show()
        val before = DeveloperMode.unlocked.value
        DeveloperMode.toggle()
        assertEquals("展开和收起是同一个开关", !before, DeveloperMode.unlocked.value)
        DeveloperMode.toggle()
        assertEquals("收起后别的页面也不再显示原始读数", before, DeveloperMode.unlocked.value)
        DeveloperMode.hide()
        assertTrue("设置页自己不另存一份", source("GlassSettingsScreen.kt").contains("val developerUnlocked by DeveloperMode.unlocked.collectAsStateWithLifecycle()"))
        assertTrue("与设置页一致，不落盘", !source("DeveloperMode.kt").contains("SharedPreferences"))
    }

    @Test
    fun detailsAreCollapsedByDefaultAndTheOpsListIsGone() {
        val vmic = source("GlassVmicScreen.kt")
        assertTrue(vmic.contains("var detailsOpen by remember { mutableStateOf(false) }"))
        assertTrue(vmic.contains("stateDescription = if (detailsOpen) \"已展开\" else \"已收起\""))
        assertTrue(vmic.contains("WhaleGlyphIcon(if (detailsOpen) WhaleGlyph.EXPAND else WhaleGlyph.FORWARD"))
        assertTrue(vmic.contains("if (detailsOpen) {"))
        val details = vmic.substringAfter("var detailsOpen by remember").substringBefore("// ===== 【去 AI 味 V3】连通性检测")
        assertTrue("运维说明只给开发者", details.contains("if (developer) {") && details.indexOf("if (developer) {") < details.indexOf("按需待命"))
        for (gone in listOf("InfoRow(\"Root 权限\", rootType", "\"ADPF 性能调度\"", "InfoRow(\"AudioPolicy\"", "InfoRow(\"注入模式\"")) {
            assertFalse("旧运维清单 $gone 已移除", vmic.contains(gone))
        }
        val row = vmic.substringAfter("private fun InfoRow(")
        assertFalse("详情值不再用等宽字体", row.contains("FontFamily.Monospace"))
        assertFalse("详情行不再挂状态小圆点", row.contains("CircleShape"))
    }
}
