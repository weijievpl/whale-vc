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

/** 第一波 1a：顶部提示胶囊的分级、停留时长、灵动岛避让与 120Hz 红线。 */
class NoticePolicyTest {

    private fun source(rel: String): String = File("src/main/java/com/rvc/app/$rel").readText()

    @Test
    fun errorsOutrankSuccessWords() {
        assertEquals(NoticeTone.ERROR, NoticePolicy.classify("热切换失败：模型损坏；已停止，请重新开启变声"))
        assertEquals(NoticeTone.ERROR, NoticePolicy.classify("引擎启动失败：未找到 HuBERT"))
        assertEquals(NoticeTone.ERROR, NoticePolicy.classify("注入通道已断开：binder died\n请重新开启注入通道。"))
        assertEquals(NoticeTone.ERROR, NoticePolicy.classify("无法启动麦克风前台服务，未开启变声"))
    }

    @Test
    fun warningsAskForUserAction() {
        assertEquals(NoticeTone.WARN, NoticePolicy.classify("请先停止变声，再切换引擎档位"))
        assertEquals(NoticeTone.WARN, NoticePolicy.classify("需要麦克风权限才能启动变声，请前往系统设置开启"))
        assertEquals(NoticeTone.WARN, NoticePolicy.classify("Shizuku 未就绪，检测到 Root，正在切换 Root 注入；本机试听不中断"))
        assertEquals(NoticeTone.WARN, NoticePolicy.classify("角色已切换；旧引擎已停止，请重新开启变声"))
        assertEquals(NoticeTone.WARN, NoticePolicy.classify("社区模型导入已取消"))
    }

    @Test
    fun successAndInfoMessages() {
        assertEquals(NoticeTone.SUCCESS, NoticePolicy.classify("模型导入完成，可在我的模型中使用"))
        assertEquals(NoticeTone.SUCCESS, NoticePolicy.classify("头像已更新：派蒙"))
        assertEquals(NoticeTone.SUCCESS, NoticePolicy.classify("遥测报告已复制到剪贴板并生成 Markdown 分享文件"))
        assertEquals(NoticeTone.INFO, NoticePolicy.classify(BusStatusProjection.INJECT_OPENING_PROGRESS))
        assertEquals(NoticeTone.INFO, NoticePolicy.classify("已切到后台：变声注入继续运行（前台服务常驻）"))
        assertEquals(NoticeTone.INFO, NoticePolicy.classify("   "))
    }

    @Test
    fun durationsAreTieredAndCappedForReading() {
        val short = 10
        val info = NoticePolicy.durationMs(NoticeTone.INFO, short)
        val success = NoticePolicy.durationMs(NoticeTone.SUCCESS, short)
        val warn = NoticePolicy.durationMs(NoticeTone.WARN, short)
        val error = NoticePolicy.durationMs(NoticeTone.ERROR, short)
        assertEquals(2_500L, info)
        assertEquals(info, success)
        assertTrue("警告停留更久：$warn", warn > success)
        assertTrue("失败停留最久：$error", error > warn)
        // 长文按字数加阅读时间，单调不减，且封顶。
        val longer = NoticePolicy.durationMs(NoticeTone.INFO, NoticePolicy.READ_FREE_CHARS + 20)
        assertEquals(info + 20 * NoticePolicy.READ_MS_PER_CHAR, longer)
        assertEquals(NoticePolicy.MAX_MS, NoticePolicy.durationMs(NoticeTone.ERROR, 400))
        var last = 0L
        for (len in 0..200 step 10) {
            val d = NoticePolicy.durationMs(NoticeTone.WARN, len)
            assertTrue("时长随字数单调不减：$len", d >= last)
            assertTrue(d <= NoticePolicy.MAX_MS)
            last = d
        }
    }

    @Test
    fun topCapsuleClearsCollapsedIslandForAnyStatusBar() {
        val islandBottom = NoticeGeometry.ISLAND_TOP_DP + NoticeGeometry.ISLAND_HEIGHT_DP
        for (statusBar in listOf(-4f, 0f, 24f, 32f, 38f, 46f, 52f, 80f)) {
            val extra = NoticeGeometry.extraTopDp(statusBar)
            val capsuleTop = statusBar.coerceAtLeast(0f) + extra
            assertTrue("状态栏 ${statusBar}dp：胶囊顶边 $capsuleTop 必须在灵动岛底边之下再留间隙", capsuleTop >= islandBottom + NoticeGeometry.GAP_DP)
            assertTrue("额外下移不能为负：$extra", extra >= NoticeGeometry.GAP_DP)
        }
        // 高状态栏时只多留固定间隙，不会越推越低。
        assertEquals(NoticeGeometry.GAP_DP, NoticeGeometry.extraTopDp(80f), 0.001f)
    }

    @Test
    fun islandGeometryConstantsMatchFloatingHost() {
        val host = source("island/FloatingIslandHost.kt")
        assertEquals(6f, NoticeGeometry.ISLAND_TOP_DP, 0f)
        assertEquals(40f, NoticeGeometry.ISLAND_HEIGHT_DP, 0f)
        assertTrue("灵动岛贴挖孔的最低顶边改了，要同步 NoticeGeometry.ISLAND_TOP_DP",
            host.contains("val minTop = (6f * context.resources.displayMetrics.density)"))
        assertTrue("灵动岛估算高度改了，要同步 NoticeGeometry.ISLAND_HEIGHT_DP",
            host.contains("estimatedPillHeightPx() = (40f * context.resources.displayMetrics.density)"))
    }

    @Test
    fun noticeCapsuleAnimatesOnLayerOnlyWithoutBlur() {
        val capsule = source("GlassNotice.kt")
        assertTrue("进出场必须只在 graphicsLayer 里读动画值", capsule.contains(".graphicsLayer {"))
        assertTrue("透明度逐指令调制，不开离屏层", capsule.contains("compositingStrategy = CompositingStrategy.ModulateAlpha"))
        for (banned in listOf("AnimatedVisibility", "blur(", "RenderEffect", "Haze", "layerBackdrop", "CompositingStrategy.Offscreen", "Color(0x")) {
            assertFalse("提示胶囊不得出现 $banned", capsule.contains(banned))
        }
        val palette = source("GlassPalette.kt")
        assertTrue(palette.contains("fun noticeToneInk(tone: NoticeTone)"))
        assertTrue(palette.contains("fun noticeRim(tone: NoticeTone)"))
    }
}
