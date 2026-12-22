/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第四波 7b：设置页及全站其余弹窗统一按钮顺序、危险色与读屏语义。 */
class WhaleDialogMigrationTest {

    private val root = File("src/main/java/com/rvc/app")
    private fun source(rel: String) = File(root, rel).readText().replace("\r\n", "\n")
    private fun before(text: String, a: String, b: String) = text.indexOf(a).let { it >= 0 && it < text.indexOf(b) }

    @Test
    fun settingsDialogsUseTheSharedSkeletonWithSecondaryLeftAndDangerRed() {
        val settings = source("GlassSettingsScreen.kt")
        assertFalse("设置页不再使用各自为政的 OverlayDialog", settings.contains("OverlayDialog"))
        val qnn = settings.substringAfter("if (showQnnLicense) {").substringBefore("// ===== 4. 权限与设备")
        assertTrue(qnn.contains("WhaleDialog("))
        assertTrue("「不同意」在左、「同意并下载」在右",
            before(qnn, "secondary = WhaleDialogAction(\"不同意\")", "primary = WhaleDialogAction(\"同意并下载\")"))
        assertTrue("同意后才下载", qnn.contains("{ showQnnLicense = false; vm.acceptQnnLicenseAndDownload() }"))
        assertTrue(qnn.contains("onClickLabel = \"在浏览器中打开许可\""))
        val purge = settings.substringAfter("if (confirmPurge) {").substringBefore("RomKeepAliveCard(settingsContext)")
        assertTrue("清理为危险红色", purge.contains("primary = WhaleDialogAction(\"确认清理\", danger = true)"))
        assertTrue(before(purge, "secondary = WhaleDialogAction(\"取消\")", "primary = WhaleDialogAction(\"确认清理\""))
        val notices = settings.substringAfter("if (showOpenSourceNotices) {").substringBefore("// ===== 7. 开发者选项")
        assertTrue(notices.contains("secondary = WhaleDialogAction(\"关闭\")"))
        assertEquals("两个外链都是整行按钮", 2, Regex("WhaleButton\\(").findAll(notices).count())
    }

    @Test
    fun communityImportAndOfflineWorkshopFollowTheSameRules() {
        val screen = source("GlassRealModelScreen.kt")
        val community = screen.substringAfter("if (confirmCommunity) {").substringBefore("manageTarget?.let { role ->")
        assertTrue(community.contains("WhaleDialog("))
        assertTrue(before(community, "secondary = WhaleDialogAction(\"取消\")", "primary = WhaleDialogAction(\"我已核验，开始导入\")"))
        assertTrue("仍需核验 SHA-256 才导入", community.contains("!pth.sha256.isNullOrBlank()"))
        val offline = source("GlassOfflineConvert.kt")
        assertFalse("独立工坊页不再使用悬空弹窗", offline.contains("Dialog("))
        assertTrue(offline.contains("WhalePageHeader(title = \"变声工坊\")"))
        assertTrue(offline.contains(".heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)"))
        assertTrue(offline.contains("if (!active) stopPlayback()"))
        assertTrue(offline.contains("onDispose { stopPlayback() }"))
        assertTrue(offline.contains("onClick = { vm.cancelOfflineConvert() }"))
        val bottom = offline.substringAfter("// 底部主按钮（选文件 / 取消）").substringBefore("private fun OfflineActionPill(")
        assertTrue("取消转换为危险红色", bottom.contains("style = WhaleButtonStyle.DANGER"))
        assertTrue("HAL 占用时禁用选文件", bottom.contains("enabled = canPick"))
        assertFalse(bottom.contains("Color.White"))
    }

    @Test
    fun noNewAdHocDialogsAppearOutsideTheSkeleton() {
        val files = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }
        val overlay = files.filterValues { it.contains("OverlayDialog(") }.keys
        // 第四波 8b 已删除最后两处旧版死代码，全站不再有 OverlayDialog。
        assertTrue("新代码不得再用 OverlayDialog：$overlay", overlay.isEmpty())
        val raw = files.filterValues { Regex("(?m)(window\\.Dialog\\(|^\\s*Dialog\\()").containsMatchIn(it) }.keys
        val allowed = setOf(
            "WhaleDialog.kt", // 统一骨架本身
            "GlassRealModelScreen.kt", // ModelScope 文件列表（虚拟化长列表）
        )
        assertTrue("新弹窗请用 WhaleDialog / WhaleSheet：${raw - allowed}", allowed.containsAll(raw))
    }
}
