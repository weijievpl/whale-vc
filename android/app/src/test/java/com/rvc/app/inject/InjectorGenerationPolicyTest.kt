package com.rvc.app.inject

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InjectorGenerationPolicyTest {
    @Test fun staleArmCannotCommitAfterDisarm() {
        val old = InjectorOpToken(7, 10)
        val current = InjectorOpToken(8, 10)
        assertFalse(InjectorGenerationPolicy.canCommit(current, old, running = false))
        assertTrue(InjectorGenerationPolicy.isStale(current, old, running = true))
    }

    @Test fun onlyCurrentRunningCycleCanCommit() {
        val token = InjectorOpToken(2, 99)
        assertTrue(InjectorGenerationPolicy.canCommit(token, token, running = true))
        assertFalse(InjectorGenerationPolicy.canCommit(token, token.copy(opId = 100), running = true))
        assertFalse(InjectorGenerationPolicy.canCommit(token, token, running = false))
    }

    /**
     * 红队复审回归：旧 cycle 的 buildAndRegister 迟到返回时，disarm + 新 arm（armGen+1）已经发布了新会话的
     * policy/track。旧 cycle 必须 EXIT_UNTOUCHED，新会话的共享槽位原封不动。
     */
    @Test fun lateCycleAfterReArmExitsWithoutTouchingNewSessionSharedState() {
        val shared = SharedSlots()
        val oldCycle = InjectorOpToken(armGen = 3, opId = 41)
        shared.current = oldCycle
        shared.running = true
        // disarm（armGen++，令牌作废）→ 新 arm（再 armGen++）发布新轨道/策略。
        shared.current = InjectorOpToken(armGen = 5, opId = 0)
        shared.track = "track@gen5"
        shared.policy = "policy@gen5"
        for (err in listOf(null, "registerAudioPolicy 返回 -1", WhaleInjectorService.STALE_GENERATION)) {
            val outcome = InjectorGenerationPolicy.afterCycleBuild(
                err,
                staleReported = err == WhaleInjectorService.STALE_GENERATION,
                stillCurrent = InjectorGenerationPolicy.canCommit(shared.current, oldCycle, shared.running),
            )
            assertEquals(CycleBuildOutcome.EXIT_UNTOUCHED, outcome)
            shared.applyCycleOutcome(outcome)
            assertEquals("track@gen5", shared.track)
            assertEquals("policy@gen5", shared.policy)
            assertTrue("迟到的旧 cycle 不得把新会话判死", shared.running)
        }
    }

    @Test fun staleReportWinsEvenIfGenerationRecheckLooksCurrent() {
        assertEquals(CycleBuildOutcome.EXIT_UNTOUCHED,
            InjectorGenerationPolicy.afterCycleBuild(WhaleInjectorService.STALE_GENERATION, staleReported = true, stillCurrent = true))
    }

    @Test fun currentCycleSucceedsOrRetries() {
        assertEquals(CycleBuildOutcome.DONE, InjectorGenerationPolicy.afterCycleBuild(null, staleReported = false, stillCurrent = true))
        assertEquals(CycleBuildOutcome.RETRY, InjectorGenerationPolicy.afterCycleBuild("没有 Context", staleReported = false, stillCurrent = true))
    }

    /** 令牌单调：任何一个曾经失效的 cycle 令牌，在之后任意 arm/disarm/cycle 交错下都不会“复活”。 */
    @Test fun retiredCycleTokenNeverRevivesAcrossTwoThousandInterleavings() {
        var armGen = 0
        var nextCycleId = 0L
        var activeCycleId = 0L
        var running = false
        val retired = mutableListOf<InjectorOpToken>()
        val random = java.util.Random(0xD3A2)
        fun current() = InjectorOpToken(armGen, activeCycleId)
        fun retireActive() { if (activeCycleId != 0L) retired += InjectorOpToken(armGen, activeCycleId) }
        repeat(2_000) {
            when (random.nextInt(4)) {
                0 -> { retireActive(); armGen++; activeCycleId = 0L; running = false; armGen++; running = true } // arm = disarm + armGen++
                1 -> { retireActive(); armGen++; activeCycleId = 0L; running = false } // disarm
                2 -> if (running && activeCycleId == 0L) activeCycleId = ++nextCycleId // cyclePolicy 开始
                else -> { retireActive(); activeCycleId = 0L } // cycle 结束（finally）
            }
            for (old in retired) assertFalse("retired $old revived at ${current()}", InjectorGenerationPolicy.canCommit(current(), old, running))
        }
        assertTrue(retired.isNotEmpty())
    }

    /** 测试内的共享槽位模型：只有 RETRY/DONE 才可能动共享字段；EXIT_UNTOUCHED 什么都不做。 */
    private class SharedSlots {
        var current = InjectorOpToken(0, 0)
        var running = false
        var track: String? = null
        var policy: String? = null
        fun applyCycleOutcome(outcome: CycleBuildOutcome) {
            if (outcome == CycleBuildOutcome.RETRY) { track = null; policy = null }
        }
    }

    @Test fun oneThousandArmDisarmInterleavingsNeverCommitStaleToken() {
        var armGen = 1
        var opId = 1L
        var running = true
        var active: InjectorOpToken? = null
        val random = java.util.Random(0xD3A)
        repeat(1_000) {
            when (random.nextInt(4)) {
                0 -> {
                    running = true
                    armGen++
                    active = InjectorOpToken(armGen, ++opId)
                }
                1 -> {
                    armGen++
                    running = false
                    active = null
                }
                2 -> {
                    val candidate = active ?: InjectorOpToken(armGen - 1, opId)
                    if (InjectorGenerationPolicy.isStale(InjectorOpToken(armGen, candidate.opId), candidate, running)) {
                        assertFalse(InjectorGenerationPolicy.canCommit(InjectorOpToken(armGen, candidate.opId), candidate, running))
                    }
                }
                else -> {
                    val candidate = InjectorOpToken(armGen, ++opId)
                    if (active == null) active = candidate
                    assertFalse("a distinct op id may not impersonate the active cycle",
                        candidate != active && InjectorGenerationPolicy.canCommit(active!!, candidate, running))
                }
            }
        }
    }
}
