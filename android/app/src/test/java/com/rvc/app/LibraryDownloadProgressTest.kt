/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第二波 5b：下载主操作收敛、封面进度环、底部任务条可取消，进度只按 5% 档位刷新。 */
class LibraryDownloadProgressTest {

    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun progressIsBucketedToFivePercentSteps() {
        assertEquals(0, DownloadProgressPolicy.bucket(0))
        assertEquals(0, DownloadProgressPolicy.bucket(4))
        assertEquals(5, DownloadProgressPolicy.bucket(5))
        assertEquals(95, DownloadProgressPolicy.bucket(99))
        assertEquals(100, DownloadProgressPolicy.bucket(100))
        assertEquals(0, DownloadProgressPolicy.bucket(-3))
        assertEquals(100, DownloadProgressPolicy.bucket(140))
        assertEquals("0..100 只有 21 个显示档位", 21, (0..100).map(DownloadProgressPolicy::bucket).toSet().size)
    }

    @Test
    fun phasesFollowTheControllerSegments() {
        assertEquals("正在准备", DownloadProgressPolicy.phase(2))
        assertEquals("下载中", DownloadProgressPolicy.phase(5))
        assertEquals("下载中", DownloadProgressPolicy.phase(71))
        assertEquals("正在校验文件", DownloadProgressPolicy.phase(72))
        assertEquals("本机量化中", DownloadProgressPolicy.phase(80))
        assertEquals("正在注册音色", DownloadProgressPolicy.phase(97))
    }

    @Test
    fun viewIsStableWithinABucketSoDistinctUntilChangedSkipsRedraws() {
        assertEquals(DownloadProgressPolicy.view("a", 12), DownloadProgressPolicy.view("a", 14))
        assertNotEquals(DownloadProgressPolicy.view("a", 14), DownloadProgressPolicy.view("a", 15))
        assertNotEquals(DownloadProgressPolicy.view("a", 20), DownloadProgressPolicy.view("b", 20))
        assertNull(DownloadProgressPolicy.view(null, 10))
        assertNull(DownloadProgressPolicy.view("a", null))
    }

    @Test
    fun taskBarShowsOneTaskByPriorityAndOnlyRealCancels() {
        fun task(
            builtin: DownloadProgressPolicy.View? = null,
            builtinCancellable: Boolean = true,
            cancelling: Boolean = false,
            community: Boolean = false,
            local: Boolean = false,
            localCancellable: Boolean = false,
        ) = LibraryTaskPolicy.current(
            builtin = builtin, builtinName = "派蒙", builtinCancellable = builtinCancellable, builtinCancelling = cancelling,
            communityImporting = community, communityStage = "下载 pth", communityPercent = 37,
            localImporting = local, localStage = null, localPercent = 42, localCancellable = localCancellable,
        )
        assertNull(task())
        val b = task(builtin = DownloadProgressPolicy.view("v", 33), community = true, local = true)
        assertEquals(LibraryTaskPolicy.Kind.BUILTIN_DOWNLOAD, b?.kind)
        assertEquals("正在下载「派蒙」", b?.title)
        assertEquals("下载中 · 30%", b?.detail)
        assertTrue(b?.cancellable == true)
        assertFalse("没有可取消的 Job 就不给取消", task(builtin = DownloadProgressPolicy.view("v", 33), builtinCancellable = false)?.cancellable == true)
        val c = task(builtin = DownloadProgressPolicy.view("v", 33), cancelling = true)
        assertEquals("正在取消…", c?.detail)
        assertFalse("取消中不再重复给取消", c?.cancellable == true)
        assertEquals(LibraryTaskPolicy.Kind.COMMUNITY_IMPORT, task(community = true, local = true)?.kind)
        assertEquals(35, task(community = true)?.percent)
        val l = task(local = true)
        assertEquals(LibraryTaskPolicy.Kind.LOCAL_IMPORT, l?.kind)
        assertEquals("正在导入…", l?.detail)
        assertEquals(40, l?.percent)
        assertFalse(l?.cancellable == true)
        assertTrue(task(local = true, localCancellable = true)?.cancellable == true)
    }

    @Test
    fun cardsAndTaskBarAreWiredAndRedrawOnlyPerBucket() {
        val screen = source("GlassRealModelScreen.kt")
        assertTrue("内置下载进度按 5% 档位去重后再订阅",
            screen.contains(".map { DownloadProgressPolicy.view(it.activeImport?.voiceId, it.activeImport?.percent) }") &&
                screen.contains(".distinctUntilChanged()"))
        assertFalse("不再整包订阅广场状态（每个数据块都会重组整页）", screen.contains("VoicePlazaController.state.collectAsState()"))
        assertTrue(screen.contains("progress = entryProgress?.percent,"))
        assertTrue("未安装卡片主操作为「下载」", screen.contains("installedRole == null -> \"下载\""))
        assertTrue(screen.contains("installedRole == null -> startBuiltinDownload(entry)"))
        assertTrue(screen.contains("LibraryTaskBar("))
        assertTrue(screen.contains("LibraryTaskPolicy.Kind.BUILTIN_DOWNLOAD -> {") && screen.contains("plazaJob?.cancel()"))
        assertTrue(screen.contains("LibraryTaskPolicy.Kind.COMMUNITY_IMPORT -> communityImportJob?.cancel()"))
        for (gone in listOf("fullSpan(\"download-status\")", "fullSpan(\"community-status\")", "ModelStatusCard(")) {
            assertFalse("顶部会被滚走的状态卡已由任务条替代：$gone", screen.contains(gone))
        }
        val library = source("GlassModelLibrary.kt")
        assertTrue(library.contains("progress: Int? = null,"))
        assertTrue(library.contains("CoverProgressRing(progress)"))
        assertTrue(library.contains("GlassPalette.libraryCoverDim()"))
        assertTrue(library.contains("progressBarRangeInfo = ProgressBarRangeInfo(task.percent / 100f, 0f..1f)"))
        assertTrue(source("GlassPalette.kt").contains("fun libraryProgressTrack(): Color"))
    }

    @Test
    fun builtinDownloadCancelStopsPromptlyWithoutAFakeFailureNotice() {
        val controller = source("VoicePlazaController.kt")
        assertEquals("pth 与 index 两段下载都在进度回调里响应取消", 2,
            Regex(Regex.escape("if (installJob?.isActive == false) throw kotlinx.coroutines.CancellationException(\"下载已取消\")")).findAll(controller).count())
        assertTrue(controller.contains("if (!pthOk) {\n                    currentCoroutineContext().ensureActive()"))
        assertTrue(controller.contains("if (!idxOk) {\n                        currentCoroutineContext().ensureActive()"))
    }
}
