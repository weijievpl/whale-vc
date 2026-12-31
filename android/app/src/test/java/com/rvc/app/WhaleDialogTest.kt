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

/** 第四波 7a：统一弹窗 / 底部弹层骨架、按钮三档高度与 ≥48dp 触控热区、音色库迁移。 */
class WhaleDialogTest {

    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun buttonTiersAreThreeVisualHeightsWithA48dpTouchFloor() {
        assertEquals(listOf(44f, 40f, 32f), WhaleButtonTier.values().map { it.visualDp })
        WhaleButtonTier.values().forEach { assertTrue("${it.name} 热区 ≥48dp", WhaleDialogPolicy.touchHeightDp(it) >= 48f) }
        assertEquals(WhaleButtonStyle.DANGER, WhaleDialogPolicy.confirmStyle(danger = true))
        assertEquals(WhaleButtonStyle.PRIMARY, WhaleDialogPolicy.confirmStyle(danger = false))
    }

    @Test
    fun sheetDragOnlyGoesDownAndDismissesFarOrFast() {
        assertEquals(0f, WhaleDialogPolicy.clampDrag(10f, -40f), 0f)
        assertEquals(0f, WhaleDialogPolicy.clampDrag(0f, Float.NaN), 0f)
        assertEquals(30f, WhaleDialogPolicy.clampDrag(10f, 20f), 0f)
        assertFalse("没拖动不关闭", WhaleDialogPolicy.shouldDismissSheet(0f, 1000f, 9000f, 3f))
        assertFalse("拖得近又慢则回弹", WhaleDialogPolicy.shouldDismissSheet(100f, 1000f, 200f, 3f))
        assertTrue("拖过 1/4 关闭", WhaleDialogPolicy.shouldDismissSheet(260f, 1000f, 0f, 3f))
        assertTrue("快速下甩关闭", WhaleDialogPolicy.shouldDismissSheet(40f, 1000f, 4000f, 3f))
        assertFalse("向上甩不关闭", WhaleDialogPolicy.shouldDismissSheet(40f, 1000f, -4000f, 3f))
    }

    @Test
    fun skeletonIsBlurFreeCompactAndAccessible() {
        val src = source("WhaleDialog.kt")
        for (banned in listOf("RenderEffect", "Haze", ".blur(", "layerBackdrop", "FLAG_BLUR_BEHIND", "setDimAmount", "Color(0x", "Color.White", "Color.Black")) {
            assertFalse("弹窗骨架禁止 $banned", src.contains(banned))
        }
        val button = src.substringAfter("internal fun WhaleButton(").substringBefore("internal fun WhaleDialog(")
        assertTrue("排版占 40dp，热区由 Compose 补到 48dp", button.contains(".heightIn(min = WhaleDialogPolicy.SLOT_DP.dp)"))
        assertTrue("可见高度按档位", button.contains(".requiredHeightIn(min = tier.visualDp.dp)"))
        assertTrue(button.contains("role = Role.Button"))
        val dialog = src.substringAfter("internal fun WhaleDialog(").substringBefore("internal fun WhaleSheet(")
        assertTrue(dialog.contains("paneTitle = title") && dialog.contains("heading()"))
        val left = dialog.indexOf("secondary?.let { action ->")
        val right = dialog.indexOf("primary?.let { action ->")
        assertTrue("次要在左、主要在右", left in 0 until right)
        assertTrue(dialog.contains("style = WhaleDialogPolicy.confirmStyle(action.danger)"))
        val sheet = src.substringAfter("internal fun WhaleSheet(")
        // 【去 AI 味 V1】可选的单层滚动正文：整个弹层最多一处 verticalScroll，且只在 scrollable 时出现；仍不允许嵌套列表。
        assertFalse("弹层内容不嵌套滚动", sheet.contains("LazyColumn"))
        assertEquals("最多一层滚动", 1, Regex(Regex.escape("verticalScroll(")).findAll(sheet).count())
        assertTrue(sheet.indexOf("if (scrollable) {") in 0 until sheet.indexOf("verticalScroll("))
        assertTrue(sheet.contains("paneTitle = title"))
        assertTrue("拖动把手", sheet.contains("orientation = Orientation.Vertical"))
        val layer = sheet.substringAfter(".graphicsLayer {").substringBefore("}")
        assertTrue("拖动位移只在渲染层读取", layer.contains("+ dragPx"))
        assertTrue(sheet.contains("WhaleButton(doneLabel, onDismiss"))
    }

    @Test
    fun voiceLibraryDialogsUseTheSharedSkeleton() {
        val library = source("GlassModelLibrary.kt")
        assertFalse("旧的 MenuRow 已移除", library.contains("MenuRow("))
        assertFalse(library.contains("Dialog(onDismissRequest"))
        val sheet = library.substringAfter("internal fun VoiceParamsSheet(").substringBefore("internal fun ImportChooserDialog(")
        assertTrue(sheet.contains("WhaleSheet("))
        val chooser = library.substringAfter("internal fun ImportChooserDialog(").substringBefore("internal fun RoleCardMenuDialog(")
        assertTrue(chooser.contains("WhaleDialog(") && chooser.contains("secondary = WhaleDialogAction(\"取消\", onClick = onDismiss)"))
        val menu = library.substringAfter("internal fun RoleCardMenuDialog(")
        assertTrue(menu.contains("WhaleDialog("))
        assertTrue("删除为红色危险按钮", menu.contains("style = WhaleButtonStyle.DANGER"))
        assertTrue("标签排版占 40dp，热区由 Compose 补到 48dp", menu.contains("Modifier.heightIn(min = WhaleDialogPolicy.SLOT_DP.dp)"))
        val screen = source("GlassRealModelScreen.kt")
        val pth = screen.substringAfter("pthUri?.let { source ->").substringBefore("confirming?.let { order ->")
        assertTrue(pth.contains("secondary = WhaleDialogAction(\"跳过\")") && pth.contains("primary = WhaleDialogAction(\"选择 .index\")"))
        val pill = source("GlassModelHub.kt").substringAfter("internal fun ModelActionPill(").substringBefore("/** 广场筛选胶囊栏")
        assertTrue("紧凑胶囊走 36dp 档 + 48dp 热区", pill.contains("tier = WhaleButtonTier.SMALL"))
        assertFalse(pill.contains(".padding(horizontal = 10.dp, vertical = 6.dp)"))
    }
}
