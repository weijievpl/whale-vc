/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.island

import java.io.File
import com.rvc.app.ui.design.WhaleTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IslandNoticeTest {
    private val base = IslandSnapshot(runtimeStatus = "变声运行中")

    @Test fun activeNoticeWinsUntilItExpiresThenRuntimeStatusReturns() {
        val s = IslandNoticePolicy.post(base, seq = 1, text = "悬浮窗启动失败", nowUptimeMs = 1_000, ttlMs = 2_500)
        assertEquals("悬浮窗启动失败", IslandNoticePolicy.displayText(s, 1_000))
        assertEquals("悬浮窗启动失败", IslandNoticePolicy.displayText(s, 3_499))
        assertEquals("变声运行中", IslandNoticePolicy.displayText(s, 3_500))
    }

    @Test fun noticeNeverOverwritesRuntimeStatus() {
        val s = IslandNoticePolicy.post(base, 1, "Shizuku 免 Root 已就绪", 0, 2_500)
        assertEquals("变声运行中", s.runtimeStatus)
    }

    @Test fun staleTimerCannotClearANewerNotice() {
        val first = IslandNoticePolicy.post(base, 1, "A", 0, 2_500)
        val second = IslandNoticePolicy.post(first, 2, "B", 100, 2_500)
        val afterStaleClear = IslandNoticePolicy.clearIfCurrent(second, 1)
        assertEquals("B", afterStaleClear.notice?.text)
        assertNull(IslandNoticePolicy.clearIfCurrent(afterStaleClear, 2).notice)
    }

    @Test fun lateOlderNoticeCannotReplaceNewerOne() {
        val newer = IslandNoticePolicy.post(base, 5, "新", 0, 2_500)
        val late = IslandNoticePolicy.post(newer, 4, "旧", 10, 2_500)
        assertEquals("新", late.notice?.text)
        assertEquals(5L, late.notice?.seq)
    }

    @Test fun ttlIsClampedToSaneBounds() {
        assertEquals(500L, IslandNoticePolicy.post(base, 1, "x", 0, 1).notice!!.expiresAtUptimeMs)
        assertEquals(60_000L, IslandNoticePolicy.post(base, 1, "x", 0, Long.MAX_VALUE).notice!!.expiresAtUptimeMs)
    }

    @Test fun remainingTimeNeverNegative() {
        val n = IslandNotice(1, "x", 1_000)
        assertEquals(400L, IslandNoticePolicy.remainingMs(n, 600))
        assertEquals(0L, IslandNoticePolicy.remainingMs(n, 5_000))
    }

    @Test fun busAssignsMonotonicSequenceAndKeepsRuntimeStatus() {
        IslandStateBus.update { it.copy(runtimeStatus = "鲸变已就绪", notice = null) }
        val a = IslandStateBus.notify("一", nowUptimeMs = 10)
        val b = IslandStateBus.notify("二", nowUptimeMs = 20)
        assertTrue(b > a)
        assertEquals("二", IslandStateBus.snapshot.value.notice?.text)
        IslandStateBus.clearNotice(a)
        assertEquals("二", IslandStateBus.snapshot.value.notice?.text)
        IslandStateBus.clearNotice(b)
        assertNull(IslandStateBus.snapshot.value.notice)
        assertEquals("鲸变已就绪", IslandStateBus.snapshot.value.runtimeStatus)
    }

    @Test fun stateDescriptionMatchesStatusDot() {
        assertEquals("原声保命中", islandStateDescription(base.copy(bypass = true, engineRunning = true)))
        assertEquals("变声运行中", islandStateDescription(base.copy(engineRunning = true)))
        assertEquals("读屏也听得出没送到", "变声运行中，还没送到对方", islandStateDescription(base.copy(engineRunning = true, lamp = WhaleTone.WARN)))
        assertEquals("变声运行中，对方听不到变声", islandStateDescription(base.copy(engineRunning = true, lamp = WhaleTone.DANGER)))
        assertEquals("待命", islandStateDescription(base.copy(engineRunning = false)))
    }

    private fun javaRoot(): File = listOf(File("src/main/java"), File("app/src/main/java"), File("android/app/src/main/java"))
        .first { it.isDirectory }

    @Test fun onlyCoordinatorWritesRuntimeStatus() {
        val writers = javaRoot().walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("runtimeStatus =") }
            .map { it.name }.toSet()
        assertEquals(setOf("WhaleCommandCoordinator.kt"), writers)
    }

    @Test fun collapsedCapsuleExposesTalkBackButtonSemantics() {
        val src = File(javaRoot(), "com/rvc/app/island/IslandConsole.kt").readText()
        val capsule = src.substringAfter("fun IslandCollapsedCapsule(")
        assertTrue(capsule.contains(".semantics(mergeDescendants = true)"))
        assertTrue(capsule.contains("role = Role.Button"))
        assertTrue(capsule.contains("contentDescription = "))
        assertTrue(capsule.contains("stateDescription = islandStateDescription(state)"))
        assertTrue(capsule.contains("onClick(label = "))
        assertTrue(capsule.contains("customActions = listOf("))
        assertFalse(src.contains("statusText"))
        assertTrue(src.contains("liveRegion = LiveRegionMode.Polite"))
    }
}
