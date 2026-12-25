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

/** T-130：控制中心磁贴一点就开、一点就停，面板开着时写的永远是此刻的真实状态。 */
class QuickTileTest {

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")
    private val tile by lazy { src("WhaleVcTileService.kt") }

    @Test fun theFaceSaysWhatIsReallyRunning() {
        assertEquals(TileFace(false, "点击开启变声"), TileFace.of(EngineMode.OFF, engine = false, inject = false))
        assertEquals(TileFace(true, "正在启动…"), TileFace.of(EngineMode.STARTING, engine = false, inject = false))
        assertEquals(TileFace(true, "运行中 · 试听"), TileFace.of(EngineMode.PREVIEW, engine = true, inject = false))
        assertEquals(TileFace(true, "运行中 · 通道已开"), TileFace.of(EngineMode.INJECTING, engine = true, inject = true))
        assertEquals(TileFace(true, "通道已开"), TileFace.of(EngineMode.OFF, engine = false, inject = true))
        for (mode in EngineMode.entries.filter { it != EngineMode.STARTING }) {
            assertEquals("什么都没在跑就不能亮着：$mode", TileFace(false, "点击开启变声"), TileFace.of(mode, engine = false, inject = false, stopping = true))
        }
    }

    /** 点停止之后：先断注入、再停引擎，途中协调器的状态可能先一步变成「待命」。全程只能是「正在停止」→「点击开启」。 */
    @Test fun stoppingNeverFlashesBackToRunning() {
        val steps = listOf(
            Triple(EngineMode.STOPPING, true, true),
            Triple(EngineMode.STOPPING, true, false),
            Triple(EngineMode.OFF, true, false),
            Triple(EngineMode.INJECTING, true, false),
            Triple(EngineMode.OFF, false, false),
        )
        val words = steps.map { (mode, engine, inject) -> TileFace.of(mode, engine, inject, stopping = true) }.distinct()
        assertEquals(listOf(TileFace(false, "正在停止…"), TileFace(false, "点击开启变声")), words)
    }

    @Test fun thePanelFollowsEveryChangeWhileItIsOpen() {
        val listening = tile.substringAfter("override fun onStartListening() {").substringBefore("\n    }\n")
        assertTrue("拉开就先写一次", listening.indexOf("show(face())") in 0 until listening.indexOf("scope.launch"))
        assertTrue("之后跟着真实状态走", listening.contains("combine(revision, IslandStateBus.snapshot)") && listening.contains(".distinctUntilChanged()"))
        assertTrue("收起面板就不再听", tile.substringAfter("override fun onStopListening() {").substringBefore("\n    }\n").contains("watching?.cancel()"))
        assertTrue(tile.substringAfter("override fun onDestroy() {").substringBefore("\n    }\n").contains("scope.cancel()"))
        val face = tile.substringAfter("private fun face(): TileFace {").substringBefore("\n    }\n")
        assertTrue("亮不亮看引擎与注入本身，不看转述", face.contains("AppAudioPreview.isRunning()") && face.contains("VirtualMicEngine.isRunning()"))
        val stop = tile.substringAfter("override fun onClick() {").substringBefore("if (isLocked) {")
        assertFalse("停机还没完就别替它宣布已经停了", stop.substringBefore("if (!WhaleCommandCoordinator.dispatch(").contains("syncRuntime("))
        assertTrue("启动到一半也能点停", stop.contains("WhaleCommandCoordinator.currentMode() == EngineMode.STARTING"))
        assertFalse("系统的刷新请求对普通磁贴无效，不再空调用", tile.contains("requestListeningState("))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android.service.quicksettings.TOGGLEABLE_TILE"))
        assertFalse("主动模式的磁贴在进程被杀后会停在旧状态", manifest.contains("ACTIVE_TILE"))
        assertTrue("锁屏时先解锁再开麦", tile.contains("unlockAndRun { launchQuickStart() }"))
    }

    @Test fun theSystemsAnswerDecidesWhatIsSaid() {
        assertEquals(QuickTile.Answer.ADDED, QuickTile.answerOf(2))
        assertEquals("本来就在", QuickTile.Answer.ADDED, QuickTile.answerOf(1))
        assertEquals("用户没同意", QuickTile.Answer.DECLINED, QuickTile.answerOf(0))
        assertEquals("直接关掉了询问", QuickTile.Answer.DECLINED, QuickTile.answerOf(3))
        for (error in 1000..1005) assertEquals("没问成：$error", QuickTile.Answer.BY_HAND, QuickTile.answerOf(error))
    }

    @Test fun settingsOfferItAndNeverPretend() {
        val group = src("GlassSettingsScreen.kt").substringAfter("SectionLabel2(\"悬浮与快捷\")").substringBefore("SectionLabel2(\"引擎与资源\")")
        assertTrue(group.contains("QuickTileRow { vm.postNotice(it) }"))
        val source = src("QuickTile.kt")
        val row = source.substringAfter("internal fun QuickTileRow(")
        assertTrue("加上以后不再可点", row.contains("onClick = if (added) null else ({ asked = true; QuickTile.ask(context, tell) }),"))
        assertTrue("点过了还没加上，就教手动的办法", row.contains("added -> null\n            asked -> \"没弹出询问的话，在控制中心的编辑页里拖上去\"\n"))
        val ask = source.substringAfter("fun ask(").substringBefore("\n    }\n")
        assertTrue("老系统、没有这项服务、出错，都给出能照做的办法", ask.contains("return tell(byHand)") && ask.contains(".onFailure { tell(byHand) }") && ask.contains("Answer.BY_HAND -> tell(byHand)"))
        for (hook in listOf("override fun onTileAdded() {", "override fun onStartListening() {")) {
            assertTrue("$hook 说明磁贴真的在", tile.substringAfter(hook).substringBefore("\n    }\n").contains("QuickTile.note(this, added = true)"))
        }
        assertTrue(tile.substringAfter("override fun onTileRemoved() {").substringBefore("\n    }\n").contains("QuickTile.note(this, added = false)"))
    }
}
