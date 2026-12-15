package com.rvc.app

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** PR-D3B：试听会话 owner CAS 与输入路由受控恢复的纯 JVM 策略测试。 */
class PreviewHandoffPoliciesTest {
    @Before fun reset() { PreviewSession.resetForTest() }
    @After fun cleanup() { PreviewSession.resetForTest() }

    // ---------------------------------------------------------------- 全局资源 owner

    /** 红队场景：旧 capture 子线程超时被移交收尾权，新会话已认领机架/DPDF 后旧线程才退出。 */
    @Test fun lateCaptureCloseOfOldSessionCannotReleaseNewSessionGlobals() {
        val owner = SessionResourceOwner()
        var releases = 0
        owner.claim(1)
        owner.claim(2) // 新会话在旧子线程退出前认领
        assertFalse(owner.releaseIfOwner(1) { releases++ })
        assertEquals(0, releases)
        assertEquals(2, owner.currentOwner())
        assertTrue(owner.releaseIfOwner(2) { releases++ })
        assertEquals(1, releases)
    }

    @Test fun ownerReleasesExactlyOnceAndZeroIsNeverOwner() {
        val owner = SessionResourceOwner()
        var releases = 0
        owner.claim(0)
        assertFalse(owner.releaseIfOwner(0) { releases++ })
        owner.claim(7)
        assertTrue(owner.releaseIfOwner(7) { releases++ })
        assertFalse("compare-and-clear: second close is a no-op", owner.releaseIfOwner(7) { releases++ })
        assertEquals(1, releases)
    }

    @Test fun throwingReleaseStillClearsOwnership() {
        val owner = SessionResourceOwner()
        owner.claim(3)
        assertTrue(owner.releaseIfOwner(3) { error("native release failed") })
        assertEquals(0, owner.currentOwner())
    }

    @Test fun twoThousandInterleavingsNeverReleaseAnotherSessionsGlobals() {
        val owner = SessionResourceOwner()
        val random = java.util.Random(0xD3B)
        var newest = 0
        val live = mutableSetOf<Int>()
        repeat(2_000) {
            if (live.isEmpty() || random.nextInt(3) == 0) {
                newest++
                owner.claim(newest)
                live += newest
            } else {
                val sid = live.elementAt(random.nextInt(live.size))
                live -= sid
                var released = false
                val ok = owner.releaseIfOwner(sid) { released = true }
                assertEquals("only the newest claimant may release", sid == newest && ok, released)
                if (sid != newest) assertFalse(ok)
            }
        }
    }

    // ---------------------------------------------------------------- PreviewSession.publishIfOwner

    @Test fun publishRunsOnlyForCurrentUnstoppedOwner() {
        val sid = PreviewSession.begin()
        var published = 0
        assertTrue(PreviewSession.publishIfOwner(sid) { published++ })
        PreviewSession.requestStop(sid)
        assertFalse(PreviewSession.publishIfOwner(sid) { published++ })
        assertEquals(1, published)
    }

    /** 旧会话 native start / startRecording 迟到：新会话已 begin，旧引用不得发布到全局。 */
    @Test fun supersededSessionCannotPublishAfterNewerBegin() {
        val old = PreviewSession.begin()
        PreviewSession.abandon(old)
        val newer = PreviewSession.begin()
        var global: String? = null
        assertFalse(PreviewSession.publishIfOwner(old) { global = "old-engine" })
        assertNull(global)
        assertTrue(PreviewSession.publishIfOwner(newer) { global = "new-engine" })
        assertEquals("new-engine", global)
        assertFalse(PreviewSession.publishIfOwner(0) { global = "zero" })
    }

    // ---------------------------------------------------------------- 输入路由恢复

    private val bt = InputCandidate(id = 31, type = 7 /* TYPE_BLUETOOTH_SCO */, isSource = true)
    private val builtin = InputCandidate(id = 15, type = InputRouteRecoveryPolicy.TYPE_BUILTIN_MIC, isSource = true)
    private val speaker = InputCandidate(id = 2, type = 2, isSource = false)

    @Test fun unrelatedOrOutputOnlyRemovalDoesNotTriggerRebuild() {
        val p = InputRouteRecoveryPolicy()
        assertFalse(p.onInputDevicesRemoved(listOf(speaker), watchedIds = setOf(31), nowMs = 0))
        assertFalse(p.onInputDevicesRemoved(listOf(InputCandidate(99, 22, true)), watchedIds = setOf(31), nowMs = 0))
        assertEquals(InputRouteRecoveryPolicy.Decision.NONE, p.poll(10_000))
    }

