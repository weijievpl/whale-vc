/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuSelfTestPolicyTest {
    @Test
    fun armedOnDemandShizukuInjectorPassesAllFourChecks() {
        val report = ShizukuSelfTestPolicy.evaluate(
            rawStatus = "running=true phase=ARMED trackWay=manual-LL outRingMs=0 err=none",
            engineRunning = true,
            coveredTargets = 6,
        )
        assertTrue(report.isFullPass)
        assertEquals(4, report.passCount)
        assertEquals(4, report.totalCount)
        assertEquals(3, report.stageReached)
        assertTrue(report.summary.contains("ARMED 待命"))
        assertTrue(report.summary.contains("防自激隔离已排除本应用自身"))
    }

    @Test
    fun liveShizukuInjectorWithHealthyRingPassesAllFourChecks() {
        val report = ShizukuSelfTestPolicy.evaluate(
            rawStatus = "running=true phase=LIVE trackWay=manual-LL outRingMs=50 err=none",
            engineRunning = true,
            coveredTargets = 6,
        )
        assertTrue(report.isFullPass)
        assertEquals(4, report.passCount)
        assertTrue(report.summary.contains("LIVE 实时注入中"))
        assertTrue(report.summary.contains("50 ms"))
    }

    @Test
    fun unboundShizukuServiceFailsCompletely() {
        val report = ShizukuSelfTestPolicy.evaluate(
            rawStatus = "unbound",
            engineRunning = false,
            coveredTargets = 6,
        )
        assertTrue(report.isFailure)
        assertEquals(0, report.passCount)
        assertEquals(0, report.stageReached)
        assertTrue(report.summary.contains("unbound"))
    }

    @Test
    fun shizukuErrorAndExcessiveBacklogFailThoseSpecificChecks() {
        val report = ShizukuSelfTestPolicy.evaluate(
            rawStatus = "running=true phase=LIVE trackWay=manual-LL outRingMs=980 err=policy_denied",
            engineRunning = true,
            coveredTargets = 6,
        )
        assertFalse(report.isFullPass)
        assertTrue(report.isPartial)
        assertEquals(2, report.passCount)
        assertTrue(report.summary.contains("policy_denied"))
        assertTrue(report.summary.contains("980 ms"))
    }

    @Test
    fun zeroCoveredTargetsFailsAudioPolicyRouteCheck() {
        val report = ShizukuSelfTestPolicy.evaluate(
            rawStatus = "running=true phase=ARMED trackWay=manual-LL outRingMs=20 err=none",
            engineRunning = true,
            coveredTargets = 0,
        )
        assertTrue(report.isPartial)
        assertEquals(3, report.passCount)
        assertTrue(report.summary.contains("覆盖 0 类"))
    }
}
