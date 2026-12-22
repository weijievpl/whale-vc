/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlin.math.floor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-121：每一帧都会跑的那几段算法，以及「数值在动、页面不动」——后者真的在 JVM 上跑组合来数。 */
class RenderHotPathTest {

    private val steps = (0..200).map { it / 200f }

    // ---------------------------------------------------------------- 切页

    /** 各页的到场程度加起来是 1，所以连点几个页签、三页一起在动的时候，也最多只有一页看得见。 */
    @Test fun atMostOnePageIsDrawnWhileSwitchingTabs() {
        assertEquals(1f, PageFadePolicy.alpha(1f), 0f)
        assertEquals(0f, PageFadePolicy.alpha(0f), 0f)
        for (coming in steps) for (share in listOf(0f, .3f, .5f, 1f)) {
            val shown = listOf(coming, (1f - coming) * share, (1f - coming) * (1f - share)).count { PageFadePolicy.alpha(it) > 0f }
            assertTrue("进度 $coming：同时画了 $shown 页", shown <= 1)
        }
    }

    /** 中途点回去：透明度只跟着到场程度走，接得上，不闪。 */
    @Test fun turningBackHalfwayNeverJumps() {
        for ((a, b) in steps.zipWithNext()) {
            val change = PageFadePolicy.alpha(b) - PageFadePolicy.alpha(a)
            assertTrue("$a → $b 跳了 $change", change >= 0f && change <= 2f * (b - a) + 1e-4f)
        }
        assertTrue("弹过头也不越界", PageFadePolicy.alpha(1.2f) == 1f && PageFadePolicy.alpha(-.2f) == 0f)
    }

    // ---------------------------------------------------------------- 工坊刻度

    @Test fun theReelLightsWholeTicksOnly() {
        assertTrue("没开始：一根都不亮", ReelTicks.split(0f) < 0f && ReelTicks.split(Float.NaN) < 0f)
        assertTrue("做完：全亮", ReelTicks.split(1f) > 1f)
        for (i in 1..999) {
            val done = i / 1000f
            val at = ReelTicks.split(done) * ReelTicks.LAST
            assertEquals("分界落在两根刻度正中：$done", .5f, at - floor(at), 1e-2f)
            assertEquals("走到哪根亮到哪根：$done", (done * ReelTicks.LAST).toInt(), floor(at).toInt())
        }
    }

    // ---------------------------------------------------------------- 重组次数

    @Composable private fun Leaf(read: () -> Unit) = read()

    /** 转换进度推进一整轮：页面一次都不重组，只有读进度的那一小块跟着动；换了阶段，页面才更新。 */
    @Test fun conversionProgressNeverRecomposesTheWorkshopPage() {
        val live = mutableStateOf(RvcViewModel.OfflineConvertUiState(running = true, stage = "正在转换"))
        var pages = 0
        var readings = 0
        var stageOnPage = ""
        ComposeStage().use { stage ->
            stage.show {
                val state by remember { workshopPageState(live) }
                pages++
                stageOnPage = state.stage
                Leaf { live.value.progress; readings++ }
            }
            assertEquals("开头各组合一次", 1 to 1, pages to readings)
            for (i in 1..100) {
                live.value = live.value.copy(progress = i / 100f)
                stage.frame()
            }
            assertEquals("进度走了一百步", 1 to 101, pages to readings)
            live.value = live.value.copy(stage = "正在写出文件")
            stage.frame()
            assertEquals(2, pages)
            assertEquals("正在写出文件", stageOnPage)
        }
    }

    /** 页面拿到的那一份状态在进度推进时是同一个对象，传下去的卡片也就能整张跳过。 */
    @Test fun theWorkshopPageStateKeepsItsIdentityWhileProgressMoves() {
        val live = mutableStateOf(RvcViewModel.OfflineConvertUiState(running = true, stage = "正在转换", detail = "音色"))
        val page = workshopPageState(live)
        val before = page.value
        live.value = live.value.copy(progress = .37f)
        assertSame(before, page.value)
        live.value = live.value.copy(error = "磁盘满了")
        assertNotSame(before, page.value)
        assertEquals("磁盘满了" to 0f, page.value.error to page.value.progress)
    }
}
