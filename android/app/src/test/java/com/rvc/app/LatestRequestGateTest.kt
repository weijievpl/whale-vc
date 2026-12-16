/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatestRequestGateTest {
    @Test fun onlyTheLatestTokenIsCurrent() {
        val g = LatestRequestGate()
        val a = g.begin()
        assertTrue(g.isCurrent(a))
        val b = g.begin()
        assertFalse("A 的迟到响应必须被丢弃", g.isCurrent(a))
        assertTrue(g.isCurrent(b))
    }

    @Test fun interleavedCompletionAcceptsOnlyLatest() {
        val g = LatestRequestGate()
        val tokens = (1..5).map { g.begin() }
        val accepted = tokens.reversed().filter { g.isCurrent(it) }
        assertTrue(accepted == listOf(tokens.last()))
    }

    @Test fun invalidateDropsInFlightResultAfterDialogCloses() {
        val g = LatestRequestGate()
        val t = g.begin()
        g.invalidate()
        assertFalse(g.isCurrent(t))
    }

    @Test fun modelScopeDetailUsesGateAndCancelsPreviousJob() {
        val src = listOf(File("src/main/java"), File("app/src/main/java"), File("android/app/src/main/java"))
            .first { it.isDirectory }.resolve("com/rvc/app/GlassRealModelScreen.kt").readText()
        val open = src.substringAfter("fun openModel(").substringBefore("LaunchedEffect(")
        assertTrue(open.contains("detailJob?.cancel()"))
        assertTrue(open.contains("val token = detailGate.begin()"))
        assertTrue(open.contains("if (!detailGate.isCurrent(token) || detailModel?.repoId != model.repoId) return@launch"))
        assertTrue(open.indexOf("detailGate.isCurrent(token)") < open.indexOf("modelFiles = result.files"))
        assertTrue(src.contains("detailGate.invalidate(); detailJob?.cancel()"))
    }

    @Test fun pthCancelButtonOnlyShownWhileCancellable() {
        val src = listOf(File("src/main/java"), File("app/src/main/java"), File("android/app/src/main/java"))
            .first { it.isDirectory }.resolve("com/rvc/app/GlassRealModelScreen.kt").readText()
        // 第二波 5b：导入状态改由底部任务条显示，「取消」只在 pth 转换真正可取消时出现。
        assertTrue(src.contains("LibraryTaskPolicy.Kind.LOCAL_IMPORT -> if (pthImportCancellable) vm.cancelPthImport()"))
        assertTrue(src.contains("localCancellable = pthImportCancellable,"))
    }
}
