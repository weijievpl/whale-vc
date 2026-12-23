/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.AcousticTuning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-122：C++ 内核什么时候能上岗。任何一步不成都必须停在 Kotlin，并说得出原因。 */
class NativeKernelGateTest {
    private val exact = HotPathSelfCheck.Result(failed = null, bitExact = true)

    @Test fun kernelsGoLiveOnlyAfterLoadingAndPassingTheSelfCheckOnce() {
        val gate = NativeKernelGate()
        val steps = mutableListOf<String>()
        assertFalse("默认走 Kotlin", gate.active)
        repeat(2) {
            gate.prepare({ steps += "加载" }) {
                assertFalse("自检期间还不能上岗", gate.active)
                steps += "自检"
                exact
            }
        }
        assertTrue(gate.active)
        assertFalse(gate.unavailable)
        assertEquals("全进程只做一次", listOf("加载", "自检"), steps)
        assertEquals("C++（自检逐位一致）", gate.verdict())
        val close = NativeKernelGate().also { it.prepare({}) { HotPathSelfCheck.Result(null, bitExact = false) } }
        assertTrue(close.active)
        assertEquals("C++（自检误差在容差内）", close.verdict())
    }

    @Test fun aMissingLibraryKeepsKotlinAndNamesTheReason() {
        val gate = NativeKernelGate()
        var checked = false
        gate.prepare({ throw UnsatisfiedLinkError("no whale_dsp") }) { checked = true; exact }
        assertFalse(gate.active)
        assertTrue(gate.unavailable)
        assertFalse("没载入就不自检", checked)
        assertEquals("Kotlin（C++ 库不可用：UnsatisfiedLinkError）", gate.verdict())
        gate.prepare({}) { exact }
        assertFalse("同一进程不反复尝试", gate.active)
    }

    @Test fun aFailedOrCrashingSelfCheckKeepsKotlin() {
        val wrong = NativeKernelGate().also { it.prepare({}) { HotPathSelfCheck.Result("SOLA 拼接", bitExact = false) } }
        assertFalse(wrong.active)
        assertTrue(wrong.unavailable)
        assertEquals("Kotlin（C++ 自检未通过：SOLA 拼接）", wrong.verdict())
        val crashed = NativeKernelGate().also { it.prepare({}) { throw UnsatisfiedLinkError("符号不符") } }
        assertFalse(crashed.active)
        assertEquals("Kotlin（C++ 库不可用：UnsatisfiedLinkError）", crashed.verdict())
    }

    @Test fun aThrowingCallStopsCppForGoodWhileTheDeveloperSwitchIsReversible() {
        val gate = NativeKernelGate().also { it.prepare({}) { exact } }
        gate.enabled = false
        assertFalse(gate.active)
        assertFalse("自己关掉的不算不可用", gate.unavailable)
        assertEquals("Kotlin（开发者对照，C++ 可用）", gate.verdict())
        gate.enabled = true
        assertTrue(gate.active)
        gate.disable(IllegalStateException("x"))
        assertFalse(gate.active)
        gate.enabled = false
        gate.enabled = true
        assertFalse("出过错就不再启用", gate.active)
        assertTrue(gate.unavailable)
        assertEquals("Kotlin（C++ 调用出错已停用：IllegalStateException）", gate.verdict())
    }

    @Test fun theReportCountsOnlyThisSession() {
        val gate = NativeKernelGate().also { it.prepare({}) { exact } }
        repeat(5) { gate.count(rejected = false) }
        gate.count(rejected = true)
        val handled = gate.handled
        val rejected = gate.rejected
        repeat(39) { gate.count(rejected = false) }
        gate.count(rejected = true)
        val label = gate.describe(handled, rejected)
        assertEquals("C++（自检逐位一致） · 本次 C++ 处理 39 次 · 退回 Kotlin 1 次", label)
        val line = AcousticTuning.engineSummary(AcousticTuning.EngineSwitches(), 0, 0, 0, 0, hotPath = label)
        assertTrue(line, line.endsWith(" | 数值热路径=$label"))
        assertFalse(AcousticTuning.engineSummary(AcousticTuning.EngineSwitches(), 0, 0, 0, 0).contains("数值热路径"))
    }

    @Test fun theSelfCheckComparisonIsStrict() {
        val a = floatArrayOf(0f, 1f, Float.NaN)
        assertEquals(0f, HotPathSelfCheck.worst(a, a.copyOf()), 0f)
        assertTrue("正负零也算不一致，只是误差极小", HotPathSelfCheck.worst(floatArrayOf(0f), floatArrayOf(-0f)) > 0f)
        assertEquals(0.5f, HotPathSelfCheck.worst(floatArrayOf(1f, 2f), floatArrayOf(1f, 2.5f)), 0f)
        assertEquals("一边是 NaN", Float.POSITIVE_INFINITY, HotPathSelfCheck.worst(floatArrayOf(1f), floatArrayOf(Float.NaN)), 0f)
        assertEquals("长度不同", Float.POSITIVE_INFINITY, HotPathSelfCheck.worst(FloatArray(2), FloatArray(3)), 0f)
    }
}
