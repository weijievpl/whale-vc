/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/**
 * 相位锁定的跨块承接（纯 JVM，可单测；合成线程独占，开始变声时清零）。
 *
 * 模型里的正弦激励从解码器解的第一帧起累进相位，ph0 就是那一帧的起始相位；而相邻两块要在播出的第一帧对上。
 * 标准档和省电档这两帧是同一帧。高级档、高音质档开头多解 5 帧再丢掉，只有 55 帧图的角色跑标准档则多解 20 帧：
 * T-133 之前把播出处的相位直接当成第一帧的相位，音高一变化，每个接缝就错开「多解那几帧前后两次走过的周数之差」，
 * 说话和颤音大约差四分之一周，淡化时叠着的是两段对不上的波形。
 *
 * 这里记的是播出位置的相位，喂给模型之前先退掉多解的那几帧。
 */
internal class PhaseCarry {
    /** 下一块播出起点处的相位（周，0..1）。 */
    @Volatile private var seam = 0f

    fun reset() {
        seam = 0f
    }

    /** 本块该喂的 ph0：从播出起点 [emittedStart] 往回退到解码起点 [decodedStart]。两者相同时原样返回。 */
    fun startPhase(pitchf: FloatArray, decodedStart: Int, emittedStart: Int): Float {
        if (decodedStart >= emittedStart) return seam
        var a = seam.toDouble()
        for (frame in decodedStart until emittedStart) a -= turns(pitchf[frame])
        return (a - Math.floor(a)).toFloat()
    }

    /** 播出了从 [emittedStart] 起的 [block] 帧，相位走到下一块的播出起点。 */
    fun advance(pitchf: FloatArray, emittedStart: Int, block: Int) {
        var a = seam.toDouble()
        for (frame in emittedStart until emittedStart + block) a += turns(pitchf[frame])
        seam = (a - Math.floor(a)).toFloat()
    }

    /** 一帧（10 ms）走过的周数，折到 ±0.5 内。 */
    private fun turns(hz: Float): Double {
        val r = hz / 100.0 + 0.5
        return r - Math.floor(r) - 0.5
    }
}
