/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.EchidnaRack
import com.rvc.app.RvcResampler
import com.rvc.app.nativeengine.InferenceSchedule
import com.rvc.app.nativeengine.InferenceSchedulePolicy
import com.rvc.app.nativeengine.NativeKernelGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-231：已经定下来的那些不再给开关；旧版里关过的手机，升级后也照样用定下来的做法。 */
class SettledSwitchesTest {
    /** 旧版能拨、现在不给拨的，存在手机里的名字。 */
    private val retired = listOf(
        "acoustic_playback_knee_limiter", "acoustic_f0_refine", "acoustic_adaptive_crossfade", "acoustic_rms_align",
        "acoustic_frame_weights", "acoustic_post_rack", "acoustic_rack_playback", "acoustic_prosody", "acoustic_transient",
        "acoustic_cubic_resample", "acoustic_native_hotpath", "acoustic_room_gate", "acoustic_octave_ear",
        "perf_infer_low_priority", "perf_parallel_f0", "perf_thermal_ease", "perf_steady_tuning", "perf_feature_slots", "perf_neighbour_memo",
        "perf_arbiter_event_driven",
    )

    @Test fun oldOffValuesLeftOnThePhoneChangeNothing() {
        val phone = retired.associateWith { false }
        val asked = mutableSetOf<String>()
        val read = { key: String, fallback: Boolean -> asked += key; phone[key] ?: fallback }
        assertEquals("声学处理和全新安装一样", AcousticTuning.EngineSwitches(), AcousticTuning.saved(read))
        assertEquals("线程安排和全新安装一样", InferenceSchedule(), InferenceSchedulePolicy.saved(read))
        assertEquals("问都不问", emptySet<String>(), asked intersect retired.toSet())
        assertTrue("当场生效的那三样没人再去关", PlaybackKneeLimiter().enabled && RvcResampler.cubicEnabled && NativeKernelGate().enabled)
        assertTrue(EchidnaRack.splitStages)
    }

    @Test fun whatIsStillAdjustableIsStillHonoured() {
        val flipped = AcousticTuning.saved { _, fallback -> !fallback }
        assertEquals(
            AcousticTuning.EngineSwitches(fcpeStrict = true, rangeMap = false, formantShift = true, tracker = true, envelopeSmooth = true),
            flipped,
        )
        assertEquals(
            InferenceSchedule(synthAvoidPrime = true, workersInCluster = true),
            InferenceSchedulePolicy.saved { _, fallback -> !fallback },
        )
    }
}
