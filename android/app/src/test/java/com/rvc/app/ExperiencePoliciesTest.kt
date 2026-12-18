package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExperiencePoliciesTest {
    @Test fun pthTierProgressRangesAreMonotonicAndCoverAllPercentStages() {
        val std = (0..100).map { PthImportProgress.tierPercent(0, it / 100f) }
        val power = (0..100).map { PthImportProgress.tierPercent(1, it / 100f) }
        assertEquals(12, std.first()); assertEquals(52, std.last())
        assertEquals(58, power.first()); assertEquals(92, power.last())
        assertTrue(std.zipWithNext().all { it.second >= it.first })
        assertTrue(power.zipWithNext().all { it.second >= it.first })
        val checkpoints = listOf(5, 10, 55, 95, 97, 100)
        assertTrue(checkpoints.zipWithNext().all { it.second > it.first })
        val stages = listOf("正在读取 .pth…", "正在准备转换模板…", "正在转换标准档", "正在校验标准档", "正在转换省电档", "正在校验省电档", "索引转换", "导入完成")
        val mapped = stages.map(PthImportProgress::stagePercent)
        assertEquals(listOf(5, 10, 12, 55, 58, 95, 97, 100), mapped)
        assertTrue(mapped.zipWithNext().all { it.second > it.first })
    }

    @Test fun smartImportRoutesPthCaseInsensitivelyAndDefaultsUnknownToZip() {
        assertEquals(SmartImportKind.PTH, SmartImportRoute.classify("voice.pth"))
        assertEquals(SmartImportKind.PTH, SmartImportRoute.classify("VOICE.PTH"))
        assertEquals(SmartImportKind.ZIP, SmartImportRoute.classify("voice.zip"))
        assertEquals(SmartImportKind.ZIP, SmartImportRoute.classify("voice.bin"))
        assertEquals(SmartImportKind.ZIP, SmartImportRoute.classify(null))
    }

    @Test fun settingsRoundTripPolicyCoversAllSettingsPermissionFlows() {
        assertTrue(PermissionSettingsPolicy.requiresResume(RequiredPermission.BACKGROUND_UNRESTRICTED, 35))
        assertTrue(PermissionSettingsPolicy.requiresResume(RequiredPermission.ALL_FILES, 33))
        assertFalse(PermissionSettingsPolicy.requiresResume(RequiredPermission.ALL_FILES, 32))
        assertTrue(PermissionSettingsPolicy.requiresResume(RequiredPermission.OVERLAY, 29))
        assertFalse(PermissionSettingsPolicy.requiresResume(RequiredPermission.MICROPHONE, 35))
    }

    @Test fun permissionGateRequiresAllFourAndReportsMissingCountAndNextItem() {
        val all = PermissionSnapshot.of(true, true, true, true, 35, true)
        assertTrue(all.allRequiredGranted()); assertEquals(0, all.missingCount()); assertNull(all.nextMissing())
        val permissions = listOf(
            RequiredPermission.MICROPHONE to { m: Boolean -> PermissionSnapshot.of(m, true, true, true, 35, true) },
            RequiredPermission.ALL_FILES to { m: Boolean -> PermissionSnapshot.of(true, m, true, true, 35, true) },
            RequiredPermission.BACKGROUND_UNRESTRICTED to { m: Boolean -> PermissionSnapshot.of(true, true, m, true, 35, true) },
            RequiredPermission.NOTIFICATIONS to { m: Boolean -> PermissionSnapshot.of(true, true, true, m, 35, true) },
        )
        permissions.forEach { (expected, make) ->
            val snapshot = make(false)
            assertFalse(snapshot.allRequiredGranted())
            assertEquals(1, snapshot.missingCount())
            assertEquals(expected, snapshot.nextMissing())
        }
        val allMissing=PermissionSnapshot.of(false,false,false,false,35,false)
        assertEquals(4,allMissing.missingCount())
        assertEquals(RequiredPermission.MICROPHONE,allMissing.nextMissing())
        // 审查 F01：悬浮窗只服务灵动岛，拒绝它不阻断进入主页。
        assertTrue(PermissionSnapshot.of(true,true,true,true,35,false).allRequiredGranted())
    }

    @Test fun notificationsAreAutoGrantedBelowAndroid13AndStoppedFeatureErrorsAreSuppressed() {
        val legacy = PermissionSnapshot.of(true, true, true, false, 32)
        assertTrue(legacy.allRequiredGranted())
        assertFalse(NativeFailurePolicy.suppressFeatureFailure(running = true, rejected = false))
        assertTrue(NativeFailurePolicy.suppressFeatureFailure(running = false, rejected = false))
        assertTrue(NativeFailurePolicy.suppressFeatureFailure(running = true, rejected = true))
        assertFalse(NativeFailurePolicy.shouldReportStop(silent = true))
        assertTrue(NativeFailurePolicy.shouldReportStop(silent = false))
    }
}
