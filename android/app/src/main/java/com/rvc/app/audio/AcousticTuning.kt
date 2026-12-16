/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

/**
 * 声学专项（A 批起）的开发者 A/B 开关键（纯 JVM）。默认值即推荐值；开关只在开发者选项里出现。
 */
object AcousticTuning {
    /** A1：播放端拐点限幅（关 = 旧的全程 tanh 软削）。 */
    const val KEY_PLAYBACK_KNEE_LIMITER = "acoustic_playback_knee_limiter"
}
