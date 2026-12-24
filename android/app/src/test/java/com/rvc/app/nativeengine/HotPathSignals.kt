/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.fail

/** T-122：热路径单测共用的合成信号与逐位比较。 */
internal object HotPathSignals {
    fun noise(n: Int, seed: Long, amp: Float = 0.5f): FloatArray {
        var x = seed
        return FloatArray(n) {
            x = x * 6364136223846793005L + 1442695040888963407L
            amp * (((x ushr 40).toInt() and 0xFFFFFF) / 8388608f - 1f)
        }
    }

    /** 带颤音的谐波串加一点气声：相关曲线有多个相近的峰，比纯噪声更考验「选中同一个位移」。 */
    fun voice(n: Int, f0: Double, seed: Long): FloatArray {
        val breath = noise(n, seed, 0.02f)
        var phase = 0.0
        return FloatArray(n) { i ->
            phase += 2 * PI * f0 * (1 + 0.02 * sin(2 * PI * 5.0 * i / 48_000)) / 48_000
            (0.30 * sin(phase) + 0.15 * sin(2 * phase + 0.4) + 0.08 * sin(5 * phase + 1.1)).toFloat() + breath[i]
        }
    }

    /** 本线程至今分配的字节数。android.jar 里没有 java.lang.management，单测只能反射取。 */
    fun allocatedBytes(): Long = allocated.invoke(threads) as Long

    private val threads: Any? = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
    private val allocated = Class.forName("com.sun.management.ThreadMXBean").getMethod("getCurrentThreadAllocatedBytes")

    fun assertSameBits(what: String, kotlin: FloatArray, cpp: FloatArray) {
        assertEquals("$what 长度", kotlin.size, cpp.size)
        for (i in kotlin.indices) {
            if (kotlin[i].toBits() != cpp[i].toBits()) fail("$what：第 $i 个样本 Kotlin=${kotlin[i]} C++=${cpp[i]}")
        }
    }
}
