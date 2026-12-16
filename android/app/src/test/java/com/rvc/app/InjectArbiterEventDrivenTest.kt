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

/** 性能 P8：按需注入仲裁事件驱动 + 低频兜底 + 冷却补读 + A/B 开关；注入链路与 #120 shell 麦守卫不动。 */
class InjectArbiterEventDrivenTest {

    private val P = InjectArbiterPacer
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    /** 按调度器在 [0, horizonMs) 内模拟仲裁循环，返回实际读录音活动的时刻。事件在给定时刻到达。 */
    private fun simulate(eventDriven: Boolean, events: List<Long>, horizonMs: Long): List<Long> {
        var s = P.start(0L).copy(eventDriven = eventDriven)
        val pending = events.sorted().toMutableList()
        val reads = mutableListOf<Long>()
        var now = 0L
        while (now < horizonMs) {
            val due = P.dueAtMs(s)
            val nextEvent = pending.firstOrNull()
            if (eventDriven && nextEvent != null && nextEvent < due) {
                now = nextEvent
                pending.removeAt(0)
                s = P.onEvent(s, now)
                continue
            }
            now = maxOf(now, due)
            if (now >= horizonMs) break
            reads += now
            s = P.afterRead(s, now, P.NO_CLOSE_DUE)
        }
        return reads
    }

    @Test
    fun legacyModeKeepsTheOneSecondPollForAb() {
        val reads = simulate(eventDriven = false, events = listOf(2_500L, 7_100L), horizonMs = 60_000L)
        assertEquals("旧行为：每秒一次", 59, reads.size)
        assertEquals(1_000L, reads.first())
        val s = P.afterRead(fresh(eventDriven = false), 5_000L, null)
        assertEquals("读失败也是 1 秒后再读", 6_000L, P.dueAtMs(s))
    }

    @Test
    fun eventModeReadsSoonAfterARecordingChangeAndRarelyOtherwise() {
        val events = listOf(12_000L, 12_040L, 12_090L, 31_000L)
        val reads = simulate(eventDriven = true, events = events, horizonMs = 60_000L)
        assertEquals("开始后尽快读一次（目标可能早已在录音）", 500L, reads.first())
        assertTrue("一串 start/update 合并成一次读，去抖 150ms：$reads", reads.contains(12_150L))
        assertTrue(reads.contains(31_150L))
        assertEquals("同一串事件只读一次", 1, reads.count { it in 12_000L..12_499L })
        assertEquals("60 秒内只读 7 次（旧行为 59 次）：$reads", listOf(500L, 10_500L, 12_150L, 22_150L, 31_150L, 41_150L, 51_150L), reads)
        for (i in 1 until reads.size) {
            assertTrue("任意两次读至少隔 ${P.MIN_SPACING_MS}ms", reads[i] - reads[i - 1] >= P.MIN_SPACING_MS)
            assertTrue("兜底：最久 ${P.FALLBACK_MS}ms 必读一次", reads[i] - reads[i - 1] <= P.FALLBACK_MS)
        }
    }

    @Test
    fun anEventRightAfterAReadWaitsOnlyForTheMinimumSpacing() {
        val afterRead = P.afterRead(fresh(eventDriven = true), 1_000L, P.NO_CLOSE_DUE)
        assertEquals(11_000L, P.dueAtMs(afterRead))
        assertEquals(1_500L, P.dueAtMs(P.onEvent(afterRead, 1_100L)))
        assertEquals(4_150L, P.dueAtMs(P.onEvent(afterRead, 4_000L)))
        val twice = P.onEvent(P.onEvent(afterRead, 4_000L), 4_100L)
        assertEquals("后续事件不推迟已排好的读", 4_150L, P.dueAtMs(twice))
    }

    @Test
    fun coolingCloseIsReadOnTimeButNeverFasterThanTheOldPoll() {
        val cooling = P.afterRead(fresh(eventDriven = true), 20_000L, 3_000L)
        assertEquals("冷却到期那一刻补读，按时关闭", 23_000L, P.dueAtMs(cooling))
        val overdue = P.afterRead(fresh(eventDriven = true), 20_000L, 0L)
        assertEquals("已到期也至少隔 1 秒（关闭生效前不会连读）", 21_000L, P.dueAtMs(overdue))
        val closed = P.afterRead(cooling, 23_000L, P.NO_CLOSE_DUE)
        assertEquals("关掉后回到低频兜底", 33_000L, P.dueAtMs(closed))
    }

    @Test
    fun failedReadsRetryWithoutStormingAndKeepThePendingEvent() {
        val pendingEvent = P.onEvent(P.afterRead(fresh(eventDriven = true), 0L, P.NO_CLOSE_DUE), 5_000L)
        val failed = P.afterRead(pendingEvent, 5_150L, null)
        assertEquals("读失败保留待读事件", 5_000L, failed.pendingSinceMs)
        assertEquals("Shizuku / su 暂时不可用时 2 秒重试", 7_150L, P.dueAtMs(failed))
        val recovered = P.afterRead(failed, 7_150L, P.NO_CLOSE_DUE)
        assertEquals(null, recovered.pendingSinceMs)
        assertEquals(17_150L, P.dueAtMs(recovered))
        val fallbackFailed = P.afterRead(P.afterRead(fresh(eventDriven = true), 0L, P.NO_CLOSE_DUE), 10_000L, null)
        assertEquals("兜底读失败同样 2 秒后重试", 12_000L, P.dueAtMs(fallbackFailed))
    }

