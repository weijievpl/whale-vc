/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.rvc.app.nativeengine.F0Core
import com.rvc.app.nativeengine.NativeModelStore
import com.rvc.app.nativeengine.PitchCore
import java.io.File

/** 录音测音高、看参考音频的音高：和变声时用同一个模型、同一套前端，一次算完整段。 */
internal object VoiceCalibrationF0 {
    /** [core] 是 null 说明模型都没用上，靠自相关算的。 */
    data class Estimate(val core: F0Core?, val frames: FloatArray)

    /** 按 [candidates] 的顺序一个个试（见 [com.rvc.app.nativeengine.F0Choice.plan]），都不行才用自相关。 */
    fun estimate(filesDir: File, pcm16k: FloatArray, candidates: List<F0Core>): Estimate {
        val store = NativeModelStore()
        return estimate(pcm16k, candidates) { core -> measure(core, requireNotNull(store.resolve(core, filesDir)), pcm16k) }
    }

    fun estimate(pcm16k: FloatArray, candidates: List<F0Core>, measure: (F0Core) -> FloatArray): Estimate {
        for (core in candidates) {
            val frames = runCatching { measure(core) }
                .onFailure { android.util.Log.w("WhaleCalibration", "${core.label} 没算出来", it) }
                .getOrNull() ?: continue
            if (frames.isNotEmpty() && frames.all { it.isFinite() && it >= 0f }) return Estimate(core, frames)
        }
        return Estimate(null, VoiceAutoCalibrator.estimateF0Frames(pcm16k))
    }

    private fun measure(core: F0Core, model: File, pcm16k: FloatArray): FloatArray {
        val env = OrtEnvironment.getEnvironment()
        val session = OrtSession.SessionOptions().use { env.createSession(model.absolutePath, it) }
        val opened = try {
            PitchCore(core, env, session)
        } catch (t: Throwable) {
            session.close()
            throw t
        }
        return try {
            opened.whole(pcm16k)
        } finally {
            opened.close()
        }
    }
}
