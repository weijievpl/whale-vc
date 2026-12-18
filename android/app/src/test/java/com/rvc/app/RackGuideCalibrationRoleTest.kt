package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 审查 E02：3 秒校准后换了模型，场景移调要按当前模型的参考音高重算，不沿用旧模型的半音数。 */
class RackGuideCalibrationRoleTest {
    private val m2f = EchidnaRackPresets.VoiceHint(8, 16, 0.50f, 0.40f, 0.30f)

    @Test fun sameRoleKeepsTheCalibratedPlan() {
        val p = RackGuidePolicy.calibratedPitch(planPitch = 10, calibrationMedianHz = 98f, calibratedForCurrentRole = true, profileMedianHz = null, roleRefHz = 176f)
        assertEquals(10, p)
    }

    @Test fun switchedRoleRecomputesTowardTheNewReference() {
        // 98 Hz 男声先对着 176 Hz 的沉稳男声校准（+10），再换到 272 Hz 的温柔女声：应重算为 +18，再收进场景范围 +16。
        val p = RackGuidePolicy.calibratedPitch(planPitch = 10, calibrationMedianHz = 98f, calibratedForCurrentRole = false, profileMedianHz = null, roleRefHz = 272f)
        assertEquals(18, p)
        assertEquals(16, RackGuidePolicy.pitchFor(m2f, p))
    }

    @Test fun switchedRoleWithoutReferenceFallsBackToThePlan() {
        val p = RackGuidePolicy.calibratedPitch(planPitch = 10, calibrationMedianHz = 98f, calibratedForCurrentRole = false, profileMedianHz = 120f, roleRefHz = null)
        assertEquals(10, p)
    }

    @Test fun withoutCalibrationUsesTheSavedProfileOrNothing() {
        assertEquals(10, RackGuidePolicy.calibratedPitch(null, null, false, profileMedianHz = 98f, roleRefHz = 176f))
        assertNull(RackGuidePolicy.calibratedPitch(null, null, false, profileMedianHz = null, roleRefHz = 176f))
        assertNull(RackGuidePolicy.calibratedPitch(null, null, false, profileMedianHz = 98f, roleRefHz = null))
    }

    @Test fun viewModelRemembersTheCalibrationRoleAndUsesThePolicy() {
        val vm = File("src/main/java/com/rvc/app/RvcViewModel.kt").let { if (it.exists()) it else File("android/app/src/main/java/com/rvc/app/RvcViewModel.kt") }
            .readText().replace("\r\n", "\n")
        val record = vm.substringAfter("fun recordCalibration(").substringBefore("\n    }\n")
        assertTrue(record.contains("lastCalibrationRoleId = _currentRoleId.value"))
        val scene = vm.substringAfter("fun applyGuideScene(").substringBefore("\n    }\n")
        assertTrue(scene.contains("RackGuidePolicy.calibratedPitch("))
        assertTrue(scene.contains("calibratedForCurrentRole = calibration != null && lastCalibrationRoleId == _currentRoleId.value"))
        assertTrue("不再直接沿用旧方案的半音数", !scene.contains("calibration?.plans?.firstOrNull()?.pitchShift\n            ?:"))
    }
}
