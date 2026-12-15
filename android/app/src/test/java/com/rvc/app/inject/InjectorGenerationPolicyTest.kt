package com.rvc.app.inject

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
