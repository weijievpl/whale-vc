/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.ownvoice.KaldiFbank
import kotlin.math.min

/**
 * T-226：频谱对照用的声音，和 `tools/spectrum_reference.py`、`whale_spectrum_selftest.cpp` 里的一一对应。
 * 只用整数和双精度四则运算造，三种语言算出来逐位相同。
 */
internal object SpectrumSignals {
    fun noise(n: Int, seed: Long = 12_345L): DoubleArray {
        var x = seed
        return DoubleArray(n) {
            x = (x * 1_103_515_245L + 12_345L) and 0x7FFFFFFFL
            x / 1_073_741_824.0 - 1.0
        }
    }

    private fun tone(n: Int): FloatArray {
        var a = 0.0
        var b = 0.03
        return FloatArray(n) {
            val now = a
            val next = 1.9925 * b - a
            a = b
            b = next
            now.toFloat()
        }
    }

    /** 一串间隔会变的脉冲经过三个共振峰，中间断开 0.2 秒。 */
    fun speech(n: Int): FloatArray {
        val hiss = noise(n, 77L)
        val poles = arrayOf(1.90 to 0.93, 1.62 to 0.90, 0.75 to 0.85)
        val last = DoubleArray(3)
        val before = DoubleArray(3)
        var wait = 0
        return FloatArray(n) { i ->
            var push = 0.002 * hiss[i]
            if (wait == 0) {
                push += 1.0
                wait = 70 + i / 1_600 % 5 * 9
            }
            wait--
            var total = 0.0
            for ((k, pole) in poles.withIndex()) {
                val now = push + pole.first * last[k] - pole.second * before[k]
                before[k] = last[k]
                last[k] = now
                total += now
            }
            val ramp = min(1.0, min(i / 2_000.0, (n - 1 - i) / 2_000.0))
            if (i in 9_600 until 12_800) 0f else (0.04 * ramp * total).toFloat()
        }
    }

    private fun common(n: Int): Map<String, FloatArray> {
        val hiss = noise(n)
        return linkedMapOf(
            "silence" to FloatArray(n),
            "tone" to tone(n),
            "noise" to FloatArray(n) { (0.5 * hiss[it]).toFloat() },
            "full" to FloatArray(n) { if (it / 37 % 2 == 0) 1f else -1f },
            "faint" to FloatArray(n) { (0.00001 * hiss[it]).toFloat() },
            "offset" to FloatArray(n) { (0.3 + 0.01 * hiss[it]).toFloat() },
        )
    }

    /** 1.02 秒的实时窗，外加很短的一段和 1.64 秒的说话声。 */
    val astra: Map<String, FloatArray> by lazy {
        common(16_320) + mapOf("short" to FloatArray(300).also { out -> noise(300).forEachIndexed { i, v -> out[i] = (0.5 * v).toFloat() } }, "speech" to speech(26_240))
    }

    val fbank: Map<String, FloatArray> by lazy { common(KaldiFbank.SAMPLES) + mapOf("speech" to speech(KaldiFbank.SAMPLES)) }
}
