package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真机回归（小米 15 Pro，抖音小窗按住说话）：仲裁器把鲸变自己的 shell 并发麦（uid 2000）当目标 →
 * 拆注入（连带杀掉注入进程里的 shell 并发麦）→ 用 uid 2000 重建被 arm 拒绝；同时把 preset 写进用户勾选。
 * 驱动的是生产类 [InjectArbiter]。
 */
class InjectArbiterShellSelfTargetTest {
    private val selfUid = 10_344
    private val shellMic =
        "12-15 10:00:00:000 rec start riid:101 uid:2000 session:801 src:VOICE_RECOGNITION not silenced pack:com.android.shell"
    private val douyin =
        "12-15 10:00:01:000 rec start riid:102 uid:10234 session:802 src:MIC not silenced pack:com.ss.android.ugc.aweme"
    private val wechatCall =
        "12-15 10:00:02:000 rec start riid:103 uid:10318 session:803 src:VOICE_COMMUNICATION not silenced pack:com.tencent.mm"
    private val systemServer =
        "12-15 10:00:00:500 rec start riid:104 uid:1000 session:804 src:MIC not silenced pack:android"

    private fun decide(
        lines: List<String>,
        open: Boolean,
        openPresets: Set<Int> = emptySet(),
        openUids: Set<Int> = emptySet(),
        userOwned: Boolean = false,
        enabled: Boolean = true,
        nowMs: Long = 10_000,
        lastActiveMs: Long = 0,
    ): InjectArbiter.Action = InjectArbiter.decide(
        active = InjectArbiter.replay(lines),
        selfUid = selfUid,
        enabled = enabled,
        open = open,
        openPresets = openPresets,
        nowMs = nowMs,
        lastActiveMs = lastActiveMs,
        openUids = openUids,
        userOwned = userOwned,
    )

    @Test fun ownShellConcurrentMicIsNeverAnInjectTarget() {
        val targets = InjectArbiter.targets(InjectArbiter.replay(listOf(shellMic)), selfUid)
        assertTrue("uid 2000 的 shell 并发麦就是鲸变自己，绝不能当注入目标", targets.isEmpty())
        assertTrue("只有自己的 shell 麦在录 → 不开注入", decide(listOf(shellMic), open = false) is InjectArbiter.Action.Keep)
    }

    @Test fun systemAndShellUidsAreExcludedButCloneAppsStayTargets() {
        assertFalse(InjectArbiter.isAppUid(0))
        assertFalse(InjectArbiter.isAppUid(1_000))
        assertFalse(InjectArbiter.isAppUid(2_000))
        assertFalse("多用户里的 shell 仍是系统 uid", InjectArbiter.isAppUid(1_002_000))
        assertTrue(InjectArbiter.isAppUid(10_234))
        assertTrue("小米分身（user 999）里的抖音仍是普通应用", InjectArbiter.isAppUid(99_910_234))
        val targets = InjectArbiter.targets(InjectArbiter.replay(listOf(shellMic, systemServer, douyin)), selfUid)
        assertEquals(listOf(10_234), targets.map { it.uid })
    }

    @Test fun openActionNeverCarriesUidsTheInjectorRejects() {
        val action = decide(listOf(shellMic, systemServer, douyin), open = false)
        assertTrue("$action", action is InjectArbiter.Action.Open)
        action as InjectArbiter.Action.Open
        assertEquals(setOf(10_234), action.targetUids)
        assertTrue(
            "WhaleInjectorService.arm 对 uid < 10000 一律拒绝",
            action.targetUids.all { it >= InjectArbiter.FIRST_APPLICATION_UID },
        )
        assertEquals("shell 麦的 VOICE_RECOGNITION 不得混进抖音的 preset", setOf(1), action.presets)
    }

    @Test fun userOpenedInjectionIsKeptWhenDouyinStartsRecording() {
        // 用户手动 / 一键变声开的注入按录音源 preset 覆盖，仲裁器手里没有 openPresets / openUids。
        val action = decide(listOf(shellMic, douyin), open = true, userOwned = true)
        assertTrue("不得拆用户的注入：拆注入会连带杀掉 shell 并发麦 → 全零", action is InjectArbiter.Action.Keep)
    }

    @Test fun userOpenedInjectionIsNotClosedWhileIdleOrWhenAutoTurnsOff() {
        assertTrue(decide(emptyList(), open = true, userOwned = true, nowMs = 60_000) is InjectArbiter.Action.Keep)
        assertTrue(decide(listOf(douyin), open = true, userOwned = true, enabled = false) is InjectArbiter.Action.Keep)
        val arbiterOwned = decide(
            listOf(douyin), open = true, openPresets = setOf(1), openUids = setOf(10_234), enabled = false,
        )
        assertTrue("仲裁器自己开的会话，关掉按需模式时仍按原语义收回", arbiterOwned is InjectArbiter.Action.Close)
    }

    @Test fun arbiterSessionIgnoresOwnShellMicAndKeepsCoveredTarget() {
        val action = decide(listOf(shellMic, douyin), open = true, openPresets = setOf(1), openUids = setOf(10_234))
        assertTrue("shell 并发麦（重）启动不得触发重建：$action", action is InjectArbiter.Action.Keep)
    }

    @Test fun arbiterSessionKeepsWhenOneOfTwoTargetsStops() {
        val action = decide(listOf(douyin), open = true, openPresets = setOf(1, 7), openUids = setOf(10_234, 10_318))
        assertTrue("剩下的目标仍被现有规则覆盖，不得拆注入：$action", action is InjectArbiter.Action.Keep)
    }

    @Test fun arbiterSessionStillRebuildsForUncoveredTargetAndClosesAfterGrace() {
        val rebuild = decide(listOf(douyin, wechatCall), open = true, openPresets = setOf(1), openUids = setOf(10_234))
        assertTrue("$rebuild", rebuild is InjectArbiter.Action.Open)
        rebuild as InjectArbiter.Action.Open
        assertEquals(setOf(1, 7), rebuild.presets)
        assertEquals(setOf(10_234, 10_318), rebuild.targetUids)
        val onlyShell = decide(listOf(shellMic), open = true, openPresets = setOf(1), openUids = setOf(10_234))
        assertTrue("只剩自己的 shell 麦不算目标：冷却期过后照常收回仲裁器自己的会话", onlyShell is InjectArbiter.Action.Close)
    }
}