    @Test
    fun whilePreviewIsStoppedOnlyCheapChecksRunAndTheFirstLiveTickReads() {
        val idle = P.afterIdle(P.afterRead(fresh(eventDriven = true), 0L, P.NO_CLOSE_DUE), 3_000L)
        assertTrue(idle.idle)
        assertEquals("空转检查 1 秒一次，不读录音活动", 4_000L, P.dueAtMs(idle))
        assertEquals("开跑后的第一拍要读", 3_000L, idle.pendingSinceMs)
        assertFalse(P.afterRead(idle, 4_000L, P.NO_CLOSE_DUE).idle)
    }

    @Test
    fun graceStartsAtTheStopEvenWhenOnlyFallbackReadsRefreshedTheTarget() {
        val wechat = "11-10 08:23:17:086 rec start riid:1 uid:10318 session:2 src:MIC not silenced pack:com.tencent.mm"
        val stop = "11-10 08:23:27:086 rec stop riid:1 uid:10318 session:2 src:MIC not silenced pack:com.tencent.mm"
        // 目标持续录音时事件驱动只靠兜底读刷新（上一次是 9 秒前），停止那次读不能拿旧值直接判关闭。
        val lastActive = P.lastActiveAfterRead(eventDriven = true, hadTargets = true, hasTargets = false, lastActiveMs = 1_000L, nowMs = 10_000L)
        assertEquals(10_000L, lastActive)
        val action = InjectArbiter.decide(
            active = InjectArbiter.replay(listOf(wechat, stop)), selfUid = 10_344, enabled = true, open = true,
            openPresets = setOf(1), nowMs = 10_000L, lastActiveMs = lastActive, openUids = setOf(10_318),
        )
        assertTrue("刚停：冷却中，不拆注入（连发语音不会反复重建、不连带杀 shell 并发麦）", action is InjectArbiter.Action.Keep)
        assertEquals("旧的每秒轮询行为不变", 1_000L,
            P.lastActiveAfterRead(eventDriven = false, hadTargets = true, hasTargets = false, lastActiveMs = 1_000L, nowMs = 10_000L))
        assertEquals("冷却期内后续读不再刷新", 10_000L,
            P.lastActiveAfterRead(eventDriven = true, hadTargets = false, hasTargets = false, lastActiveMs = 10_000L, nowMs = 12_000L))
        assertEquals(12_000L, P.lastActiveAfterRead(eventDriven = true, hadTargets = false, hasTargets = true, lastActiveMs = 0L, nowMs = 12_000L))
    }

    @Test
    fun viewModelLoopIsEventDrivenWithFallbackAndIgnoresScreenState() {
        val vm = src("RvcViewModel.kt")
        val loop = vm.substringAfter("    private fun startArbiter() {").substringBefore("    private fun stopArbiter() {")
        assertTrue(loop.contains("core.prefs.getBoolean(InjectArbiterPacer.KEY_EVENT_DRIVEN, true)"))
        assertTrue(loop.contains("RecordingActivityWatcher.register(getApplication<Application>()) { wakeups.trySend(Unit) }"))
        assertTrue(loop.contains("InjectArbiterPacer.waitMs(pacer, android.os.SystemClock.elapsedRealtime())"))
        assertTrue(loop.contains("kotlinx.coroutines.withTimeoutOrNull(wait) { wakeups.receive() }"))
        assertTrue("退出时注销录音回调", loop.substringAfter("} finally {").contains("watcher?.close()"))
        assertTrue("变声未运行时不读", loop.contains("if (!AppAudioPreview.isRunning()) {"))
        assertFalse("不再固定每秒 delay", loop.contains("kotlinx.coroutines.delay(InjectArbiter.POLL_MS)"))
        for (screen in listOf("uiVisible", "isInteractive", "SCREEN_OFF", "isScreenOn", "setUiVisible")) {
            assertFalse("灭屏通话 / 发语音不能停检：$screen", loop.contains(screen))
        }
        val tick = vm.substringAfter("private suspend fun tickArbiter()").substringBefore("/** 仲裁器最近一次")
        assertTrue(tick.contains("return@withContext null"))
        assertTrue(tick.contains("InjectArbiterPacer.lastActiveAfterRead("))
        assertTrue("冷却补读只针对仲裁器自己开的注入", tick.contains("targets.isEmpty() && VirtualMicEngine.isRunning() && arbiterOwnsInjection"))
        val settings = src("GlassSettingsScreen.kt").substringAfter("private fun InferenceScheduleSwitches()")
        assertTrue("开发者开关可 A/B 回退", settings.contains("prefs.edit().putBoolean(InjectArbiterPacer.KEY_EVENT_DRIVEN, on)"))
    }

    @Test
    fun injectionChainAndShellMicGuardStayUntouched() {
        val watcher = src("RecordingActivityWatcher.kt")
        val callback = watcher.substringAfter("override fun onRecordingConfigChanged(").substringBefore("\n                }")
        assertTrue("回调里只投递一次唤醒", callback.trimEnd().endsWith("onChange()"))
        for (chain in listOf("WhaleInjectorService", "WhaleShizukuLauncher", "Shizuku", "suExec", "dumpsys")) {
            assertFalse("唤醒信号不碰注入链路：$chain", watcher.substringAfter("internal class RecordingActivityWatcher").contains(chain))
        }
        val arbiter = src("InjectArbiter.kt")
        assertTrue("#120：排除鲸变自己的 uid=2000 shell 麦", arbiter.contains("r.pkg != SHELL_PACKAGE &&") && arbiter.contains("isAppUid(r.uid) &&"))
        val injector = src("inject/WhaleInjectorService.kt")
        assertTrue(injector.contains("private fun sysA11yUids(): List<Int>"))
        assertTrue(injector.contains("private fun a11yBoost(on: Boolean, quiet: Boolean = false): Boolean"))
    }

    private fun fresh(eventDriven: Boolean) = InjectArbiterPacer.State(eventDriven = eventDriven)
}
