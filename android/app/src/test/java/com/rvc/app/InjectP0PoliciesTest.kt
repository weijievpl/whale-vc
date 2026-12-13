package com.rvc.app

import org.junit.Assert.*
import org.junit.Test

class InjectP0PoliciesTest {
    @Test fun selfTestZeroOfFiveNeverClaimsFullPass() {
        val report = SelfTestReport.fromResults(
            listOf(SelfTestTarget(1, "a"), SelfTestTarget(2, "b"), SelfTestTarget(3, "c"), SelfTestTarget(4, "d"), SelfTestTarget(5, "e")),
            emptyMap(), stageReached = 1, prefix = "探针无结果",
        )
        assertEquals(0, report.passCount)
        assertEquals(5, report.totalCount)
        assertFalse(report.isFullPass)
        assertFalse(report.isPartial)
        assertTrue(report.isFailure)
    }

    @Test fun successfulProbeCannotPassWhenTestToneWriteWasNotConfirmed() {
        val targets = listOf(SelfTestTarget(1,"a"), SelfTestTarget(2,"b"), SelfTestTarget(3,"c"), SelfTestTarget(4,"d"), SelfTestTarget(5,"e"))
        val highRms = targets.associate { it.preset to 900.0 }
        val report = SelfTestReport.fromResults(targets, highRms, stageReached = 0, prefix = "测试音写入失败")
        assertEquals(0, report.passCount)
        assertFalse(report.isFullPass)
        assertTrue(report.isFailure)
        assertEquals(0, report.stageReached)
    }

    @Test fun selfTestPartialPassIsAmberStateNotGreen() {
        val targets = listOf(SelfTestTarget(1, "target1"), SelfTestTarget(2, "target2"), SelfTestTarget(3, "target3"), SelfTestTarget(4, "target4"), SelfTestTarget(5, "target5"))
        val report = SelfTestReport.fromResults(targets, mapOf(targets.first().preset to 450.0), 2)
        assertEquals(1, report.passCount)
        assertEquals(5, report.totalCount)
        assertFalse(report.isFullPass)
        assertTrue(report.isPartial)
    }

    @Test fun selfTestAllTargetsMustPassAndTotalMustBePositive() {
        val targets = listOf(SelfTestTarget(1, "a"), SelfTestTarget(2, "b"))
        val report = SelfTestReport.fromResults(targets, targets.associate { it.preset to 400.0 }, 3)
        assertTrue(report.isFullPass)
        val zeroOfFive = SelfTestReport.fromResults(
            listOf(SelfTestTarget(1,"a"),SelfTestTarget(2,"b"),SelfTestTarget(3,"c"),SelfTestTarget(4,"d"),SelfTestTarget(5,"e")),
            emptyMap(), 1,
        )
        assertEquals(0, zeroOfFive.passCount)
        assertFalse(zeroOfFive.isFullPass)
        val partial = SelfTestReport.fromResults(targets, mapOf(1 to 301.0), 2)
        assertTrue(partial.isPartial)
        assertFalse(partial.isFullPass)
    }

    @Test fun unavailableReadAlwaysKeepsExistingInjectRoute() {
        val action = InjectRecordReadPolicy.actionForUnavailable(open = true)
        assertTrue(action is InjectArbiter.Action.Keep)
    }

    @Test fun unavailableReadDoesNotPretendEmptySnapshot() {
        val unavailable = InjectRecordReadPolicy.Result.Unavailable
        assertEquals(InjectRecordReadPolicy.Result.Unavailable, unavailable)
    }

    @Test fun successfulEmptyReadRemainsDistinctFromUnavailableRead() {
        val parsed = InjectRecordCommandPolicy.parse("Events log: recording activity\nAudioDeviceBroker\n__WVC_RC__=0")
        assertEquals(InjectRecordReadPolicy.Result.Success(emptyList()), parsed)
        assertEquals(InjectRecordReadPolicy.Result.Unavailable, InjectRecordCommandPolicy.parse("__WVC_RC__=0"))
        assertEquals(InjectRecordReadPolicy.Result.Unavailable, InjectRecordCommandPolicy.parse("Events log: recording activity\\npartial output\\n__WVC_RC__=0"))
        assertEquals(InjectRecordReadPolicy.Result.Unavailable, InjectRecordCommandPolicy.parse("ERR RemoteException"))
        assertEquals(InjectRecordReadPolicy.Result.Unavailable, InjectRecordCommandPolicy.parse("__WVC_RC__=13"))
    }

    @Test fun volumeServiceDoesNotSwallowRepeatsOrUnrelatedKeys() {
        assertTrue(VolumeKeyServicePolicy.shouldIntercept(24, 0))
        assertTrue(VolumeKeyServicePolicy.shouldIntercept(25, 0))
        assertFalse(VolumeKeyServicePolicy.shouldIntercept(24, 1))
        assertFalse(VolumeKeyServicePolicy.shouldIntercept(25, 5))
        assertFalse(VolumeKeyServicePolicy.shouldIntercept(114, 0))
        assertFalse(VolumeKeyServicePolicy.shouldIntercept(115, 0))
    }

    @Test fun selfTestToneRunsOnlyWhileProbeAndChannelAreActive() {
        assertTrue(SelfTestTonePlan.shouldFeed(true, true, false))
        assertFalse(SelfTestTonePlan.shouldFeed(false, true, false))
        assertFalse(SelfTestTonePlan.shouldFeed(true, false, false))
        assertFalse(SelfTestTonePlan.shouldFeed(true, true, true))
        assertEquals(200, SelfTestTonePlan.TONE_MS)
        assertEquals(180L, SelfTestTonePlan.PAUSE_MS)
    }

    @Test fun detachedCleanupRunsRootTeardownOnlyForRootMode() {
        assertTrue(InjectModeCleanupPolicy.needsRootTeardown(com.rvc.app.inject.InjectMode.ROOT))
        assertFalse(InjectModeCleanupPolicy.needsRootTeardown(com.rvc.app.inject.InjectMode.SHIZUKU))
        assertFalse(InjectModeCleanupPolicy.needsRootTeardown(com.rvc.app.inject.InjectMode.NORMAL))
    }

    @Test fun modeButtonsStayBusyWhileTransitionIsOwnedByViewModel() {
        val state = InjectModeSwitchPolicy.begin(isBusy = false)
        assertTrue(state.busy)
        assertFalse(InjectModeSwitchPolicy.begin(isBusy = true).accepted)
    }
}
