/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 送进变声之前用的降噪，这一块到底是谁在干（纯 JVM）。AI 和轻度只会有一个在用：采集线程照这个结果走，体检单也照这个写，
 * 所以报告里不会再出现「两个都开着」。
 */
internal enum class FrontDenoiser(val label: String) {
    GTCRN("GTCRN（AI；轻度 RNNoise 已让开）"),
    DPDFNET("DPDFNet（AI；轻度 RNNoise 已让开）"),
    RNNOISE("RNNoise（轻度）"),
    OFF("关");

    companion object {
        /** [aiDone] = 这一块 AI 已经处理好了；没开、歇着、处理失败都不算。[light] = 轻度开着而且备好了。 */
        fun of(aiDone: Boolean, dpdf: Boolean, light: Boolean): FrontDenoiser = when {
            aiDone && dpdf -> DPDFNET
            aiDone -> GTCRN
            light -> RNNOISE
            else -> OFF
        }
    }
}