    @Test fun removalOfWatchedInputIsDebouncedAndCoalesced() {
        val p = InputRouteRecoveryPolicy(debounceMs = 250)
        assertTrue(p.onInputDevicesRemoved(listOf(bt), setOf(31), nowMs = 1_000))
        assertTrue(p.onInputDevicesRemoved(listOf(bt), setOf(31), nowMs = 1_100)) // 抖动的重复回调
        assertEquals(InputRouteRecoveryPolicy.Decision.NONE, p.poll(1_200))
        assertEquals(InputRouteRecoveryPolicy.Decision.REBUILD, p.poll(1_250))
        assertEquals("coalesced into a single rebuild", InputRouteRecoveryPolicy.Decision.NONE, p.poll(1_300))
    }

    @Test fun deadObjectRebuildsImmediatelyAndCutsDebounceShort() {
        val p = InputRouteRecoveryPolicy(debounceMs = 250)
        p.onRecorderLost(5_000)
        assertEquals(InputRouteRecoveryPolicy.Decision.REBUILD, p.poll(5_000))
        p.onInputDevicesRemoved(listOf(bt), setOf(31), nowMs = 6_000)
        p.onRecorderLost(6_010)
        assertEquals(InputRouteRecoveryPolicy.Decision.REBUILD, p.poll(6_010))
    }

    @Test fun consecutiveFailuresBackOffThenGoFatal() {
        val p = InputRouteRecoveryPolicy(backoffMs = 200, maxConsecutiveFailures = 3)
        p.onRecorderLost(0)
        assertEquals(InputRouteRecoveryPolicy.Decision.REBUILD, p.poll(0))
        p.onRebuildFailed(0)
        p.onRecorderLost(10) // 退避期内的“句柄缺失”不得缩短退避
        assertEquals(InputRouteRecoveryPolicy.Decision.NONE, p.poll(199))
        assertEquals(InputRouteRecoveryPolicy.Decision.REBUILD, p.poll(200))
        p.onRebuildFailed(200)
        assertEquals(InputRouteRecoveryPolicy.Decision.NONE, p.poll(599))
        assertEquals(InputRouteRecoveryPolicy.Decision.REBUILD, p.poll(600))
        p.onRebuildFailed(600)
        assertEquals(InputRouteRecoveryPolicy.Decision.FATAL, p.poll(10_000))
    }

    @Test fun successResetsFailureStreak() {
        val p = InputRouteRecoveryPolicy(maxConsecutiveFailures = 2)
        p.onRecorderLost(0); p.poll(0); p.onRebuildFailed(0)
        assertEquals(InputRouteRecoveryPolicy.Decision.REBUILD, p.poll(1_000))
        p.onRebuildSucceeded()
        p.onRecorderLost(2_000)
        assertEquals(InputRouteRecoveryPolicy.Decision.REBUILD, p.poll(2_000))
        assertFalse(p.isPending())
    }

    @Test fun flappingRouteIsCappedPerWindow() {
        val p = InputRouteRecoveryPolicy(maxRebuildsPerWindow = 5, windowMs = 60_000)
        for (i in 0 until 5) {
            p.onRecorderLost(i * 1_000L)
            assertEquals(InputRouteRecoveryPolicy.Decision.REBUILD, p.poll(i * 1_000L))
            p.onRebuildSucceeded()
        }
        p.onRecorderLost(5_000)
        assertEquals(InputRouteRecoveryPolicy.Decision.FATAL, p.poll(5_000))
        val later = InputRouteRecoveryPolicy(maxRebuildsPerWindow = 1, windowMs = 60_000)
        later.onRecorderLost(0); later.poll(0); later.onRebuildSucceeded()
        later.onRecorderLost(60_000)
        assertEquals("old rebuilds age out of the window", InputRouteRecoveryPolicy.Decision.REBUILD, later.poll(60_000))
    }

    @Test fun recoveryRoutePrefersSurvivingPreferredThenBuiltinThenDefault() {
        val usb = InputCandidate(40, 11, true)
        assertEquals(40, InputRouteRecoveryPolicy.pickRecoveryInput(listOf(builtin, usb), preferredId = 40))
        assertEquals("preferred BT gone → built-in mic", 15, InputRouteRecoveryPolicy.pickRecoveryInput(listOf(builtin, speaker), preferredId = 31))
        assertEquals(15, InputRouteRecoveryPolicy.pickRecoveryInput(listOf(usb, builtin), preferredId = -1))
        assertNull("no built-in → platform default route", InputRouteRecoveryPolicy.pickRecoveryInput(listOf(usb.copy(type = 3)), preferredId = 31))
        assertNull("sinks are never chosen", InputRouteRecoveryPolicy.pickRecoveryInput(listOf(InputCandidate(15, 15, false)), preferredId = 15))
    }
}
